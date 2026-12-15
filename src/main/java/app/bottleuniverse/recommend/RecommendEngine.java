package app.bottleuniverse.recommend;

import app.bottleuniverse.flavor.FlavorAxes;
import app.bottleuniverse.review.ReviewRepository;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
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
 * {@code Bottle_Universe_BE/bottleuniverse/recommend/engine.py}의 순수 추천 알고리즘 1:1 이식.
 */
public final class RecommendEngine {

    public static final int REASON_AXES = 3;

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
            int minCategorySamples,
            double reasonMaxGap
    ) {
        public static Settings defaults() {
            return new Settings(3, 3, 0.8, 0.2, 2, 0.9, 0.25, 0.34, 0.05, 30, 0.2);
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
        double similarity = 1.0 - gapSum / common.size();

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
        boolean trusted = candidate.userReviewCount() >= settings.minUserReviews();
        double rankScore = similarity * (1.0 - settings.overlapWeight() + settings.overlapWeight() * overlap);
        rankScore *= 1.0 + (trusted ? settings.trustBonus() : 0.0);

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

        return new Recommendation(candidate, similarity, rankScore, common.size(), trusted, cross, reasons);
    }

    public static List<Recommendation> recommend(
            ReviewRepository.FlavorProfile base,
            List<ReviewRepository.FlavorProfile> candidates,
            Settings settings,
            int limit,
            TasteSpace space
    ) {
        if (base == null || base.averages().size() < settings.minCommonAxes()) {
            return List.of();
        }
        TasteSpace effectiveSpace = space != null ? space : new TasteSpace(candidates, settings.minCategorySamples());
        Map<String, Double> basePositions = effectiveSpace.positions(base);

        List<Recommendation> scored = new ArrayList<>();
        for (ReviewRepository.FlavorProfile candidate : candidates) {
            if (candidate.productId().equals(base.productId())) {
                continue;
            }
            Recommendation rec = compare(base, candidate, settings, effectiveSpace, basePositions);
            if (rec != null && rec.similarity() >= settings.minSimilarity()) {
                scored.add(rec);
            }
        }
        scored.sort(SORT_COMPARATOR);

        int maxCross = Math.max(1, (int) (limit * settings.crossCategoryRatio()));
        List<Recommendation> picked = new ArrayList<>(limit);
        Set<String> pickedIds = new HashSet<>();
        Map<String, Integer> brands = new HashMap<>();

        int crossTaken = 0;
        for (Recommendation rec : scored) {
            if (picked.size() >= limit) {
                break;
            }
            if (rec.crossCategory() && crossTaken >= maxCross) {
                continue;
            }
            if (tryTake(rec, settings.maxPerBrand(), brands, picked, pickedIds) && rec.crossCategory()) {
                crossTaken++;
            }
        }
        for (Recommendation rec : scored) {
            if (picked.size() >= limit) {
                break;
            }
            if (rec.crossCategory() && !pickedIds.contains(rec.profile().productId())) {
                tryTake(rec, settings.maxPerBrand(), brands, picked, pickedIds);
            }
        }
        picked.sort(SORT_COMPARATOR);
        return picked;
    }

    private static boolean tryTake(
            Recommendation rec,
            int maxPerBrand,
            Map<String, Integer> brands,
            List<Recommendation> picked,
            Set<String> pickedIds
    ) {
        String brand = rec.profile().brand().strip().toLowerCase(Locale.ROOT);
        if (!brand.isEmpty() && brands.getOrDefault(brand, 0) >= maxPerBrand) {
            return false;
        }
        brands.merge(brand, 1, Integer::sum);
        picked.add(rec);
        pickedIds.add(rec.profile().productId());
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
