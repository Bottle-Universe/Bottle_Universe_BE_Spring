package app.bottleuniverse.review;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class ReviewDtos {

    private ReviewDtos() {
    }

    public sealed interface ParsedReviewRequest permits ShortReviewPayload, LongReviewPayload {
    }

    public record ShortReviewPayload(Map<String, Integer> scores) implements ParsedReviewRequest {
    }

    public record LongReviewPayload(String body) implements ParsedReviewRequest {
    }

    public record ReviewAuthorOut(String nickname) {
    }

    public record ReviewProductOut(
            String id,
            String name,
            String nameKo,
            String nameEn,
            String category,
            @JsonProperty("is_active") boolean isActive
    ) {
    }

    public record ReviewAnalysisOut(
            String status,
            int attempts,
            String errorCode,
            OffsetDateTime analyzedAt
    ) {
    }

    public record ReviewOut(
            UUID id,
            String productId,
            String type,
            String body,
            Map<String, Integer> scores,
            ReviewAnalysisOut analysis,
            ReviewAuthorOut author,
            ReviewProductOut product,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt
    ) {
    }

    public record ReviewPageOut(
            List<ReviewOut> items,
            String nextCursor
    ) {
    }

    public record FlavorAxisStatOut(
            String axis,
            String label,
            Double average,
            long count
    ) {
    }

    public record ProductFlavorOut(
            String productId,
            List<FlavorAxisStatOut> axes,
            long reviewCount,
            long userReviewCount,
            long appScoredReviewCount,
            long externalScoredReviewCount,
            long aiEvaluationCount,
            int minUserReviews,
            boolean insufficientReviews,
            boolean includesAi
    ) {
    }
}
