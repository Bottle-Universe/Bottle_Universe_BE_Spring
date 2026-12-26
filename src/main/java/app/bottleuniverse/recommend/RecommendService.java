package app.bottleuniverse.recommend;

import app.bottleuniverse.review.ReviewProperties;
import app.bottleuniverse.review.ReviewRepository;
import app.bottleuniverse.review.ReviewService;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
public class RecommendService {

    private final ReviewService reviewService;
    private final TasteSpaceCacheService tasteSpaceCacheService;
    private final ReviewProperties reviewProperties;

    public RecommendService(
            ReviewService reviewService,
            TasteSpaceCacheService tasteSpaceCacheService,
            ReviewProperties reviewProperties
    ) {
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
                reviewProperties.getRecommendMinCategorySamples(),
                reviewProperties.getRecommendReasonMaxGap()
        );

        TasteSpaceCacheService.TasteSpaceSnapshot snapshot =
                tasteSpaceCacheService.getSnapshot(settings.minCategorySamples());
        ReviewRepository.FlavorProfile base = snapshot.byProductId().get(productId);
        int knownAxes = base != null ? base.averages().size() : 0;

        List<RecommendEngine.Recommendation> recs = base != null
                ? RecommendEngine.recommend(base, snapshot.profiles(), settings, limit, snapshot.space())
                : List.of();

        long baseUserReviews = base != null ? base.userReviewCount() : 0L;
        boolean baseIncludesAi = base != null && base.aiEvaluationCount() > 0;
        String status = knownAxes >= settings.minCommonAxes() ? "ok" : "insufficient_flavor_data";

        List<RecommendDtos.RecommendationOut> items = recs.stream()
                .map(rec -> new RecommendDtos.RecommendationOut(
                        new RecommendDtos.RecommendedProductOut(
                                rec.profile().productId(),
                                rec.profile().name(),
                                rec.profile().nameKo(),
                                rec.profile().nameEn(),
                                rec.profile().brand(),
                                rec.profile().category(),
                                rec.profile().imageUrl()
                        ),
                        RecommendEngine.roundHalfEven(rec.similarity(), 3),
                        RecommendEngine.roundHalfEven(rec.rankScore(), 6),
                        rec.commonAxes(),
                        rec.profile().userReviewCount(),
                        rec.profile().aiEvaluationCount(),
                        !rec.trusted(),
                        rec.profile().aiEvaluationCount() > 0,
                        rec.crossCategory(),
                        rec.reasons().stream()
                                .map(m -> new RecommendDtos.AxisMatchOut(
                                        m.axis(), m.label(), m.base(), m.candidate(), m.baseLevel(), m.candidateLevel()
                                ))
                                .toList(),
                        rec.reasonText()
                ))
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
}
