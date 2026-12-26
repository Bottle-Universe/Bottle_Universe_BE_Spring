package app.bottleuniverse.catalog;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;

/** 상품의 한글·영문 이름과 다른 표기({@code products.name_search})를 단어별로 찾는 조건. */
public final class ProductNameSearch {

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
        if (words.isEmpty()) {
            return "false";
        }
        StringJoiner condition = new StringJoiner(" AND ", "(", ")");
        for (String word : words) {
            String param = "word" + params.size();
            params.put(param, word);
            // 하위 조회로 감싸야 검색어를 상품마다 다시 다듬지 않고 한 번만 다듬는다.
            condition.add("p.name_search LIKE (SELECT '%' || NULLIF(product_name_key(:" + param + "), '') || '%')");
        }
        return condition.toString();
    }
}
