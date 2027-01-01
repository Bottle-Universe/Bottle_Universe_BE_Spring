package app.bottleuniverse.recommend;

import app.bottleuniverse.flavor.FlavorAxes;
import app.bottleuniverse.review.ReviewRepository;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * {@code Bottle_Universe_BE/bottleuniverse/recommend/engine.py}의 추천 알고리즘을 옮긴 것.
 * 원본과 다른 점은 셋이다. 견준 항목이 적으면 유사도를 낮추고({@link #settle}), 알아보기 쉬운 상품({@code showableBonus})과
 * 같은 종류의 와인({@code wineKindBonus})을 조금 앞에 둔다.
 */
public final class RecommendEngine {

    public static final int REASON_AXES = 3;

    /**
     * 평가가 없어 견주지 못한 항목의 유사도를 이만큼으로 본다. 2027-01-01의 점수로 재면 아무 술이나 견줄 때 0.68~0.70이고,
     * 몇 항목만 보고 가장 비슷하다고 고른 술도 가려 둔 항목에서는 0.71~0.73이었다.
     */
    static final double UNSEEN_SIMILARITY = 0.7;

    private RecommendEngine() {
    }

    public record Settings(
            int minCommonAxes,
            int minUserReviews,
            double minSimilarity,
            double overlapWeight,
            int maxPerBrand,
            double signaturePercentile,
            double signatureMaxGap,
            double crossCategoryRatio,
            double trustBonus,
            double showableBonus,
            double unseenAxes,
            double wineKindBonus,
            int minCategorySamples,
            double reasonMaxGap
    ) {
        public static Settings defaults() {
            return new Settings(3, 3, 0.8, 0.2, 2, 0.9, 0.25, 0.34, 0.05, 0.05, 2.0, 0.03, 30, 0.2);
        }
    }

    public record AxisMatch(
            String axis,
            String label,
            double base,
            double candidate,
            String baseLevel,
            String candidateLevel
    ) {
    }

    public record Recommendation(
            ReviewRepository.FlavorProfile profile,
            double similarity,
            double rankScore,
            int commonAxes,
            boolean trusted,
            boolean crossCategory,
            List<AxisMatch> reasons
    ) {
        public String reasonText() {
            if (reasons == null || reasons.isEmpty()) {
                return "";
            }
            String names = reasons.stream().map(AxisMatch::label).collect(Collectors.joining(", "));
            return names + " 수준이 비슷해요";
        }
    }

    private static final Comparator<Recommendation> SORT_COMPARATOR = Comparator
            .comparingDouble((Recommendation r) -> -r.rankScore())
            .thenComparingLong(r -> -r.profile().userReviewCount())
            .thenComparing(r -> r.profile().productId());

    public static String signatureAxis(Map<String, Double> positions, Settings settings) {
        List<String> usable = positions.keySet().stream()
                .filter(axis -> !FlavorAxes.STRUCTURAL_AXES.contains(axis))
                .toList();
        if (usable.isEmpty()) {
            return null;
        }
        String best = usable.stream()
                .min(Comparator.comparingDouble((String name) -> -positions.get(name))
                        .thenComparing(Comparator.naturalOrder()))
                .orElse(null);
        if (best == null) {
            return null;
        }
        return positions.get(best) >= settings.signaturePercentile() ? best : null;
    }

    public static Recommendation compare(
            ReviewRepository.FlavorProfile base,
            ReviewRepository.FlavorProfile candidate,
            Settings settings,
            TasteSpace space,
            Map<String, Double> basePositions
    ) {
        boolean cross = !candidate.category().equals(base.category());
        Set<String> exclude = cross ? FlavorAxes.STRUCTURAL_AXES : Set.of();

        List<String> common = new ArrayList<>();
        for (String axis : base.averages().keySet()) {
            if (candidate.averages().containsKey(axis) && !exclude.contains(axis)) {
                common.add(axis);
            }
        }
        if (common.size() < settings.minCommonAxes()) {
            return null;
        }

        Map<String, Double> pb = basePositions != null ? basePositions : space.positions(base);
        Map<String, Double> pc = new LinkedHashMap<>();
        for (String axis : common) {
            pc.put(axis, space.percentile(candidate.category(), axis, candidate.averages().get(axis)));
        }

        String signature = signatureAxis(pb, settings);
        if (signature != null) {
            if (!pc.containsKey(signature) || Math.abs(pb.get(signature) - pc.get(signature)) > settings.signatureMaxGap()) {
                return null;
            }
        }

        Map<String, Double> gaps = new LinkedHashMap<>();
        double gapSum = 0.0;
        for (String axis : common) {
            double gap = Math.abs(pb.get(axis) - pc.get(axis));
            gaps.put(axis, gap);
            gapSum += gap;
        }
        double seen = 1.0 - gapSum / common.size();
        if (seen < settings.minSimilarity()) {
            return null;
        }
        double similarity = settle(seen, common.size(), settings);

        double commonWeight = 0.0;
        double totalWeight = 0.0;
        for (Map.Entry<String, Double> entry : pb.entrySet()) {
            String axis = entry.getKey();
            if (!exclude.contains(axis)) {
                double w = 1.0 + entry.getValue();
                totalWeight += w;
                if (pc.containsKey(axis)) {
                    commonWeight += w;
                }
            }
        }
        double overlap = totalWeight > 0.0 ? commonWeight / totalWeight : 0.0;
        double rankScore = rankScore(base, candidate, similarity, overlap, settings);

        List<String> close = common.stream()
                .filter(axis -> gaps.get(axis) <= settings.reasonMaxGap())
                .sorted(Comparator
                        .comparing((String a) -> FlavorAxes.STRUCTURAL_AXES.contains(a))
                        .thenComparingDouble(a -> -pb.get(a))
                        .thenComparingDouble(a -> roundHalfEven(gaps.get(a), 6))
                        .thenComparing(Comparator.naturalOrder()))
                .toList();

        Set<String> closeSet = new HashSet<>(close);
        List<String> rest = common.stream()
                .filter(axis -> !closeSet.contains(axis))
                .sorted(Comparator
                        .comparing((String a) -> FlavorAxes.STRUCTURAL_AXES.contains(a))
                        .thenComparingDouble(a -> roundHalfEven(gaps.get(a), 6))
                        .thenComparing(Comparator.naturalOrder()))
                .toList();

        List<String> ordered = new ArrayList<>(close.size() + rest.size());
        ordered.addAll(close);
        ordered.addAll(rest);

        List<AxisMatch> reasons = new ArrayList<>(Math.min(REASON_AXES, ordered.size()));
        for (int i = 0; i < Math.min(REASON_AXES, ordered.size()); i++) {
            String axis = ordered.get(i);
            reasons.add(new AxisMatch(
                    axis,
                    FlavorAxes.label(axis),
                    roundHalfEven(base.averages().get(axis), 1),
                    roundHalfEven(candidate.averages().get(axis), 1),
                    TasteSpace.level(pb.get(axis)),
                    TasteSpace.level(pc.get(axis))
            ));
        }

        return new Recommendation(candidate, similarity, rankScore, common.size(),
                isTrusted(candidate, settings), cross, reasons);
    }

    private static boolean isTrusted(ReviewRepository.FlavorProfile candidate, Settings settings) {
        return candidate.userReviewCount() >= settings.minUserReviews();
    }

    /**
     * 견준 항목만의 유사도를, 견주지 못한 항목이 {@code unseenAxes}개 더 있는 것처럼 낮춘다.
     * 평가가 적은 술은 몇 항목만 같아도 1.0이 되기 때문이다. 항목이 많을수록 적게 낮아진다.
     */
    private static double settle(double seen, int common, Settings settings) {
        return (common * seen + settings.unseenAxes() * UNSEEN_SIMILARITY) / (common + settings.unseenAxes());
    }

    private static double rankScore(
            ReviewRepository.FlavorProfile base,
            ReviewRepository.FlavorProfile candidate,
            double similarity,
            double overlap,
            Settings settings
    ) {
        double score = similarity * (1.0 - settings.overlapWeight() + settings.overlapWeight() * overlap);
        score *= 1.0 + (isTrusted(candidate, settings) ? settings.trustBonus() : 0.0);
        score *= 1.0 + (candidate.showable() ? settings.showableBonus() : 0.0);
        boolean sameWineKind = base.wineKind() != null && base.wineKind() == candidate.wineKind();
        score *= 1.0 + (sameWineKind ? settings.wineKindBonus() : 0.0);
        return score;
    }

    /**
     * 모든 후보의 순위 점수를 배열로 계산하고, 결과에 담을 후보만 {@link #compare}로 이유까지 만든다.
     * 후보를 거르는 조건과 점수는 {@link #compare}와 같아야 한다({@code RecommendEngineParityTest}가 견준다).
     */
    public static List<Recommendation> recommend(
            ReviewRepository.FlavorProfile base,
            CandidateTable table,
            Settings settings,
            int limit
    ) {
        if (base == null || base.averages().size() < settings.minCommonAxes()) {
            return List.of();
        }
        Map<String, Double> basePositions = table.space().positions(base);
        Ranking ranking = rank(base, basePositions, table, settings);

        int maxCross = Math.max(1, (int) (limit * settings.crossCategoryRatio()));
        List<Recommendation> picked = new ArrayList<>(limit);
        Map<String, Integer> brands = new HashMap<>();
        List<Integer> heldBack = new ArrayList<>(); // 다른 주종의 몫이 차서 미뤄 둔 후보
        int crossTaken = 0;
        while (picked.size() < limit && !ranking.isEmpty()) {
            int i = ranking.poll();
            ReviewRepository.FlavorProfile candidate = table.profile(i);
            boolean cross = !candidate.category().equals(base.category());
            if (cross && crossTaken >= maxCross) {
                heldBack.add(i);
                continue;
            }
            if (takeBrand(candidate, settings.maxPerBrand(), brands)) {
                picked.add(compare(base, candidate, settings, table.space(), basePositions));
                crossTaken += cross ? 1 : 0;
            }
        }
        for (int i : heldBack) {
            if (picked.size() >= limit) {
                break;
            }
            if (takeBrand(table.profile(i), settings.maxPerBrand(), brands)) {
                picked.add(compare(base, table.profile(i), settings, table.space(), basePositions));
            }
        }
        picked.sort(SORT_COMPARATOR);
        return picked;
    }

    private static Ranking rank(
            ReviewRepository.FlavorProfile base,
            Map<String, Double> basePositions,
            CandidateTable table,
            Settings settings
    ) {
        int axes = basePositions.size();
        int[] column = new int[axes];
        double[] position = new double[axes];
        boolean[] structural = new boolean[axes];
        double weightSame = 0.0;
        double weightCross = 0.0;
        String signature = signatureAxis(basePositions, settings);
        int signatureAt = -1;
        int n = 0;
        for (Map.Entry<String, Double> entry : basePositions.entrySet()) {
            column[n] = FlavorAxes.AXES.indexOf(entry.getKey());
            position[n] = entry.getValue();
            structural[n] = FlavorAxes.STRUCTURAL_AXES.contains(entry.getKey());
            weightSame += 1.0 + position[n];
            weightCross += structural[n] ? 0.0 : 1.0 + position[n];
            if (entry.getKey().equals(signature)) {
                signatureAt = n;
            }
            n++;
        }

        Ranking ranking = new Ranking(table);
        for (int i = 0; i < table.size(); i++) {
            ReviewRepository.FlavorProfile candidate = table.profile(i);
            boolean cross = !candidate.category().equals(base.category());
            int common = 0;
            double gapSum = 0.0;
            double commonWeight = 0.0;
            for (int k = 0; k < axes; k++) {
                if (cross && structural[k]) {
                    continue;
                }
                double other = table.position(i, column[k]);
                if (other != other) { // NaN: 후보에 평가가 없는 항목
                    continue;
                }
                common++;
                gapSum += Math.abs(position[k] - other);
                commonWeight += 1.0 + position[k];
            }
            if (common < settings.minCommonAxes()) {
                continue;
            }
            if (signatureAt >= 0) {
                double other = table.position(i, column[signatureAt]);
                if (other != other || Math.abs(position[signatureAt] - other) > settings.signatureMaxGap()) {
                    continue;
                }
            }
            double seen = 1.0 - gapSum / common;
            if (seen < settings.minSimilarity() || candidate.productId().equals(base.productId())) {
                continue;
            }
            double totalWeight = cross ? weightCross : weightSame;
            double overlap = totalWeight > 0.0 ? commonWeight / totalWeight : 0.0;
            ranking.add(i, rankScore(base, candidate, settle(seen, common, settings), overlap, settings));
        }
        ranking.heapify();
        return ranking;
    }

    /** 순위가 높은 후보부터 하나씩 꺼내는 힙. 앞의 몇 개만 필요해 전체를 정렬하지 않는다. */
    private static final class Ranking {
        private final CandidateTable table;
        private int[] index = new int[1024];
        private double[] score = new double[1024];
        private int size;

        Ranking(CandidateTable table) {
            this.table = table;
        }

        boolean isEmpty() {
            return size == 0;
        }

        void add(int i, double rankScore) {
            if (size == index.length) {
                index = Arrays.copyOf(index, size * 2);
                score = Arrays.copyOf(score, size * 2);
            }
            index[size] = i;
            score[size++] = rankScore;
        }

        void heapify() {
            for (int i = size / 2 - 1; i >= 0; i--) {
                down(i);
            }
        }

        int poll() {
            int top = index[0];
            size--;
            index[0] = index[size];
            score[0] = score[size];
            down(0);
            return top;
        }

        private void down(int at) {
            while (true) {
                int child = 2 * at + 1;
                if (child >= size) {
                    return;
                }
                if (child + 1 < size && before(child + 1, child)) {
                    child++;
                }
                if (!before(child, at)) {
                    return;
                }
                int i = index[at];
                index[at] = index[child];
                index[child] = i;
                double s = score[at];
                score[at] = score[child];
                score[child] = s;
                at = child;
            }
        }

        /** {@link #SORT_COMPARATOR}와 같은 순서: 점수, 리뷰 수, 상품 ID. */
        private boolean before(int a, int b) {
            if (score[a] != score[b]) {
                return score[a] > score[b];
            }
            ReviewRepository.FlavorProfile x = table.profile(index[a]);
            ReviewRepository.FlavorProfile y = table.profile(index[b]);
            if (x.userReviewCount() != y.userReviewCount()) {
                return x.userReviewCount() > y.userReviewCount();
            }
            return x.productId().compareTo(y.productId()) < 0;
        }
    }

    private static boolean takeBrand(ReviewRepository.FlavorProfile candidate, int maxPerBrand, Map<String, Integer> brands) {
        String brand = candidate.brand().strip().toLowerCase(Locale.ROOT);
        if (!brand.isEmpty() && brands.getOrDefault(brand, 0) >= maxPerBrand) {
            return false;
        }
        brands.merge(brand, 1, Integer::sum);
        return true;
    }

    /**
     * Python {@code round(float, ndigits)}와 동일한 정확 2진 부동소수점 ties-to-even 반올림.
     * ({@code BigDecimal.valueOf(double)}은 10진 문자열 축약을 거쳐 0.35/2.675에서 차이가 난다.)
     */
    public static double roundHalfEven(double value, int scale) {
        return new BigDecimal(value).setScale(scale, RoundingMode.HALF_EVEN).doubleValue();
    }
}
