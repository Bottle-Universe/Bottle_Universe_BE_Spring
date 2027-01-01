package app.bottleuniverse.lookup;

import jakarta.validation.constraints.NotNull;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

public final class LookupModels {

    private LookupModels() {
    }

    public record LabelExtraction(
            String producer,
            String brand,
            String expression,
            String age,
            Double abv,
            String cask,
            String vintage,
            String category,
            String country,
            Double confidence
    ) {
        /** 앱의 이름 검색은 검색어를 {@code producer} 하나에만 담아 보낸다. */
        public boolean isTypedSearch() {
            return producer != null && !producer.isBlank()
                    && Stream.of(brand, expression, age, abv, cask, vintage, category, country).allMatch(Objects::isNull);
        }

        public String queryKey() {
            Integer normAge = TextNormalizer.normAge(age);
            Integer normVintage = TextNormalizer.normAge(vintage);
            String joined = String.join(" ",
                    nullToEmpty(producer),
                    nullToEmpty(brand),
                    nullToEmpty(expression),
                    normAge != null ? normAge.toString() : "",
                    normVintage != null ? normVintage.toString() : ""
            );
            return String.join(" ", TextNormalizer.tokens(joined));
        }

        public String queryDoc() {
            StringBuilder sb = new StringBuilder();
            appendIfPresent(sb, producer);
            appendIfPresent(sb, brand);
            appendIfPresent(sb, expression);
            appendIfPresent(sb, cask);
            return String.join(" ", TextNormalizer.tokens(sb.toString()));
        }

        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("producer", producer);
            map.put("brand", brand);
            map.put("expression", expression);
            map.put("age", age);
            map.put("abv", abv);
            map.put("cask", cask);
            map.put("vintage", vintage);
            map.put("category", category);
            map.put("country", country);
            map.put("confidence", confidence);
            return map;
        }

        private static void appendIfPresent(StringBuilder sb, String v) {
            if (v != null && !v.isEmpty()) {
                if (!sb.isEmpty()) {
                    sb.append(' ');
                }
                sb.append(v);
            }
        }
    }

    public record CatalogProductRecord(
            String id,
            String name,
            String brand,
            String category,
            String variety,
            Double abv,
            String country,
            String region,
            String description,
            Map<String, Object> attributes,
            String source,
            PrecomputedFlavor precomputedFlavor,
            String nameKo,
            String nameEn
    ) {
        /** 한글·영문 이름이 없는 상품(웹에서 찾은 상품 등). */
        public CatalogProductRecord(
                String id,
                String name,
                String brand,
                String category,
                String variety,
                Double abv,
                String country,
                String region,
                String description,
                Map<String, Object> attributes,
                String source,
                PrecomputedFlavor precomputedFlavor
        ) {
            this(id, name, brand, category, variety, abv, country, region, description, attributes, source,
                    precomputedFlavor, null, null);
        }

        public CatalogProductRecord withBrand(String newBrand) {
            return new CatalogProductRecord(id, name, newBrand, category, variety, abv, country, region, description,
                    attributes, source, precomputedFlavor, nameKo, nameEn);
        }

        public boolean hasDisplayName() {
            return nameKo != null || nameEn != null;
        }

        public String matchKey() {
            Map<String, Object> a = attributes != null ? attributes : Map.of();
            String joined = String.join(" ",
                    str(a.get("producer")),
                    nullToEmpty(brand),
                    nullToEmpty(name),
                    str(a.get("age")),
                    str(a.get("vintage"))
            );
            return String.join(" ", TextNormalizer.tokens(joined));
        }

        public String docText() {
            Map<String, Object> a = attributes != null ? attributes : Map.of();
            String joined = String.join(" ",
                    nullToEmpty(name),
                    nullToEmpty(brand),
                    str(a.get("producer")),
                    str(a.get("cask")),
                    str(a.get("varietal")),
                    str(a.get("style")),
                    str(a.get("grade")),
                    nullToEmpty(variety),
                    nullToEmpty(region),
                    nullToEmpty(description)
            );
            return String.join(" ", TextNormalizer.tokens(joined));
        }

        public Map<String, Object> toPublicRecord() {
            String desc = description != null ? description : "";
            String truncated = desc.length() > 200 ? desc.substring(0, 200) + "…" : desc;
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", id);
            out.put("name", name);
            out.put("name_ko", nameKo);
            out.put("name_en", nameEn);
            out.put("category", category);
            out.put("variety", nullToEmpty(variety));
            out.put("country", nullToEmpty(country));
            out.put("region", nullToEmpty(region));
            out.put("abv", abv);
            out.put("attributes", attributes != null ? attributes : Map.of());
            out.put("description", truncated);
            out.put("source", nullToEmpty(source));
            if (precomputedFlavor != null) {
                out.put("coordinates", Map.of(
                        "x", precomputedFlavor.x(),
                        "y", precomputedFlavor.y(),
                        "z", precomputedFlavor.z()
                ));
                out.put("flavor", precomputedFlavor.flavorPublic());
            }
            return out;
        }
    }

    public record PrecomputedFlavor(double x, double y, double z, Map<String, Object> flavorPublic) {
    }

    public record ExtractionRequest(
            String producer,
            String distillery,
            String brand,
            String expression,
            String age,
            Double abv,
            String cask,
            String vintage,
            String category,
            String country,
            Boolean webSearch
    ) {
        public LabelExtraction toExtraction() {
            String resolvedProducer = (producer != null && !producer.isBlank()) ? producer : distillery;
            return new LabelExtraction(
                    resolvedProducer, brand, expression, age, abv, cask, vintage, category, country, null
            );
        }
    }

    public record ScanBase64Request(@NotNull String imageBase64, String mime) {
    }

    public record RankedCandidate(CatalogProductRecord product, double score, Map<String, Object> why) {
    }

    private static String nullToEmpty(String s) {
        return s != null ? s : "";
    }

    private static String str(Object o) {
        return o != null ? String.valueOf(o) : "";
    }
}
