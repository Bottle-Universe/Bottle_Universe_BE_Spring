package app.bottleuniverse.recommend;

import app.bottleuniverse.review.ReviewProperties;
import app.bottleuniverse.review.ReviewRepository;
import app.bottleuniverse.review.ReviewService;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

@Service
public class RecommendService {

    private final ReviewService reviewService;
    private final TasteSpaceCacheService tasteSpaceCacheService;
    private final ReviewProperties reviewProperties;
    private final ReviewRepository reviewRepository;

    public RecommendService(
            ReviewRepository reviewRepository,
            ReviewService reviewService,
            TasteSpaceCacheService tasteSpaceCacheService,
            ReviewProperties reviewProperties
    ) {
        this.reviewRepository = reviewRepository;
        this.reviewService = reviewService;
        this.tasteSpaceCacheService = tasteSpaceCacheService;
        this.reviewProperties = reviewProperties;
    }

    public RecommendDtos.RecommendationsOut getRecommendations(String productId, int limit) {
        reviewService.requireReviewableProduct(productId);

        RecommendEngine.Settings settings = new RecommendEngine.Settings(
                reviewProperties.getRecommendMinCommonAxes(),
                reviewProperties.getFlavorMinUserReviews(),
                reviewProperties.getRecommendMinSimilarity(),
                reviewProperties.getRecommendOverlapWeight(),
                reviewProperties.getRecommendMaxPerBrand(),
                reviewProperties.getRecommendSignaturePercentile(),
                reviewProperties.getRecommendSignatureMaxGap(),
                reviewProperties.getRecommendCrossCategoryRatio(),
                reviewProperties.getRecommendTrustBonus(),
                reviewProperties.getRecommendShowableBonus(),
                reviewProperties.getRecommendUnseenAxes(),
                reviewProperties.getRecommendWineKindBonus(),
                reviewProperties.getRecommendMinCategorySamples(),
                reviewProperties.getRecommendReasonMaxGap()
        );

        TasteSpaceCacheService.TasteSpaceSnapshot snapshot =
                tasteSpaceCacheService.getSnapshot(settings.minCategorySamples());
        ReviewRepository.FlavorProfile base = snapshot.byProductId().get(productId);
        int knownAxes = base != null ? base.averages().size() : 0;

        List<RecommendEngine.Recommendation> recs = base != null
                ? RecommendEngine.recommend(base, snapshot.candidates(), settings, limit)
                : List.of();

        // 이름과 사진은 고른 술만 읽는다. 모든 후보의 것을 읽으면 상품 표 전체를 읽게 된다.
        Map<String, ReviewRepository.ProductLabel> labels = reviewRepository.findProductLabels(
                recs.stream().map(rec -> rec.profile().productId()).toList());

        long baseUserReviews = base != null ? base.userReviewCount() : 0L;
        boolean baseIncludesAi = base != null && base.aiEvaluationCount() > 0;
        String status = knownAxes >= settings.minCommonAxes() ? "ok" : "insufficient_flavor_data";

        List<RecommendDtos.RecommendationOut> items = recs.stream()
                .filter(rec -> labels.containsKey(rec.profile().productId())) // 스냅샷을 만든 뒤 내린 상품
                .map(rec -> toOut(rec, labels.get(rec.profile().productId())))
                .toList();

        return new RecommendDtos.RecommendationsOut(
                status,
                new RecommendDtos.RecommendationBaseOut(
                        productId,
                        knownAxes,
                        baseUserReviews,
                        baseUserReviews < settings.minUserReviews(),
                        baseIncludesAi
                ),
                items,
                new RecommendDtos.RecommendationSettingsOut(
                        settings.minCommonAxes(),
                        settings.minUserReviews(),
                        settings.minSimilarity()
                )
        );
    }

    private static RecommendDtos.RecommendationOut toOut(
            RecommendEngine.Recommendation rec,
            ReviewRepository.ProductLabel label
    ) {
        ReviewRepository.FlavorProfile profile = rec.profile();
        return new RecommendDtos.RecommendationOut(
                new RecommendDtos.RecommendedProductOut(
                        profile.productId(),
                        label.name(),
                        label.nameKo(),
                        label.nameEn(),
                        profile.brand(),
                        profile.category(),
                        label.imageUrl()
                ),
                RecommendEngine.roundHalfEven(rec.similarity(), 3),
                RecommendEngine.roundHalfEven(rec.rankScore(), 6),
                rec.commonAxes(),
                profile.userReviewCount(),
                profile.aiEvaluationCount(),
                !rec.trusted(),
                profile.aiEvaluationCount() > 0,
                rec.crossCategory(),
                rec.reasons().stream()
                        .map(m -> new RecommendDtos.AxisMatchOut(
                                m.axis(), m.label(), m.base(), m.candidate(), m.baseLevel(), m.candidateLevel()
                        ))
                        .toList(),
                rec.reasonText()
        );
    }
}
