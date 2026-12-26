package app.bottleuniverse.personal;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class PersonalDtos {

    private PersonalDtos() {
    }

    public record PersonalProductOut(
            String id,
            String name,
            String nameKo,
            String nameEn,
            String brand,
            String category,
            String country,
            String region,
            Double abv,
            String imageUrl,
            String imageProxyUrl,
            @JsonProperty("is_active") boolean isActive
    ) {
    }

    public record CollectionStateOut(
            String productId,
            @JsonProperty("is_favorite") boolean isFavorite,
            boolean tasted,
            OffsetDateTime tastedAt,
            OffsetDateTime updatedAt
    ) {
    }

    public record CollectionItemOut(
            PersonalProductOut product,
            @JsonProperty("is_favorite") boolean isFavorite,
            OffsetDateTime tastedAt,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt
    ) {
    }

    public record CollectionPageOut(
            List<CollectionItemOut> items,
            String nextCursor
    ) {
    }

    public record CountOut(String value, long count) {
    }

    public record CollectionSummaryOut(
            long tastedCount,
            long favoriteCount,
            List<CountOut> categories,
            List<CountOut> countries,
            Double averageAbv
    ) {
    }

    /**
     * Raw ISO-8601 string is accepted so we can distinguish naive timestamps
     * ({@code 422 tasted_at_timezone_required}) from malformed timestamps ({@code 422 validation_error}).
     */
    public record TastedRequest(String tastedAt) {
    }

    public record TastedBatchItemRequest(
            @NotBlank @Size(min = 1, max = 200) String productId,
            String tastedAt
    ) {
    }

    public record TastedBatchRequest(
            @NotEmpty @Size(min = 1, max = 100) List<@NotNull @Valid TastedBatchItemRequest> items
    ) {
    }

    public record TastedBatchOut(List<CollectionStateOut> items) {
    }

    public record ScanCandidateOut(String productId, Double score) {
    }

    public record ScanOut(
            UUID id,
            String resultStatus,
            PersonalProductOut matchedProduct,
            Map<String, Object> extraction,
            List<ScanCandidateOut> candidates,
            Double matchScore,
            Double extractionConfidence,
            OffsetDateTime createdAt
    ) {
    }

    public record ScanPageOut(
            List<ScanOut> items,
            String nextCursor
    ) {
    }

    public record TasteAxisOut(
            String axis,
            String label,
            double average,
            double position,
            String level,
            int productCount
    ) {
    }

    public record TasteCountryOut(
            String iso,
            String name,
            long count
    ) {
    }

    public record TasteRecentOut(
            PersonalProductOut product,
            OffsetDateTime tastedAt
    ) {
    }

    public record TasteReportOut(
            long tastedCount,
            long flavorProductCount,
            boolean enoughData,
            List<TasteAxisOut> axes,
            List<TasteAxisOut> topAxes,
            String summaryText,
            String trendText,
            List<String> earlierTopAxes,
            List<String> recentTopAxes,
            List<CountOut> categories,
            List<TasteCountryOut> countries,
            Double averageAbv,
            List<TasteRecentOut> recent
    ) {
    }
}
