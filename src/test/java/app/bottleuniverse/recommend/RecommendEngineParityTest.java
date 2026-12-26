package app.bottleuniverse.recommend;

import app.bottleuniverse.review.ReviewRepository;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
        return new ReviewRepository.FlavorProfile(id, id, null, null, brand, category, null, averages, Map.of(), userReviews, 0);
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
        var recs = RecommendEngine.recommend(base, all, settings, 10, null);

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
        var recs = RecommendEngine.recommend(base, all, settings, 5, null);

        assertThat(recs).extracting(r -> r.profile().productId())
                .containsExactlyInAnyOrder("sb1", "sb2", "wine1");
        var wineRec = recs.stream().filter(r -> r.profile().productId().equals("wine1")).findFirst().orElseThrow();
        assertThat(wineRec.crossCategory()).isTrue();
        assertThat(wineRec.similarity()).isCloseTo(1.0, within(1e-9));
        assertThat(wineRec.commonAxes()).isEqualTo(3);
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

            // Reader C must NOT see stale_p; it must load fresh gen=1 snapshot
            var readerC = cacheService.getSnapshot(30);
            assertThat(readerC.byProductId()).containsKey("fresh_p");
            assertThat(readerC.byProductId()).doesNotContainKey("stale_p");
        } finally {
            pool.shutdownNow();
        }
    }
}
