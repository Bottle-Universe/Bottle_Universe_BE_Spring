package app.bottleuniverse.lookup;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class LookupMatcherParityTest {

    @Test
    void textNormalizerMatchesPythonNormalizePyExactBehavior() {
        assertThat(TextNormalizer.normText("하이랜드파크 12년!")).isEqualTo("highland park 12년");
        // TOKEN_ALIAS expands "하이랜드파크" -> "highland park", then tokens() drops NOISE_TOKEN "highland"
        assertThat(TextNormalizer.tokens("하이랜드파크 12")).containsExactly("park", "12");
        assertThat(TextNormalizer.tokens("라프로익 10 Single Malt Scotch Whisky"))
                .containsExactly("laphroaig", "10");
        assertThat(TextNormalizer.tokens("Glenfidich 12yr")).containsExactly("glenfiddich", "12yr");
        assertThat(TextNormalizer.tokens("男山 純米大吟醸")).containsExactly("男山", "純米大吟醸");
        // P1-6: Full-width CJK space (U+3000), NBSP (U+00A0), tabs, newlines & full-width punctuation
        assertThat(TextNormalizer.tokens("純米\u3000大吟醸")).containsExactly("純米", "大吟醸");
        assertThat(TextNormalizer.tokens("glen\u00a0moray\t12\n")).containsExactly("glen", "moray", "12");
        assertThat(TextNormalizer.tokens("라프로익！１０")).containsExactly("laphroaig", "１０");

        assertThat(TextNormalizer.normAge("12yr")).isEqualTo(12);
        assertThat(TextNormalizer.normAge("18 years")).isEqualTo(18);
        assertThat(TextNormalizer.normAge("12년")).isEqualTo(12);
        assertThat(TextNormalizer.normAge(16)).isEqualTo(16);
        assertThat(TextNormalizer.normAge("")).isNull();
        assertThat(TextNormalizer.normAge(null)).isNull();
    }

    @Test
    void sequenceMatcherMatchesPythonDifflibRatioExactly() {
        // Precomputed with Python 3.10 difflib.SequenceMatcher(None, a, b).ratio()
        assertThat(SequenceMatcher.ratio("lagavulin 16", "lagavulin 16")).isEqualTo(1.0);
        assertThat(SequenceMatcher.ratio("laphroaig 10", "laphroaig 10 islay")).isCloseTo(0.8, within(1e-9));
        assertThat(SequenceMatcher.ratio("macallan 12 sherry", "macallan 12 double"))
                .isCloseTo(2.0 * 13 / (18 + 18), within(1e-9));
        assertThat(SequenceMatcher.ratio("ardbeg", "laphroaig")).isCloseTo(2.0 * 3 / (6 + 9), within(1e-9));
        assertThat(SequenceMatcher.ratio("", "")).isEqualTo(1.0);
        assertThat(SequenceMatcher.ratio("abc", "")).isEqualTo(0.0);
        // UTF-32 code-point parity: "🥃a" vs "🥃b" has 2 code points each -> 2*1 / (2+2) = 0.5 (UTF-16 would wrongly yield 0.667)
        assertThat(SequenceMatcher.ratio("🥃a", "🥃b")).isCloseTo(0.5, within(1e-9));
    }

    @Test
    void sixGoldQueriesRankExactMatchesAboveThetaHigh() {
        List<LookupModels.CatalogProductRecord> catalog = List.of(
                prod("w_laph10", "Laphroaig 10 Year Old", "Laphroaig", "위스키", 40.0,
                        Map.of("producer", "Laphroaig", "age", 10, "abv", 40.0)),
                prod("w_mac12", "Macallan 12 Sherry Oak", "Macallan", "위스키", 40.0,
                        Map.of("producer", "Macallan", "age", 12, "cask", "Sherry Oak", "abv", 40.0)),
                prod("w_lag16", "Lagavulin 16", "Lagavulin", "위스키", 43.0,
                        Map.of("producer", "Lagavulin", "age", 16, "abv", 43.0)),
                prod("w_gf12", "Glenfiddich 12", "Glenfiddich", "위스키", 40.0,
                        Map.of("producer", "Glenfiddich", "age", 12, "abv", 40.0)),
                prod("s_otoko", "男山 純米大吟醸", "男山", "사케", 16.0,
                        Map.of("producer", "男山", "grade", "純米大吟醸", "abv", 16.0)),
                prod("v_margaux", "Chateau Margaux 2015", "Chateau Margaux", "와인", 13.5,
                        Map.of("producer", "Chateau Margaux", "vintage", 2015, "abv", 13.5))
        );

        LookupMatcher matcher = new LookupMatcher(catalog, null, null);

        // 1. Korean alias query: 라프로익 10
        assertTopHit(matcher, new LookupModels.LabelExtraction("라프로익", null, "10", "10년", 40.0, null, null, null, null, 0.95), "w_laph10");
        // 2. Korean alias + cask: 맥캘란 12 셰리
        assertTopHit(matcher, new LookupModels.LabelExtraction("맥캘란", null, "12 셰리", "12", 40.0, "셰리", null, null, null, 0.95), "w_mac12");
        // 3. Exact English whisky: Lagavulin 16
        assertTopHit(matcher, new LookupModels.LabelExtraction("Lagavulin", null, "16", "16yr", 43.0, null, null, null, null, 0.95), "w_lag16");
        // 4. OCR typo alias: Glenfidich 12
        assertTopHit(matcher, new LookupModels.LabelExtraction("Glenfidich", null, "12", "12", 40.0, null, null, null, null, 0.95), "w_gf12");
        // 5. CJK Sake: 男山 純米大吟醸
        assertTopHit(matcher, new LookupModels.LabelExtraction("男山", null, "純米大吟醸", null, 16.0, null, null, "사케", null, 0.95), "s_otoko");
        // 6. Wine with vintage: Chateau Margaux 2015
        assertTopHit(matcher, new LookupModels.LabelExtraction("Chateau Margaux", null, "2015", null, 13.5, null, "2015", "와인", null, 0.95), "v_margaux");
    }

    private void assertTopHit(LookupMatcher matcher, LookupModels.LabelExtraction ex, String expectedId) {
        List<LookupModels.RankedCandidate> ranked = matcher.rank(ex);
        assertThat(ranked).isNotEmpty();
        assertThat(ranked.get(0).product().id()).isEqualTo(expectedId);
        assertThat(ranked.get(0).score()).isGreaterThanOrEqualTo(HybridLookupService.THETA_HIGH);
    }

    private static LookupModels.CatalogProductRecord prod(
            String id, String name, String brand, String category, Double abv, Map<String, Object> attrs
    ) {
        return new LookupModels.CatalogProductRecord(
                id, name, brand, category, "", abv, "", "", "", attrs, "gold", null
        );
    }
}
