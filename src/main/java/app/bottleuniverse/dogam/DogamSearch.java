package app.bottleuniverse.dogam;

import app.bottleuniverse.catalog.ProductNameSearch;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 도감 목록에서 검색어에 맞는 상품을 한 쪽 읽는 SQL.
 *
 * <p>검색어는 라벨 이름과 지역에는 적은 그대로, 한글·영문 이름({@link ProductNameSearch})에는 단어별로 들어 있으면 된다.
 * 한글 한두 글자는 trigram 인덱스를 쓸 수 없어 따로 찾는다. 앱이 입력 도중에도 검색을 보내므로 이런 요청이 많다.</p>
 */
final class DogamSearch {

    private static final String LABEL_MATCH =
            "p.name ILIKE :pattern ESCAPE '\\' OR p.region ILIKE :pattern ESCAPE '\\'";
    /** 이름 인덱스만으로는 찾지 못하는 상품. V12 {@code ix_products_dogam_iso_hangul_leftovers}의 조건과 글자까지 같아야 한다. */
    private static final String LEFTOVERS = "(p.name ~ '[ㄱ-ㅣ가-힣]' OR p.region ~ '[ㄱ-ㅣ가-힣]'"
            + " OR p.name_search ~ '[\\u1100-\\u11FF]'"
            + " OR (p.name_search IS NOT NULL AND (p.name_ko IS NULL OR p.name_en IS NULL)))";

    private static final Pattern HANGUL = Pattern.compile("[ㄱ-ㅣ가-힣]");
    private static final Pattern ONE_LETTER = Pattern.compile("[가-힣]");
    /** 짝 없는 자모가 든 한두 글자. {@link ProductNameSearch#words}를 거치면 키보드의 ㅁ(U+3141)도 이 범위로 바뀐다. */
    private static final Pattern UNFINISHED = Pattern.compile("(?=.*[\\u1100-\\u11FF]).{1,2}");

    private enum Kind {
        /** 라벨과 이름을 한 번에 찾는다. */
        WORDS,
        /** 말벡. 이름은 자모 인덱스에서 찾는다. */
        TWO_LETTERS,
        /** 모. 걸리는 상품이 많아, 이름순으로 읽다가 한 쪽이 차면 멈춘다. */
        ONE_LETTER,
        /** ㅁ, 모ㅇ. 이름에 짝 없는 자모가 있는 상품은 {@link #LEFTOVERS}에 모두 들어 있다. */
        UNFINISHED
    }

    private final Kind kind;
    private final String nameMatch;

    private DogamSearch(Kind kind, String nameMatch) {
        this.kind = kind;
        this.nameMatch = nameMatch;
    }

    /** @param escapedPattern ILIKE 패턴으로 바꾼 검색어. 검색하지 않으면 {@code null} */
    static DogamSearch of(String escapedPattern, Map<String, Object> params) {
        if (escapedPattern == null) {
            return new DogamSearch(Kind.WORDS, null);
        }
        params.put("pattern", escapedPattern);
        // 이름은 product_name_key()로 다듬어 비교하므로 패턴의 % _ \는 그때 지워진다.
        List<String> words = ProductNameSearch.words(escapedPattern);
        Kind kind = words.size() == 1 && HANGUL.matcher(escapedPattern).find() ? kindOf(words.get(0)) : Kind.WORDS;
        return new DogamSearch(kind, kind == Kind.ONE_LETTER || kind == Kind.UNFINISHED
                ? ProductNameSearch.contains(words.get(0), params)
                : ProductNameSearch.containsEvery(words, params));
    }

    private static Kind kindOf(String word) {
        String letters = ProductNameSearch.letters(word);
        if (ONE_LETTER.matcher(letters).matches()) {
            return Kind.ONE_LETTER;
        }
        if (UNFINISHED.matcher(letters).matches()) {
            return Kind.UNFINISHED;
        }
        return ProductNameSearch.isFoundByJamo(word) ? Kind.TWO_LETTERS : Kind.WORDS;
    }

    /**
     * {@code products}에서 검색어에 맞는 것을 {@code order} 순으로 {@code :limitPlusOne}개 읽는다.
     *
     * @param products {@code WHERE}까지 있는 상품({@code p}) 조회문
     * @param where 덧붙일 조건. {@code " AND ..."} 꼴이거나 비어 있다
     * @param named 이름이 있는 상품이 들어 있는 목록인지. 앱 언어의 이름이 없는 상품만 모은 목록이면 {@code false}
     */
    String page(String products, String where, String order, boolean named) {
        String onePage = " ORDER BY " + order + " LIMIT :limitPlusOne";
        if (nameMatch == null) {
            return products + where + onePage;
        }
        String anyMatch = " AND (" + LABEL_MATCH + " OR " + nameMatch + ")";
        if (kind == Kind.WORDS) {
            return products + anyMatch + where + onePage;
        }
        // 라벨과 이름을 OR로 묶으면 그 나라의 상품을 모두 읽으므로, 이름은 이름 인덱스에서 나머지는 작은 인덱스에서 찾아 합친다.
        boolean byName = kind == Kind.TWO_LETTERS || (kind == Kind.ONE_LETTER && named);
        String found = products + " AND " + (byName ? nameMatch : "false") + where + onePage;
        String leftovers = products + " AND " + LEFTOVERS + (byName ? " AND (" + LABEL_MATCH + ")" : anyMatch) + where;
        return "SELECT * FROM ((" + found + ") UNION (" + leftovers + ")) p" + onePage;
    }
}
