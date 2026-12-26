package app.bottleuniverse.catalog;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.regex.Pattern;

/** 상품의 한글·영문 이름과 다른 표기({@code products.name_search})를 단어별로 찾는 조건. */
public final class ProductNameSearch {

    /** trigram 인덱스는 이보다 짧은 검색어에는 쓸 수 없다. */
    private static final int TRIGRAM = 3;
    private static final Pattern NOT_LETTERS = Pattern.compile("[^\\p{L}\\p{Nd}\\p{M}]");
    private static final Pattern HANGUL_OR_ASCII = Pattern.compile("[가-힣a-zA-Z0-9]+");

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

    /** 문장부호를 뺀 글자. */
    public static String letters(String word) {
        return NOT_LETTERS.matcher(word).replaceAll("");
    }

    /**
     * 짧지만 자모로 풀면 trigram 인덱스를 쓸 수 있는 단어인지. (말벡 → ㅁㅏㄹㅂㅔㄱ)
     *
     * <p>{@code normalize(name_search, NFD)}에서 찾는다. 결합 문자가 붙은 글자는 풀었을 때 순서가 바뀔 수 있어 뺀다.</p>
     */
    public static boolean isFoundByJamo(String word) {
        String letters = letters(word);
        return letters.length() < TRIGRAM
                && HANGUL_OR_ASCII.matcher(letters).matches()
                && Normalizer.normalize(letters, Normalizer.Form.NFD).length() >= TRIGRAM;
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
        boolean usesJamo = words.stream().anyMatch(ProductNameSearch::isFoundByJamo);
        StringJoiner condition = new StringJoiner(" AND ", "(", ")");
        for (String word : new LinkedHashSet<>(words)) {
            if (usesJamo && letters(word).length() < TRIGRAM) {
                condition.add(contains(word, params, isFoundByJamo(word)));
            } else {
                condition.add("p.name_search LIKE (SELECT '%' || " + key(word, params) + " || '%')");
            }
        }
        return condition.toString();
    }

    /** 단어가 들어 있는지 인덱스 없이 견주는 SQL 조건. */
    public static String contains(String word, Map<String, Object> params) {
        return contains(word, params, false);
    }

    private static String contains(String word, Map<String, Object> params, boolean byJamo) {
        String key = key(word, params);
        String exact = "strpos(p.name_search, (SELECT " + key + ")) > 0";
        // ix_products_name_search_jamo_trgm을 쓰는 조건. 자모로만 견주면 "바로"가 "바롤로"에도 맞는다.
        return byJamo
                ? exact + " AND normalize(p.name_search, NFD) LIKE (SELECT '%' || normalize(" + key + ", NFD) || '%')"
                : exact;
    }

    /** 이름과 같은 모양으로 다듬은 검색어. 하위 조회로 감싸야 상품마다 다시 다듬지 않고 한 번만 다듬는다. */
    private static String key(String word, Map<String, Object> params) {
        String param = "word" + params.size();
        params.put(param, word);
        return "NULLIF(product_name_key(:" + param + "), '')";
    }
}
