package app.bottleuniverse.recommend;

import app.bottleuniverse.review.FlavorObservationChangedEvent;
import app.bottleuniverse.review.ReviewProperties;
import app.bottleuniverse.review.ReviewRepository;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 전체 활성 상품의 향미 프로필과 {@link TasteSpace} 백분위 분포를 Caffeine L1에 캐싱한다.
 * {@code flavor_observations} 변경 트랜잭션이 실제 커밋된 직후에만({@code AFTER_COMMIT}) 무효화한다.
 */
@Service
public class TasteSpaceCacheService {

    public static final String CACHE_NAME = "tasteSpace";

    private final ReviewRepository reviewRepository;
    private final ReviewProperties reviewProperties;
    private final CacheManager cacheManager;

    public TasteSpaceCacheService(
            ReviewRepository reviewRepository,
            ReviewProperties reviewProperties,
            CacheManager cacheManager
    ) {
        this.reviewRepository = reviewRepository;
        this.reviewProperties = reviewProperties;
        this.cacheManager = cacheManager;
    }

    public record TasteSpaceSnapshot(
            List<ReviewRepository.FlavorProfile> profiles,
            Map<String, ReviewRepository.FlavorProfile> byProductId,
            TasteSpace space
    ) {
    }

    @Cacheable(cacheNames = CACHE_NAME, key = "'snapshot:' + #minCategorySamples")
    public TasteSpaceSnapshot getSnapshot(int minCategorySamples) {
        List<ReviewRepository.FlavorProfile> profiles = reviewRepository.findActiveFlavorProfiles();
        Map<String, ReviewRepository.FlavorProfile> byId = new HashMap<>(profiles.size() * 2);
        for (ReviewRepository.FlavorProfile profile : profiles) {
            byId.put(profile.productId(), profile);
        }
        TasteSpace space = new TasteSpace(profiles, minCategorySamples);
        return new TasteSpaceSnapshot(profiles, Collections.unmodifiableMap(byId), space);
    }

    public TasteSpaceSnapshot getDefaultSnapshot() {
        return getSnapshot(reviewProperties.getRecommendMinCategorySamples());
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onFlavorObservationChanged(FlavorObservationChangedEvent event) {
        evictAll();
    }

    public void evictAll() {
        Cache cache = cacheManager.getCache(CACHE_NAME);
        if (cache != null) {
            cache.clear();
        }
    }
}
