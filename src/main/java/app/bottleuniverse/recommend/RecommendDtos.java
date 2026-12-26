package app.bottleuniverse.recommend;

import java.util.List;

public final class RecommendDtos {

    private RecommendDtos() {
    }

    public record RecommendedProductOut(
            String id,
            String name,
            String nameKo,
            String nameEn,
            String brand,
            String category,
            String imageUrl
    ) {
    }

    public record AxisMatchOut(
            String axis,
            String label,
            double base,
            double candidate,
            String baseLevel,
            String candidateLevel
    ) {
    }

    public record RecommendationOut(
            RecommendedProductOut product,
            double similarity,
            double rankScore,
            int commonAxes,
            long userReviewCount,
            long aiEvaluationCount,
            boolean insufficientReviews,
            boolean includesAi,
            boolean crossCategory,
            List<AxisMatchOut> reasons,
            String reasonText
    ) {
    }

    public record RecommendationBaseOut(
            String productId,
            int knownAxes,
            long userReviewCount,
            boolean insufficientReviews,
            boolean includesAi
    ) {
    }

    public record RecommendationSettingsOut(
            int minCommonAxes,
            int minUserReviews,
            double minSimilarity
    ) {
    }

    public record RecommendationsOut(
            String status,
            RecommendationBaseOut base,
            List<RecommendationOut> items,
            RecommendationSettingsOut settings
    ) {
    }
}
