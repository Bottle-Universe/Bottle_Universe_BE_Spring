package app.bottleuniverse.flavor;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 15개 향미 축의 단일 진실 공급원 (Bottle_Universe_BE/bottleuniverse/flavor/axes.py 1:1 이식).
 * 열 순서는 임베딩/응답 순서와 동일하므로 절대 변경하지 않는다.
 */
public final class FlavorAxes {

    public static final int SCORE_MIN = 0;
    public static final int SCORE_MAX = 10;

    public static final List<String> AXES = List.of(
            "sweet", "acidity", "umami", "tannin", "body",
            "carbonation", "alcohol", "finish", "fruity", "floral_herbal",
            "nutty_roasted", "oak_vanilla", "spicy", "yeast_earthy", "peat_smoky"
    );

    public static final Set<String> AXIS_SET = Set.copyOf(AXES);

    /** 주종이 다를 때 제외하는 주종 구조 축 */
    public static final Set<String> STRUCTURAL_AXES = Set.of("tannin", "carbonation", "alcohol");

    public static final Map<String, String> LABELS;
    private static final Map<String, Map<String, Integer>> BASELINES;
    private static final Map<String, String> CATEGORY_ALIASES;

    static {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("sweet", "단맛");
        labels.put("acidity", "산미");
        labels.put("umami", "감칠맛");
        labels.put("tannin", "탄닌");
        labels.put("body", "바디");
        labels.put("carbonation", "탄산");
        labels.put("alcohol", "알코올 감");
        labels.put("finish", "피니시(여운)");
        labels.put("fruity", "과일향");
        labels.put("floral_herbal", "꽃·허브향");
        labels.put("nutty_roasted", "견과·로스팅");
        labels.put("oak_vanilla", "오크·바닐라");
        labels.put("spicy", "스파이시");
        labels.put("yeast_earthy", "효모·흙내음");
        labels.put("peat_smoky", "피트·스모키");
        LABELS = Collections.unmodifiableMap(labels);

        BASELINES = Map.of(
                "whisky", mapOf(3, 1, 1, 1, 6, 0, 7, 7, 4, 2, 4, 6, 4, 1, 2),
                "wine", mapOf(3, 6, 2, 5, 5, 0, 3, 5, 6, 4, 1, 3, 2, 2, 0),
                "beer", mapOf(3, 2, 2, 1, 4, 7, 2, 4, 3, 3, 3, 1, 2, 5, 0),
                "sake", mapOf(4, 3, 5, 0, 4, 1, 3, 4, 5, 4, 1, 1, 1, 4, 0)
        );

        CATEGORY_ALIASES = Map.ofEntries(
                Map.entry("위스키", "whisky"), Map.entry("증류주", "whisky"),
                Map.entry("whisky", "whisky"), Map.entry("whiskey", "whisky"),
                Map.entry("와인", "wine"), Map.entry("wine", "wine"),
                Map.entry("맥주", "beer"), Map.entry("beer", "beer"),
                Map.entry("사케", "sake"), Map.entry("sake", "sake"), Map.entry("청주", "sake")
        );
    }

    private FlavorAxes() {
    }

    private static Map<String, Integer> mapOf(int... vals) {
        Map<String, Integer> map = new LinkedHashMap<>();
        for (int i = 0; i < AXES.size(); i++) {
            map.put(AXES.get(i), vals[i]);
        }
        return Collections.unmodifiableMap(map);
    }

    public static String label(String axis) {
        return LABELS.getOrDefault(axis, axis);
    }

    public static String canonCategory(String category) {
        if (category == null || category.isBlank()) {
            return null;
        }
        String trimmed = category.strip();
        String lower = CATEGORY_ALIASES.get(trimmed.toLowerCase(Locale.ROOT));
        return lower != null ? lower : CATEGORY_ALIASES.get(trimmed);
    }

    public static Map<String, Integer> baselineFor(String category) {
        String key = canonCategory(category);
        if (key != null && BASELINES.containsKey(key)) {
            return new LinkedHashMap<>(BASELINES.get(key));
        }
        Map<String, Integer> neutral = new LinkedHashMap<>();
        for (String axis : AXES) {
            int sum = 0;
            for (Map<String, Integer> profile : BASELINES.values()) {
                sum += profile.get(axis);
            }
            neutral.put(axis, (int) Math.round((double) sum / BASELINES.size()));
        }
        return neutral;
    }

    public static Map<String, Integer> emptyScores() {
        Map<String, Integer> map = new LinkedHashMap<>();
        for (String axis : AXES) {
            map.put(axis, null);
        }
        return map;
    }
}
