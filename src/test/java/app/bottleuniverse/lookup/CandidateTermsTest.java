package app.bottleuniverse.lookup;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

class CandidateTermsTest {

    @Test
    void rareWordsMatchAloneAndCommonWordsOnlyTogether() {
        CandidateTerms terms = CandidateTerms.of(
                List.of("pale", "cascade", "hills", "augusta"),
                Map.of("pale", 6370L, "cascade", 700L, "hills", 2336L, "augusta", 26L));

        assertThat(terms.anyOf()).containsExactly("augusta", "cascade");
        assertThat(terms.inPairs()).containsExactly("hills", "pale");
        assertThat(terms.tsQuery()).isEqualTo("'augusta' | 'cascade' | ('hills') & ('pale')");
    }

    @Test
    void everyPairOfCommonWordsIsAsked() {
        CandidateTerms terms = CandidateTerms.of(
                List.of("a", "b", "c", "d"), Map.of("a", 2000L, "b", 3000L, "c", 4000L, "d", 5000L));

        assertThat(terms.tsQuery()).isEqualTo("'a' | ('b') & ('c' | 'd') | ('c') & ('d')");
    }

    @Test
    void theRarestWordAlwaysMatchesAlone() {
        CandidateTerms terms = CandidateTerms.of(List.of("special"), Map.of("special", 7999L));

        assertThat(terms.anyOf()).containsExactly("special");
        assertThat(terms.tsQuery()).isEqualTo("'special'");
    }

    @Test
    void wordsInNoProductDoNotReplaceTheRarestWord() {
        CandidateTerms terms = CandidateTerms.of(
                List.of("zzz", "qqq", "special", "pale"), Map.of("special", 1933L, "pale", 6370L));

        assertThat(terms.anyOf()).containsExactly("qqq", "zzz", "special");
        assertThat(terms.inPairs()).containsExactly("pale");
    }

    @Test
    void manyCommonWordsKeepTheConditionShort() {
        List<String> words = IntStream.range(0, 1000).mapToObj(n -> "w" + n).toList();
        String query = CandidateTerms.of(words, words.stream().collect(Collectors.toMap(word -> word, word -> 5000L)))
                .tsQuery();

        assertThat(query.length()).isLessThan(200_000);
    }

    @Test
    void singleMatchesStayWithinTheLimitInTotal() {
        long half = CandidateTerms.MAX_SINGLE_MATCHES / 2;

        assertThat(CandidateTerms.of(List.of("x", "y", "z"), Map.of("x", half, "y", half, "z", half)).anyOf())
                .containsExactly("x", "y");
    }

    @Test
    void unknownWordsAndQuotesAreSafe() {
        CandidateTerms terms = CandidateTerms.of(List.of("o'hara", "없는말"), Map.of());

        assertThat(terms.inPairs()).isEmpty();
        assertThat(terms.tsQuery()).isEqualTo("'o''hara' | '없는말'");
    }
}
