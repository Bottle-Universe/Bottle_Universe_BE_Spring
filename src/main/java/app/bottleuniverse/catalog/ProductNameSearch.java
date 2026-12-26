package app.bottleuniverse.catalog;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.regex.Pattern;

/** 상품의 한글·영문 이름과 다른 표기({@code products.name_search})를 단어별로 찾는 조건. */
public final class ProductNameSearch {

    /** 짝이 되는 글자 없이 남은 자모. {@link #words}를 거치면 키보드의 ㅁ(U+3141)도 이 범위로 바뀐다. */
    private static final Pattern LONE_JAMO = Pattern.compile("[\\u1100-\\u11FF]");

    private ProductNameSearch() {
    }

    /**
     * 검색어를 띄어쓰기로 나눈다. 전각 숫자와 특수한 공백은 먼저 보통 글자로 바꾼다.
     * 문장부호뿐인 조각은 찾을 글자가 없으므로 뺀다.
     */
    public static List<String> words(String typed) {
        return Arrays.stream(Normalizer.normalize(typed, Normalizer.Form.NFKC).split("(?U)\\s+"))
                .filter(word -> word.codePoints().anyMatch(Character::isLetterOrDigit))
                .toList();
    }

    /**
     * 단어가 모두 들어 있는 상품({@code products p})을 고르는 SQL 조건을 만들고, 쓴 값을 {@code params}에 채운다.
     *
     * <p>위스키는 이름이 길어 중간 단어를 빼고 찾는 일이 많다. (예: 맥캘란 더블 캐스크 → 맥캘란 12년 더블 캐스크)</p>
     */
    public static String containsEvery(List<String> words, Map<String, Object> params) {
        return containsEvery(words, params, true);
    }

    /**
     * {@link #containsEvery(List, Map)}과 같은 상품을 고르지만 인덱스는 쓰지 않는다.
     *
     * <p>한 글자(모)는 걸리는 상품이 많아, 인덱스로 모두 모으는 것보다 이름순으로 읽다가 한 쪽이 차면 멈추는 편이 빠르다.</p>
     */
    public static String containsEveryWithoutIndex(List<String> words, Map<String, Object> params) {
        return containsEvery(words, params, false);
    }

    private static String containsEvery(List<String> words, Map<String, Object> params, boolean useIndex) {
        // 자모만 남은 조각(몬테ㅅ)은 글자를 다 치기 전이라 어느 이름에도 없다.
        if (words.isEmpty() || words.stream().anyMatch(word -> LONE_JAMO.matcher(word).find())) {
            return "false";
        }
        StringJoiner condition = new StringJoiner(" AND ", "(", ")");
        for (String word : words) {
            String param = "word" + params.size();
            params.put(param, word);
            // 하위 조회로 감싸야 검색어를 상품마다 다시 다듬지 않고 한 번만 다듬는다.
            String key = "NULLIF(product_name_key(:" + param + "), '')";
            condition.add("strpos(p.name_search, (SELECT " + key + ")) > 0");
            if (useIndex) {
                // ix_products_name_search_jamo_trgm을 쓰는 조건. 자모로 견주면 "바로"가 "바롤로"에도 맞아 위 조건이 함께 있어야 한다.
                condition.add("normalize(p.name_search, NFD) LIKE (SELECT '%' || normalize(" + key + ", NFD) || '%')");
            }
        }
        return condition.toString();
    }

    /** 문장부호를 뺀 글자 수. */
    public static long length(String word) {
        return word.codePoints().filter(Character::isLetterOrDigit).count();
    }
}
