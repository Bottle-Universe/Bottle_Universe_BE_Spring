package app.bottleuniverse.recommend;

import app.bottleuniverse.flavor.FlavorAxes;
import app.bottleuniverse.review.ReviewRepository;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 주종·항목별 점수 분포를 중앙 순위 백분위(0~1)로 변환하는 엔진.
 * {@code Bottle_Universe_BE/bottleuniverse/recommend/engine.py}의 {@code TasteSpace}와 100% 동일하다.
 */
public final class TasteSpace {

    private record CategoryAxisKey(String category, String axis) {
    }

    private final Map<CategoryAxisKey, double[]> sortedValues;
    private final int minSamples;

    public TasteSpace(Iterable<ReviewRepository.FlavorProfile> profiles, int minSamples) {
        this.minSamples = minSamples;
        Map<CategoryAxisKey, List<Double>> grouped = new HashMap<>();
        for (ReviewRepository.FlavorProfile profile : profiles) {
            for (Map.Entry<String, Double> entry : profile.averages().entrySet()) {
                grouped.computeIfAbsent(new CategoryAxisKey(profile.category(), entry.getKey()), k -> new ArrayList<>())
                        .add(entry.getValue());
            }
        }
        Map<CategoryAxisKey, double[]> sorted = new HashMap<>(grouped.size() * 2);
        for (Map.Entry<CategoryAxisKey, List<Double>> entry : grouped.entrySet()) {
            List<Double> list = entry.getValue();
            Collections.sort(list);
            double[] arr = new double[list.size()];
            for (int i = 0; i < list.size(); i++) {
                arr[i] = list.get(i);
            }
            sorted.put(entry.getKey(), arr);
        }
        this.sortedValues = sorted;
    }

    public double percentile(String category, String axis, double value) {
        double[] ordered = sortedValues.get(new CategoryAxisKey(category, axis));
        if (ordered == null || ordered.length < minSamples) {
            return value / FlavorAxes.SCORE_MAX;
        }
        int below = bisectLeft(ordered, value);
        int equal = bisectRight(ordered, value) - below;
        return (below + equal / 2.0) / ordered.length;
    }

    public Map<String, Double> positions(ReviewRepository.FlavorProfile profile) {
        Map<String, Double> result = new LinkedHashMap<>();
        for (Map.Entry<String, Double> entry : profile.averages().entrySet()) {
            result.put(entry.getKey(), percentile(profile.category(), entry.getKey(), entry.getValue()));
        }
        return result;
    }

    public static String level(double position) {
        if (position >= 2.0 / 3.0) {
            return "높음";
        }
        if (position < 1.0 / 3.0) {
            return "낮음";
        }
        return "보통";
    }

    static int bisectLeft(double[] arr, double target) {
        int lo = 0;
        int hi = arr.length;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (arr[mid] < target) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo;
    }

    static int bisectRight(double[] arr, double target) {
        int lo = 0;
        int hi = arr.length;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (arr[mid] <= target) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo;
    }
}
