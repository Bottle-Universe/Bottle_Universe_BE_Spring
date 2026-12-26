package app.bottleuniverse.dogam;

import app.bottleuniverse.catalog.ProductNameSearch;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 도감 목록에서 검색어에 맞는 상품을 한 쪽 읽는 SQL.
 *
 * <p>검색어는 라벨 이름과 지역에는 적은 그대로, 한글·영문 이름({@link ProductNameSearch})에는 단어별로 들어 있으면 된다.</p>
 */
final class DogamSearch {

    private static final Pattern HANGUL = Pattern.compile("[ㄱ-ㅣ가-힣]");

    /** V12 {@code ix_products_dogam_iso_hangul_label}의 조건. 글자까지 같아야 인덱스를 쓴다. */
    private static final String HANGUL_LABEL = "(p.name ~ '[ㄱ-ㅣ가-힣]' OR p.region ~ '[ㄱ-ㅣ가-힣]')";
    private static final String LABEL_MATCH =
            "(p.name ILIKE :pattern ESCAPE '\\' OR p.region ILIKE :pattern ESCAPE '\\')";

    private final String nameMatch;
    /** 한글 한두 글자(모, 말벡)로 찾는지. 라벨 이름과 지역의 trigram 인덱스는 세 글자부터 쓸 수 있다. */
    private final boolean shortHangul;
    private final boolean oneLetter;

    private DogamSearch(String nameMatch, boolean shortHangul, boolean oneLetter) {
        this.nameMatch = nameMatch;
        this.shortHangul = shortHangul;
        this.oneLetter = oneLetter;
    }

    /** @param escapedPattern ILIKE 패턴으로 바꾼 검색어. 검색하지 않으면 {@code null} */
    static DogamSearch of(String escapedPattern, Map<String, Object> params) {
        if (escapedPattern == null) {
            return new DogamSearch(null, false, false);
        }
        params.put("pattern", escapedPattern);
        // 이름은 product_name_key()로 다듬어 비교하므로 패턴의 % _ \는 그때 지워진다.
        List<String> words = ProductNameSearch.words(escapedPattern);
        long length = words.size() == 1 ? ProductNameSearch.length(words.get(0)) : Long.MAX_VALUE;
        boolean shortHangul = length <= 2 && HANGUL.matcher(escapedPattern).find();
        boolean oneLetter = shortHangul && length == 1;
        return new DogamSearch(
                oneLetter
                        ? ProductNameSearch.containsEveryWithoutIndex(words, params)
                        : ProductNameSearch.containsEvery(words, params),
                shortHangul, oneLetter);
    }

    /**
     * {@code products}에서 검색어에 맞는 것을 {@code order} 순으로 {@code :limitPlusOne}개 읽는다.
     *
     * @param products {@code WHERE}까지 있는 상품({@code p}) 조회문
     * @param where 덧붙일 조건. {@code " AND ..."} 꼴이거나 비어 있다
     * @param hasNames 이름을 붙인 상품이 들어 있는 조회인지
     */
    String page(String products, String where, String order, boolean hasNames) {
        String onePage = " ORDER BY " + order + " LIMIT :limitPlusOne";
        if (nameMatch == null) {
            return products + where + onePage;
        }
        if (!shortHangul) {
            return products + " AND (" + LABEL_MATCH + " OR " + nameMatch + ")" + where + onePage;
        }
        // 이름과 라벨을 OR로 묶으면 한쪽만 인덱스를 못 써도 그 나라의 상품을 모두 읽으므로 따로 찾아 합친다.
        // 이름이 없는 상품을 한 글자로 찾을 때는 이름을 보지 않는다. 걸리는 것이 없는데 확인하느라 모두 읽게 된다.
        // (다른 언어의 이름만 있는 상품은 두 글자부터 나온다)
        String byName = products + " AND " + (oneLetter && !hasNames ? "false" : nameMatch) + where + onePage;
        // 한글 검색어는 라벨에 한글이 있는 상품에만 맞는다.
        String byLabel = products + " AND " + HANGUL_LABEL + " AND " + LABEL_MATCH + where;
        return "SELECT * FROM ((" + byName + ") UNION (" + byLabel + ")) p" + onePage;
    }
}
