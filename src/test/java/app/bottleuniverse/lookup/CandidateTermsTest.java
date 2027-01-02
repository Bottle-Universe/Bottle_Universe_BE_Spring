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
    void theRarestWordMatchesAlone() {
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
    void commonKoreanWordMatchesAloneOnlyInShortQueries() {
        Map<String, Long> frequencies = Map.of("리슬링", 5000L, "드라이", 6000L);

        assertThat(CandidateTerms.of(List.of("리슬링"), frequencies).tsQuery()).isEqualTo("'리슬링'");
        assertThat(CandidateTerms.of(List.of("리슬링", "드라이"), frequencies).anyOf()).containsExactly("리슬링");
        assertThat(CandidateTerms.of(List.of("트림바크", "퀴베", "리슬링"), frequencies).tsQuery())
                .isEqualTo("'퀴베' | '트림바크'");
        assertThat(CandidateTerms.of(List.of("트림바크", "리슬링", "드라이"), frequencies).tsQuery())
                .isEqualTo("'트림바크' | ('리슬링') & ('드라이')");
    }

    @Test
    void wordsTooCommonToUseStillCountAsTyped() {
        Map<String, Long> frequencies = Map.of("소비뇽", 30000L, "카베르네", 20000L, "블랑", 5000L);

        assertThat(CandidateTerms.of(List.of("아미스필드", "소비뇽", "블랑"), frequencies).tsQuery())
                .isEqualTo("'아미스필드'");
        assertThat(CandidateTerms.of(List.of("카베르네", "소비뇽", "블랑"), frequencies).isEmpty()).isTrue();
        assertThat(CandidateTerms.of(List.of("소비뇽"), frequencies).isEmpty()).isTrue();
    }

    @Test
    void longKoreanNameIsFoundByTranslatedBrandButNotByKind() {
        Map<String, Long> frequencies = Map.of("balvenie", 300L, "sherry", 6000L, "캐스크", 400L, "21", 300L, "툰", 50L);

        assertThat(CandidateTerms.of(List.of("balvenie", "21", "캐스크", "툰"), frequencies).anyOf())
                .containsExactly("툰", "balvenie");
        assertThat(CandidateTerms.of(List.of("레칙", "sherry", "피니시"), frequencies).tsQuery())
                .isEqualTo("'레칙' | '피니시'");
    }

    @Test
    void conditionIsValidWithoutAnyWordMatchingAlone() {
        CandidateTerms terms = CandidateTerms.of(
                List.of("리슬링", "드라이", "2016"), Map.of("리슬링", 5000L, "드라이", 6000L, "2016", 7000L));

        assertThat(terms.anyOf()).isEmpty();
        assertThat(terms.tsQuery()).isEqualTo("('리슬링') & ('드라이' | '2016') | ('드라이') & ('2016')");
    }

    @Test
    void commonNumberMatchesAloneOnlyWhenNothingElseIsTyped() {
        Map<String, Long> frequencies = Map.of("2016", 6000L, "12", 3000L, "pale", 6370L, "23", 400L);

        assertThat(CandidateTerms.of(List.of("토버모리", "2016"), frequencies).tsQuery()).isEqualTo("'토버모리'");
        // 숫자가 더 드물어도 글자로 된 단어로 찾는다.
        assertThat(CandidateTerms.of(List.of("pale", "2016"), frequencies).anyOf()).containsExactly("pale");
        assertThat(CandidateTerms.of(List.of("2016"), frequencies).anyOf()).containsExactly("2016");
        assertThat(CandidateTerms.of(List.of("2016", "12"), frequencies).anyOf()).containsExactly("12");
        // 드문 숫자는 다른 드문 단어와 같다.
        assertThat(CandidateTerms.of(List.of("닷사이", "23"), frequencies).anyOf()).containsExactly("닷사이", "23");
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
