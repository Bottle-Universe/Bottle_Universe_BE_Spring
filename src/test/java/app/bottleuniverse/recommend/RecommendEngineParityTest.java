package app.bottleuniverse.recommend;

import app.bottleuniverse.catalog.WineKind;
import app.bottleuniverse.flavor.FlavorAxes;
import app.bottleuniverse.review.ReviewRepository;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RecommendEngineParityTest {

    private static ReviewRepository.FlavorProfile profile(
            String id, String brand, String category, Map<String, Double> averages, long userReviews
    ) {
        return profile(id, brand, category, false, averages, userReviews);
    }

    private static ReviewRepository.FlavorProfile profile(
            String id, String brand, String category, boolean showable, Map<String, Double> averages, long userReviews
    ) {
        return new ReviewRepository.FlavorProfile(id, brand, category, showable, null, averages, userReviews, 0);
    }

    private static ReviewRepository.FlavorProfile wine(String id, WineKind kind, Map<String, Double> averages) {
        return new ReviewRepository.FlavorProfile(id, "", "와인", false, kind, averages, 0, 1);
    }

    private static List<RecommendEngine.Recommendation> recommend(
            ReviewRepository.FlavorProfile base, List<ReviewRepository.FlavorProfile> all,
            RecommendEngine.Settings settings, int limit
    ) {
        TasteSpace space = new TasteSpace(all, settings.minCategorySamples());
        return RecommendEngine.recommend(base, new CandidateTable(all, space), settings, limit);
    }

    @Test
    void tasteSpaceUsesMidRankPercentileWhenEnoughSamplesElseDividesByTen() {
        List<ReviewRepository.FlavorProfile> small = List.of(
                profile("p1", "B1", "위스키", Map.of("sweet", 2.0), 3),
                profile("p2", "B2", "위스키", Map.of("sweet", 8.0), 3)
        );
        TasteSpace smallSpace = new TasteSpace(small, 30);
        assertThat(smallSpace.percentile("위스키", "sweet", 8.0)).isCloseTo(0.8, within(1e-9));

        List<ReviewRepository.FlavorProfile> large = new ArrayList<>();
        // Values: 1, 2, 2, 4 (with minSamples=4)
        large.add(profile("a", "B", "위스키", Map.of("sweet", 1.0), 3));
        large.add(profile("b", "B", "위스키", Map.of("sweet", 2.0), 3));
        large.add(profile("c", "B", "위스키", Map.of("sweet", 2.0), 3));
        large.add(profile("d", "B", "위스키", Map.of("sweet", 4.0), 3));
        TasteSpace exactSpace = new TasteSpace(large, 4);
        // Mid-rank for 2.0: below=1, equal=2 -> (1 + 2/2) / 4 = 0.5
        assertThat(exactSpace.percentile("위스키", "sweet", 2.0)).isCloseTo(0.5, within(1e-9));
        // Mid-rank for 1.0: (0 + 0.5) / 4 = 0.125
        assertThat(exactSpace.percentile("위스키", "sweet", 1.0)).isCloseTo(0.125, within(1e-9));
        assertThat(TasteSpace.level(0.7)).isEqualTo("높음");
        assertThat(TasteSpace.level(0.5)).isEqualTo("보통");
        assertThat(TasteSpace.level(0.2)).isEqualTo("낮음");
    }

    @Test
    void signatureAxisBlocksHighPeatWhiskyMatchingNonPeatWhisky() {
        var settings = RecommendEngine.Settings.defaults();
        var base = profile("ardbeg", "Ardbeg", "위스키",
                Map.of("peat_smoky", 9.5, "body", 7.0, "finish", 8.0, "spicy", 5.0), 5);
        var sherryNoPeat = profile("macallan", "Macallan", "위스키",
                Map.of("body", 7.0, "finish", 8.0, "spicy", 5.0), 5);
        var peatedMatch = profile("laphroaig", "Laphroaig", "위스키",
                Map.of("peat_smoky", 9.0, "body", 7.0, "finish", 8.0, "spicy", 5.0), 5);

        List<ReviewRepository.FlavorProfile> all = List.of(base, sherryNoPeat, peatedMatch);
        var recs = recommend(base, all, settings, 10);

        assertThat(recs).extracting(r -> r.profile().productId()).containsExactly("laphroaig");
        assertThat(recs.get(0).reasonText()).contains("피트·스모키").endsWith("수준이 비슷해요");
    }

    @Test
    void crossCategoryExcludesStructuralAxesAndEnforcesBrandAndCrossCategoryLimits() {
        var settings = RecommendEngine.Settings.defaults();
        var base = profile("base_w", "BaseBrand", "위스키",
                Map.of("sweet", 6.0, "fruity", 7.0, "oak_vanilla", 6.0, "alcohol", 8.0, "tannin", 1.0), 5);

        // Same brand 3 times -> max_per_brand=2 must drop 3rd
        var sameBrand1 = profile("sb1", "Glen", "위스키",
                Map.of("sweet", 6.0, "fruity", 7.0, "oak_vanilla", 6.0, "alcohol", 8.0, "tannin", 1.0), 5);
        var sameBrand2 = profile("sb2", "Glen", "위스키",
                Map.of("sweet", 6.0, "fruity", 7.0, "oak_vanilla", 6.0, "alcohol", 8.0, "tannin", 1.0), 4);
        var sameBrand3 = profile("sb3", "Glen", "위스키",
                Map.of("sweet", 6.0, "fruity", 7.0, "oak_vanilla", 6.0, "alcohol", 8.0, "tannin", 1.0), 3);

        // Cross-category wine with very different alcohol/tannin (structural axes excluded!)
        var wineMatch = profile("wine1", "Chateau", "와인",
                Map.of("sweet", 6.0, "fruity", 7.0, "oak_vanilla", 6.0, "alcohol", 2.0, "tannin", 9.0), 5);

        // Cross-category beer sharing only 2 non-structural axes + alcohol -> excluded (< 3 common non-structural)
        var beerInsufficient = profile("beer_bad", "Brew", "맥주",
                Map.of("sweet", 6.0, "fruity", 7.0, "alcohol", 8.0), 5);

        List<ReviewRepository.FlavorProfile> all = List.of(base, sameBrand1, sameBrand2, sameBrand3, wineMatch, beerInsufficient);
        var recs = recommend(base, all, settings, 5);

        assertThat(recs).extracting(r -> r.profile().productId())
                .containsExactlyInAnyOrder("sb1", "sb2", "wine1");
        var wineRec = recs.stream().filter(r -> r.profile().productId().equals("wine1")).findFirst().orElseThrow();
        assertThat(wineRec.crossCategory()).isTrue();
        assertThat(wineRec.similarity()).isCloseTo((3 * 1.0 + 2 * 0.7) / 5, within(1e-9));
        assertThat(wineRec.commonAxes()).isEqualTo(3);
    }

    @Test
    void showableProductsComeFirstOnlyWhenNearlyAsSimilar() {
        var settings = RecommendEngine.Settings.defaults();
        var base = profile("base", "A", "위스키", Map.of("sweet", 5.0, "fruity", 5.0, "body", 5.0), 5);
        var same = profile("same", "B", "위스키", Map.of("sweet", 5.0, "fruity", 5.0, "body", 5.0), 5);
        var closeWithPhoto = profile("close_photo", "C", "위스키", true,
                Map.of("sweet", 5.0, "fruity", 5.0, "body", 6.0), 5);
        var closeWithoutPhoto = profile("close_plain", "D", "위스키",
                Map.of("sweet", 5.0, "fruity", 5.0, "body", 6.0), 5);
        var farWithPhoto = profile("far_photo", "E", "위스키", true,
                Map.of("sweet", 5.0, "fruity", 5.0, "body", 9.0), 5);

        var recs = recommend(base, List.of(base, same, closeWithPhoto, closeWithoutPhoto, farWithPhoto), settings, 10);

        // 유사도 0.86은 5%를 더해 0.88을 앞서지만, 0.80은 더해도 앞서지 못한다. 보여 주는 유사도는 그대로다.
        assertThat(recs).extracting(r -> r.profile().productId())
                .containsExactly("close_photo", "same", "close_plain", "far_photo");
        assertThat(recs.get(0).similarity()).isEqualTo(recs.get(2).similarity());
    }

    /** 몇 항목만 같다고 100%라고 하지 않는다. 많이 견줄수록 본 그대로에 가까워진다. */
    @Test
    void similarityIsLoweredWhenFewAxesAreCompared() {
        var settings = RecommendEngine.Settings.defaults();
        Map<String, Double> five = Map.of("sweet", 5.0, "acidity", 6.0, "body", 5.0, "finish", 6.0, "fruity", 7.0);
        Map<String, Double> eight = new LinkedHashMap<>(five);
        eight.putAll(Map.of("spicy", 3.0, "oak_vanilla", 4.0, "floral_herbal", 5.0));
        var base = profile("base", "", "와인", eight, 0);
        var fewAxes = profile("few", "", "와인", five, 0);
        var manyAxes = profile("many", "", "와인", eight, 0);

        var recs = recommend(base, List.of(base, fewAxes, manyAxes), settings, 10);
        assertThat(recs).extracting(r -> r.profile().productId()).containsExactly("many", "few");
        assertThat(recs.get(0).similarity()).isCloseTo((8 + 2 * 0.7) / 10, within(1e-9));
        assertThat(recs.get(1).similarity()).isCloseTo((5 + 2 * 0.7) / 7, within(1e-9));

        // 후보를 거르는 기준은 낮추기 전의 값이다. 항목 셋이 0.8씩 비슷한 술은 0.76으로 보이지만 빠지지 않는다.
        var three = profile("three", "", "와인", Map.of("sweet", 5.0, "body", 5.0, "fruity", 5.0), 0);
        var edge = profile("edge", "", "와인", Map.of("sweet", 7.0, "body", 7.0, "fruity", 6.9), 0);
        var beyond = profile("beyond", "", "와인", Map.of("sweet", 7.0, "body", 7.0, "fruity", 7.3), 0);
        assertThat(recommend(three, List.of(three, edge, beyond), settings, 10)).singleElement().satisfies(rec -> {
            assertThat(rec.profile().productId()).isEqualTo("edge");
            assertThat(rec.similarity()).isLessThan(settings.minSimilarity());
        });
    }

    @Test
    void sameKindOfWineComesFirstOnlyWhenNearlyAsSimilar() {
        var settings = RecommendEngine.Settings.defaults();
        Map<String, Double> taste = Map.of("sweet", 5.0, "fruity", 5.0, "body", 5.0);
        Map<String, Double> close = Map.of("sweet", 5.0, "fruity", 5.0, "body", 5.5);
        Map<String, Double> far = Map.of("sweet", 5.0, "fruity", 5.0, "body", 8.0);
        var base = wine("base", WineKind.RED, taste);
        var white = wine("a_white", WineKind.WHITE, taste);
        var unknown = wine("b_unknown", null, taste);
        var closeRed = wine("c_red", WineKind.RED, close);
        var farRed = wine("d_red", WineKind.RED, far);

        var recs = recommend(base, List.of(base, white, unknown, closeRed, farRed), settings, 10);
        // 조금 덜 비슷한 레드가 화이트보다 앞서지만, 많이 덜 비슷한 레드는 그러지 못한다. 화이트도 그대로 나온다.
        assertThat(recs).extracting(r -> r.profile().productId())
                .containsExactly("c_red", "a_white", "b_unknown", "d_red");
        assertThat(recs.get(0).similarity()).isLessThan(recs.get(1).similarity());

        // 종류를 모르는 와인끼리는 같은 종류로 치지 않는다.
        assertThat(recommend(unknown, List.of(unknown, wine("z_unknown", null, close), white), settings, 10))
                .extracting(r -> r.profile().productId()).containsExactly("a_white", "z_unknown");
    }

    /** 배열로 한꺼번에 계산한 결과가, 후보를 하나씩 견주어 모두 정렬한 결과와 같아야 한다. */
    @Test
    void rankingAllCandidatesAtOnceEqualsComparingThemOneByOne() {
        Random random = new Random(20270101);
        int compared = 0;
        for (int round = 0; round < 60; round++) {
            List<ReviewRepository.FlavorProfile> all = randomProfiles(random, 400);
            // 표본이 모자라 점수를 10으로 나누는 경우와 백분위를 쓰는 경우를 번갈아 본다.
            var settings = new RecommendEngine.Settings(3, 3, round % 3 == 0 ? 0.0 : 0.8, 0.2, 2, 0.9, 0.25, 0.34,
                    0.05, 0.05, round % 4, 0.03, round % 2 == 0 ? 30 : 10_000, 0.2);
            TasteSpace space = new TasteSpace(all, settings.minCategorySamples());
            CandidateTable table = new CandidateTable(all, space);
            for (int i = 0; i < 10; i++) {
                var base = all.get(random.nextInt(all.size()));
                int limit = 1 + random.nextInt(20);
                var expected = compareOneByOne(base, all, settings, limit, space);
                assertThat(RecommendEngine.recommend(base, table, settings, limit)).isEqualTo(expected);
                compared += expected.size();
            }
        }
        assertThat(compared).isGreaterThan(1_000);
    }

    private static List<ReviewRepository.FlavorProfile> randomProfiles(Random random, int count) {
        List<String> categories = List.of("위스키", "와인", "맥주", "사케");
        List<ReviewRepository.FlavorProfile> profiles = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            Map<String, Double> averages = new LinkedHashMap<>();
            for (String axis : FlavorAxes.AXES) {
                if (random.nextInt(3) > 0) {
                    averages.put(axis, random.nextInt(21) / 2.0); // 값이 자주 겹쳐 같은 순위 점수도 나온다.
                }
            }
            String brand = random.nextInt(4) == 0 ? "" : "Brand " + random.nextInt(15);
            String category = categories.get(random.nextInt(4));
            WineKind kind = category.equals("와인") && random.nextInt(5) > 0 ? WineKind.values()[random.nextInt(4)] : null;
            profiles.add(new ReviewRepository.FlavorProfile("p" + i, brand, category, random.nextBoolean(), kind,
                    averages, random.nextInt(6), 0));
        }
        return profiles;
    }

    private static List<RecommendEngine.Recommendation> compareOneByOne(
            ReviewRepository.FlavorProfile base, List<ReviewRepository.FlavorProfile> all,
            RecommendEngine.Settings settings, int limit, TasteSpace space
    ) {
        if (base.averages().size() < settings.minCommonAxes()) {
            return List.of();
        }
        Comparator<RecommendEngine.Recommendation> order = Comparator
                .comparingDouble((RecommendEngine.Recommendation r) -> -r.rankScore())
                .thenComparingLong(r -> -r.profile().userReviewCount())
                .thenComparing(r -> r.profile().productId());
        List<RecommendEngine.Recommendation> scored = all.stream()
                .filter(candidate -> !candidate.productId().equals(base.productId()))
                .map(candidate -> RecommendEngine.compare(base, candidate, settings, space, space.positions(base)))
                .filter(Objects::nonNull)
                .sorted(order)
                .toList();

        int maxCross = Math.max(1, (int) (limit * settings.crossCategoryRatio()));
        List<RecommendEngine.Recommendation> picked = new ArrayList<>();
        // 첫 번째에는 다른 주종을 몫까지만 담고, 자리가 남으면 두 번째에 다른 주종으로 채운다.
        for (boolean fillWithCross : new boolean[]{false, true}) {
            for (RecommendEngine.Recommendation rec : scored) {
                long crossTaken = picked.stream().filter(RecommendEngine.Recommendation::crossCategory).count();
                String brand = rec.profile().brand();
                long sameBrand = picked.stream().filter(r -> r.profile().brand().equals(brand)).count();
                boolean allowed = fillWithCross ? rec.crossCategory() : !rec.crossCategory() || crossTaken < maxCross;
                if (picked.size() < limit && allowed && !picked.contains(rec)
                        && (brand.isEmpty() || sameBrand < settings.maxPerBrand())) {
                    picked.add(rec);
                }
            }
        }
        return picked.stream().sorted(order).toList();
    }

    @Test
    void binaryExactRoundingMatchesPythonRoundAndCacheGenerationPreventsStalePutRace() throws Exception {
        // Exact Python round() binary ties-to-even parity
        assertThat(RecommendEngine.roundHalfEven(0.35, 1)).isEqualTo(0.3);
        assertThat(RecommendEngine.roundHalfEven(107.0 / 40.0, 2)).isEqualTo(2.67);

        // Stale-put race test: Reader A starts loading gen=0 -> Writer B commits & evicts (gen=1) ->
        // Reader A finishes loading stale data -> Reader C MUST see fresh gen=1 data!
        ReviewRepository mockRepo = mock(ReviewRepository.class);
        CountDownLatch readerAEntered = new CountDownLatch(1);
        CountDownLatch releaseReaderA = new CountDownLatch(1);
        AtomicInteger callCount = new AtomicInteger(0);

        var staleProfile = profile("stale_p", "B", "위스키", Map.of("sweet", 1.0), 1);
        var freshProfile = profile("fresh_p", "B", "위스키", Map.of("sweet", 9.0), 1);

        when(mockRepo.findActiveFlavorProfiles()).thenAnswer(inv -> {
            int n = callCount.incrementAndGet();
            if (n == 1) {
                readerAEntered.countDown();
                releaseReaderA.await();
                return List.of(staleProfile);
            }
            return List.of(freshProfile);
        });

        TasteSpaceCacheService cacheService = new TasteSpaceCacheService(mockRepo);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<TasteSpaceCacheService.TasteSpaceSnapshot> readerA = pool.submit(() -> cacheService.getSnapshot(30));
            readerAEntered.await();
            // Writer B commits while Reader A is suspended mid-query
            cacheService.evictAll();
            releaseReaderA.countDown();
            assertThat(readerA.get().byProductId()).containsKey("stale_p");
            assertThat(cacheService.cachedSnapshots()).as("아무도 찾지 않는 스냅샷은 남기지 않는다").isZero();

            // Reader C must NOT see stale_p; it must load fresh gen=1 snapshot
            var readerC = cacheService.getSnapshot(30);
            assertThat(readerC.byProductId()).containsKey("fresh_p");
            assertThat(readerC.byProductId()).doesNotContainKey("stale_p");
        } finally {
            pool.shutdownNow();
        }
    }
}
