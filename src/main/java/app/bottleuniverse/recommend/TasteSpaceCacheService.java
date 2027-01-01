package app.bottleuniverse.recommend;

import app.bottleuniverse.review.FlavorObservationChangedEvent;
import app.bottleuniverse.review.ReviewRepository;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.Duration;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 전체 활성 상품의 향미 프로필과 {@link TasteSpace} 백분위 분포를 Caffeine L1에 캐싱한다.
 *
 * <ul>
 *   <li>Single-flight 로딩: 캐시 미스 시 동시 요청이 DB {@code GROUP BY}를 중복 실행하지 않는다.
 *       {@link Cache#get(Object, java.util.function.Function)}은 쓰지 않는다. 읽는 내내 {@code synchronized}를 쥐고 있어,
 *       기다리는 가상 스레드가 일꾼 스레드를 놓지 않고 서버 전체를 멈춘다.</li>
 *   <li>세대(Generation) 키 격리: 커밋 전 읽기가 시작된 스냅샷이 {@code AFTER_COMMIT} 무효화 이후 늦게 저장되더라도
 *       새 세대 키를 조회하는 후속 요청을 절대 오염시키지 않는다.</li>
 *   <li>{@code fallbackExecution = true}: 트랜잭션 내부 발행은 {@code AFTER_COMMIT}에만 실행(롤백 시 무시)되며,
 *       비-트랜잭션 경로(배치·워커 훅 등)에서도 무효화가 조용히 버려지지 않는다.</li>
 *   <li>만료 대신 뒤에서 새로 읽기: 5분이 지난 스냅샷은 그대로 답하면서 다른 스레드가 새로 읽는다.
 *       상품이 많아 읽는 데 오래 걸려도 5분마다 누군가 기다리지 않는다.</li>
 * </ul>
 */
@Service
public class TasteSpaceCacheService {

    public static final String CACHE_NAME = "tasteSpace";
    private static final Logger log = LoggerFactory.getLogger(TasteSpaceCacheService.class);
    private static final Duration REFRESH_AFTER = Duration.ofMinutes(5);

    private final ReviewRepository reviewRepository;
    private final Duration refreshAfter;
    private final AtomicLong generation = new AtomicLong(0);
    private final ReentrantLock loading = new ReentrantLock();
    private final AtomicBoolean refreshing = new AtomicBoolean();
    private final Cache<String, TasteSpaceSnapshot> cache = Caffeine.newBuilder()
            .maximumSize(64)
            .recordStats()
            .build();

    @Autowired
    public TasteSpaceCacheService(ReviewRepository reviewRepository) {
        this(reviewRepository, REFRESH_AFTER);
    }

    TasteSpaceCacheService(ReviewRepository reviewRepository, Duration refreshAfter) {
        this.reviewRepository = reviewRepository;
        this.refreshAfter = refreshAfter;
    }

    public record TasteSpaceSnapshot(
            Map<String, ReviewRepository.FlavorProfile> byProductId,
            TasteSpace space,
            CandidateTable candidates,
            long loadedAt
    ) {
    }

    public TasteSpaceSnapshot getSnapshot(int minCategorySamples) {
        long gen = generation.get();
        String key = "snapshot:" + minCategorySamples + ":g" + gen;
        TasteSpaceSnapshot snapshot = cache.getIfPresent(key);
        if (snapshot != null) {
            if (System.nanoTime() - snapshot.loadedAt() > refreshAfter.toNanos()) {
                refreshInBackground(minCategorySamples, key);
            }
            return snapshot;
        }
        loading.lock();
        try {
            snapshot = cache.getIfPresent(key); // 기다리는 동안 앞선 요청이 읽어 두었을 수 있다.
            if (snapshot == null) {
                snapshot = loadSnapshot(minCategorySamples);
                cache.put(key, snapshot);
                if (generation.get() != gen) {
                    cache.invalidate(key); // 읽는 동안 리뷰가 바뀌어 아무도 찾지 않는 키다. 두면 큰 스냅샷이 메모리에 남는다.
                }
            }
            return snapshot;
        } finally {
            loading.unlock();
        }
    }

    /**
     * 앱 밖에서 바뀐 점수(대량 입력)를 따라잡는다. 다 읽을 때까지는 이전 스냅샷으로 답해 아무도 기다리지 않는다.
     * 앱에서 쓴 리뷰는 세대가 올라가 키가 달라지므로 이 경로를 타지 않고 바로 새로 읽는다.
     */
    private void refreshInBackground(int minCategorySamples, String key) {
        if (!refreshing.compareAndSet(false, true)) {
            return;
        }
        Thread.ofPlatform().daemon().name("taste-space-refresh").start(() -> {
            try {
                TasteSpaceSnapshot fresh = loadSnapshot(minCategorySamples);
                cache.asMap().computeIfPresent(key, (k, old) -> fresh); // 그사이 리뷰가 바뀌어 지워졌으면 되살리지 않는다.
            } catch (RuntimeException ex) {
                log.warn("추천 스냅샷을 새로 읽지 못해 이전 것을 계속 씁니다.", ex);
            } finally {
                refreshing.set(false);
            }
        });
    }

    private TasteSpaceSnapshot loadSnapshot(int minCategorySamples) {
        long loadedAt = System.nanoTime();
        List<ReviewRepository.FlavorProfile> profiles = reviewRepository.findActiveFlavorProfiles();
        Map<String, ReviewRepository.FlavorProfile> byId = new HashMap<>(profiles.size() * 2);
        for (ReviewRepository.FlavorProfile profile : profiles) {
            byId.put(profile.productId(), profile);
        }
        shareProfilesWithinGroups(byId);
        TasteSpace space = new TasteSpace(profiles, minCategorySamples);
        return new TasteSpaceSnapshot(
                Collections.unmodifiableMap(byId), space, new CandidateTable(profiles, space), loadedAt);
    }

    /** 평가가 없는 상품도 같은 묶음의 프로필로 조회되게 한다. */
    private void shareProfilesWithinGroups(Map<String, ReviewRepository.FlavorProfile> byId) {
        Map<String, String> groups = reviewRepository.findProductGroups();
        Map<String, ReviewRepository.FlavorProfile> byGroup = new HashMap<>();
        groups.forEach((productId, groupId) -> {
            ReviewRepository.FlavorProfile profile = byId.get(productId);
            if (profile != null) {
                byGroup.put(groupId, profile);
            }
        });
        groups.forEach((productId, groupId) -> {
            ReviewRepository.FlavorProfile profile = byGroup.get(groupId);
            if (profile != null) {
                byId.put(productId, profile);
            }
        });
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onFlavorObservationChanged(FlavorObservationChangedEvent event) {
        evictAll();
    }

    public void evictAll() {
        generation.incrementAndGet();
        cache.invalidateAll();
    }

    public long currentGeneration() {
        return generation.get();
    }

    int cachedSnapshots() {
        return cache.asMap().size();
    }
}
