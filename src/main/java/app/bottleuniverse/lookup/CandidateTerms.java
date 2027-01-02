package app.bottleuniverse.lookup;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 라벨이나 검색어의 단어로 후보 상품을 고르는 조건.
 *
 * <p>드문 단어({@code anyOf})는 하나만 들어 있어도 후보로 읽는다. 흔한 단어({@code inPairs})는 둘 이상 들어 있을 때만 읽는다.
 * 흔한 단어 하나만 겹치는 상품은 수천 개인데, 많이 겹치는 순서로 자르면 대부분 버려진다. 색인에서 미리 빼면 상품을 읽지 않아도 된다.</p>
 */
record CandidateTerms(List<String> anyOf, List<String> inPairs) {

    /** 단어 하나만 겹쳐도 읽는 상품은 이 수를 넘지 않게 한다. 상품에 있는 단어 중 가장 드문 것은 이보다 흔해도 넣는다. */
    static final long MAX_SINGLE_MATCHES = 1000;

    /** @param documentFrequencies 단어가 들어 있는 상품 수. 없는 단어는 0으로 본다 */
    static CandidateTerms of(List<String> terms, Map<String, Long> documentFrequencies) {
        List<String> anyOf = new ArrayList<>();
        List<String> inPairs = new ArrayList<>();
        long matches = 0;
        for (String term : terms.stream()
                .sorted(Comparator.comparing((String term) -> documentFrequencies.getOrDefault(term, 0L))
                        .thenComparing(Comparator.naturalOrder()))
                .toList()) {
            // 잘못 읽은 글자처럼 어느 상품에도 없는 단어는 가장 드문 단어로 치지 않는다.
            boolean isRarest = matches == 0;
            matches += documentFrequencies.getOrDefault(term, 0L);
            (isRarest || matches <= MAX_SINGLE_MATCHES ? anyOf : inPairs).add(term);
        }
        return new CandidateTerms(List.copyOf(anyOf), List.copyOf(inPairs));
    }

    /** {@code to_tsquery}에 넘길 조건. */
    String tsQuery() {
        return Stream.concat(Stream.of(anyOf(anyOf)), atLeastTwoOf(inPairs)).collect(Collectors.joining(" | "));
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
