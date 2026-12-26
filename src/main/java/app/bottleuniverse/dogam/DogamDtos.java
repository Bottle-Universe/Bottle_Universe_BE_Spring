package app.bottleuniverse.dogam;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

public final class DogamDtos {

    private DogamDtos() {
    }

    public record CountryOut(
            String iso,
            String code,
            String nameKo,
            String nameEn,
            long total,
            Map<String, Long> categories,
            Long tasted,
            Map<String, Long> tastedCategories
    ) {
    }

    public record DogamCountriesOut(
            int countryCount,
            long productTotal,
            Long tastedCountryCount,
            List<CountryOut> countries
    ) {
    }

    public record DogamProductOut(
            String id,
            String name,
            String nameKo,
            String nameEn,
            String brand,
            String category,
            String region,
            Double abv,
            String imageUrl,
            String imageProxyUrl
    ) {
    }

    public record DogamItemOut(
            DogamProductOut product,
            @JsonProperty("is_favorite") Boolean isFavorite,
            OffsetDateTime tastedAt
    ) {
    }

    public record DogamProductPageOut(
            CountryOut country,
            List<DogamItemOut> items,
            String nextCursor
    ) {
    }
}
