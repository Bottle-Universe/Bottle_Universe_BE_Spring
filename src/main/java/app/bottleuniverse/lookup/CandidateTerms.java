package app.bottleuniverse.lookup;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 라벨이나 검색어의 단어로 후보 상품을 고르는 조건.
 *
 * <p>드문 단어({@code anyOf})는 하나만 들어 있어도 후보로 읽는다. 흔한 단어({@code inPairs})는 둘 이상 들어 있을 때만 읽는다.
 * 흔한 단어 하나만 겹치는 상품은 수천 개인데, 많이 겹치는 순서로 자르면 대부분 버려진다. 색인에서 미리 빼면 상품을 읽지 않아도 된다.</p>
 */
record CandidateTerms(List<String> anyOf, List<String> inPairs) {

    /** 단어 하나만 겹쳐도 읽는 상품은 모두 합쳐 이 수를 넘지 않게 한다. */
    static final long MAX_SINGLE_MATCHES = 1000;
    /** 긴 한글 검색어의 한글 단어와 숫자는 이 수를 넘지 않게 한다. */
    static final long MAX_SINGLE_MATCHES_IN_HANGUL = 100;
    /** 한글 검색어는 단어가 이보다 많으면 길다고 본다. */
    static final int SHORT_QUERY_WORDS = 2;

    private static final Pattern NUMBER = Pattern.compile("[0-9]+");
    private static final Pattern HANGUL = Pattern.compile("[가-힣]");

    /**
     * {@link LookupMatcher#DEFAULT_MAX_DF}보다 흔한 단어는 뺀다.
     *
     * <p>한글 이름은 상품의 단어에 거의 없고 이름 검색이 따로 찾는다. 그래서 긴 한글 이름에서 상품에 있는 단어는
     * 리슬링, 셰리, 캐스크처럼 종류를 가리키는 말이나 연도뿐일 때가 많고, 그것만 같은 상품은 찾는 상품이 아니다.
     * 영어로 바꾼 단어에는 상표(발베니 → balvenie)도 있으므로 드물면 혼자 찾게 둔다.</p>
     *
     * @param documentFrequencies 단어가 들어 있는 상품 수. 없는 단어는 0으로 본다
     */
    static CandidateTerms of(List<String> terms, Map<String, Long> documentFrequencies) {
        List<String> rarestFirst = terms.stream()
                .filter(term -> documentFrequencies.getOrDefault(term, 0L) <= LookupMatcher.DEFAULT_MAX_DF)
                .sorted(Comparator.comparing((String term) -> documentFrequencies.getOrDefault(term, 0L))
                        .thenComparing(Comparator.naturalOrder()))
                .toList();
        boolean isHangul = terms.stream().anyMatch(CandidateTerms::hasHangul);
        boolean isLongHangul = isHangul && terms.size() > SHORT_QUERY_WORDS;
        boolean onlyNumbers = !isHangul && rarestFirst.stream().allMatch(CandidateTerms::isNumber);
        List<String> anyOf = new ArrayList<>();
        List<String> inPairs = new ArrayList<>();
        long matches = 0;
        for (String term : rarestFirst) {
            long products = documentFrequencies.getOrDefault(term, 0L);
            long limit = isLongHangul && (hasHangul(term) || isNumber(term))
                    ? MAX_SINGLE_MATCHES_IN_HANGUL
                    : MAX_SINGLE_MATCHES;
            // 상품에 있는 단어 중 가장 드문 것은 흔해도 혼자 찾는다. 숫자는 숫자만 적었을 때만 그렇다.
            boolean isOnlyClue = matches == 0 && !isLongHangul && (onlyNumbers || !isNumber(term));
            if (matches + products <= limit || isOnlyClue) {
                anyOf.add(term);
                matches += products;
            } else {
                inPairs.add(term);
            }
        }
        return new CandidateTerms(List.copyOf(anyOf), List.copyOf(inPairs));
    }

    private static boolean hasHangul(String term) {
        return HANGUL.matcher(term).find();
    }

    private static boolean isNumber(String term) {
        return NUMBER.matcher(term).matches();
    }

    /** 찾을 만한 단어가 없는지. 흔한 단어 하나만 남은 것도 그렇다. */
    boolean isEmpty() {
        return anyOf.isEmpty() && inPairs.size() < 2;
    }

    /** 후보와 몇 개 겹치는지 셀 단어. */
    List<String> all() {
        return Stream.concat(anyOf.stream(), inPairs.stream()).toList();
    }

    /** {@code to_tsquery}에 넘길 조건. {@link #isEmpty()}이면 만들 수 없다. */
    String tsQuery() {
        return Stream.concat(anyOf.isEmpty() ? Stream.empty() : Stream.of(anyOf(anyOf)), atLeastTwoOf(inPairs))
                .collect(Collectors.joining(" | "));
    }

    /**
     * 둘 이상 들어 있는 조건. 반으로 나누어 양쪽에 하나씩 있거나, 한쪽에 둘이 있는 것으로 적는다.
     * 모든 짝을 적으면 단어가 수백 개일 때 조건이 너무 길어 조회가 실패한다.
     */
    private static Stream<String> atLeastTwoOf(List<String> terms) {
        if (terms.size() < 2) {
            return Stream.empty();
        }
        List<String> left = terms.subList(0, terms.size() / 2);
        List<String> right = terms.subList(terms.size() / 2, terms.size());
        return Stream.concat(
                Stream.of("(" + anyOf(left) + ") & (" + anyOf(right) + ")"),
                Stream.concat(atLeastTwoOf(left), atLeastTwoOf(right)));
    }

    private static String anyOf(List<String> terms) {
        return terms.stream().map(CandidateTerms::quote).collect(Collectors.joining(" | "));
    }

    private static String quote(String term) {
        return "'" + term.replace("'", "''") + "'";
    }
}
