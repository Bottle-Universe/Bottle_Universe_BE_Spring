package app.bottleuniverse.flavor;

import app.bottleuniverse.recommend.RecommendEngine;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Python AI 서비스가 꺼져 있거나 Circuit Open 상태일 때 사용하는 결정적 로컬 폴백 벡터라이저.
 * 언급된 키워드가 있는 축만 점수를 채우고 미언급 축은 null을 유지한다.
 */
@Component
public class StubFlavorVectorizer {

    private static final Map<String, List<String>> KEYWORDS = Map.ofEntries(
            Map.entry("sweet", List.of("달콤", "단맛", "꿀", "바닐라", "카라멜", "sweet", "honey", "caramel")),
            Map.entry("acidity", List.of("산미", "새콤", "상큼", "레몬", "시트러스", "acidity", "citrus", "tart")),
            Map.entry("umami", List.of("감칠맛", "구수", "쌀", "umami", "savory")),
            Map.entry("tannin", List.of("탄닌", "떫", "건조", "tannin", "astringent")),
            Map.entry("body", List.of("바디", "묵직", "진한", "풀바디", "heavy", "rich", "full-bodied")),
            Map.entry("carbonation", List.of("탄산", "기포", "청량", "스파클링", "fizzy", "carbonation", "crisp")),
            Map.entry("alcohol", List.of("알코올", "도수", "화끈", "부즈", "alcohol", "boozy", "warmth")),
            Map.entry("finish", List.of("피니시", "여운", "긴", "finish", "lingering")),
            Map.entry("fruity", List.of("과일", "사과", "배", "체리", "베리", "복숭아", "fruity", "berry", "apple")),
            Map.entry("floral_herbal", List.of("꽃", "허브", "민트", "플로럴", "floral", "herbal", "mint")),
            Map.entry("nutty_roasted", List.of("견과", "아몬드", "커피", "초콜릿", "로스팅", "nutty", "coffee", "chocolate")),
            Map.entry("oak_vanilla", List.of("오크", "바닐라", "셰리", "우디", "oak", "vanilla", "sherry", "woody")),
            Map.entry("spicy", List.of("스파이시", "후추", "시나몬", "향신료", "spicy", "pepper", "cinnamon")),
            Map.entry("yeast_earthy", List.of("효모", "흙", "이스트", "빵", "버섯", "yeast", "earthy", "bready")),
            Map.entry("peat_smoky", List.of("피트", "스모키", "훈연", "장작", "요오드", "peat", "smoky", "smoke"))
    );

    public Map<String, Object> vectorizePublic(String text, String category) {
        String lower = text == null ? "" : text.toLowerCase(Locale.ROOT);
        Map<String, Integer> scores = new LinkedHashMap<>();
        List<String> known = new ArrayList<>();

        for (String axis : FlavorAxes.AXES) {
            List<String> kws = KEYWORDS.getOrDefault(axis, List.of());
            int hits = 0;
            for (String kw : kws) {
                if (lower.contains(kw)) {
                    hits++;
                }
            }
            if (hits > 0) {
                int score = Math.min(FlavorAxes.SCORE_MAX, 5 + hits * 2);
                scores.put(axis, score);
                known.add(axis);
            } else {
                scores.put(axis, null);
            }
        }

        double coverage = (double) known.size() / FlavorAxes.AXES.size();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scores", scores);
        out.put("labels", FlavorAxes.LABELS);
        out.put("known", known);
        out.put("coverage", RecommendEngine.roundHalfEven(coverage, 3));
        out.put("category", FlavorAxes.canonCategory(category));
        out.put("source", "stub");
        return out;
    }
}
