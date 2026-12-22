package app.bottleuniverse.recommend;

import app.bottleuniverse.review.FlavorObservationChangedEvent;
import app.bottleuniverse.review.ReviewRepository;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.Duration;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 전체 활성 상품의 향미 프로필과 {@link TasteSpace} 백분위 분포를 Caffeine L1에 캐싱한다.
 *
 * <ul>
 *   <li>Single-flight 로딩({@link Cache#get}): 캐시 미스 시 동시 요청이 DB {@code GROUP BY}를 중복 실행하지 않는다.</li>
 *   <li>세대(Generation) 키 격리: 커밋 전 읽기가 시작된 스냅샷이 {@code AFTER_COMMIT} 무효화 이후 늦게 저장되더라도
 *       새 세대 키를 조회하는 후속 요청을 절대 오염시키지 않는다.</li>
 *   <li>{@code fallbackExecution = true}: 트랜잭션 내부 발행은 {@code AFTER_COMMIT}에만 실행(롤백 시 무시)되며,
 *       비-트랜잭션 경로(배치·워커 훅 등)에서도 무효화가 조용히 버려지지 않는다.</li>
 * </ul>
 */
@Service
public class TasteSpaceCacheService {

    public static final String CACHE_NAME = "tasteSpace";

    private final ReviewRepository reviewRepository;
    private final AtomicLong generation = new AtomicLong(0);
    private final Cache<String, TasteSpaceSnapshot> cache = Caffeine.newBuilder()
            .maximumSize(64)
            .expireAfterWrite(Duration.ofMinutes(5))
            .recordStats()
            .build();

    public TasteSpaceCacheService(ReviewRepository reviewRepository) {
        this.reviewRepository = reviewRepository;
    }

    public record TasteSpaceSnapshot(
            List<ReviewRepository.FlavorProfile> profiles,
            Map<String, ReviewRepository.FlavorProfile> byProductId,
            TasteSpace space
    ) {
    }

    public TasteSpaceSnapshot getSnapshot(int minCategorySamples) {
        long gen = generation.get();
        String key = "snapshot:" + minCategorySamples + ":g" + gen;
        return cache.get(key, k -> loadSnapshot(minCategorySamples));
    }

    private TasteSpaceSnapshot loadSnapshot(int minCategorySamples) {
        List<ReviewRepository.FlavorProfile> profiles = reviewRepository.findActiveFlavorProfiles();
        Map<String, ReviewRepository.FlavorProfile> byId = new HashMap<>(profiles.size() * 2);
        for (ReviewRepository.FlavorProfile profile : profiles) {
            byId.put(profile.productId(), profile);
        }
        shareProfilesWithinGroups(byId);
        TasteSpace space = new TasteSpace(profiles, minCategorySamples);
        return new TasteSpaceSnapshot(profiles, Collections.unmodifiableMap(byId), space);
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
}
