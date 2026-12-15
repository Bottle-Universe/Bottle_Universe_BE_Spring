package app.bottleuniverse.review;

import app.bottleuniverse.common.error.ApiException;
import app.bottleuniverse.common.error.ErrorCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ReviewRequestParserTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final ReviewRequestParser parser = new ReviewRequestParser();

    @Test
    void acceptsValidShortReviewWithZeroAndNullScoresAndValidLongReview() throws Exception {
        var parsedShort = parser.parse(objectMapper.readTree("""
                {"type":"short","scores":{"sweet":0,"peat_smoky":10,"body":null}}
                """));
        assertThat(parsedShort).isInstanceOf(ReviewDtos.ShortReviewPayload.class);
        var scores = ((ReviewDtos.ShortReviewPayload) parsedShort).scores();
        assertThat(scores.get("sweet")).isEqualTo(0);
        assertThat(scores.get("peat_smoky")).isEqualTo(10);
        assertThat(scores.get("body")).isNull();
        assertThat(scores).hasSize(15);

        var parsedLong = parser.parse(objectMapper.readTree("""
                {"type":"long","body":"   스모키한 피트와 바닐라 여운이 매우 길게 남습니다.   "}
                """));
        assertThat(parsedLong).isInstanceOf(ReviewDtos.LongReviewPayload.class);
        assertThat(((ReviewDtos.LongReviewPayload) parsedLong).body())
                .isEqualTo("스모키한 피트와 바닐라 여운이 매우 길게 남습니다.");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            // 1. Float coercion (7.0) rejected by StrictInt
            "{\"type\":\"short\",\"scores\":{\"sweet\":7.0}}",
            // 2. String coercion ("7") rejected by StrictInt
            "{\"type\":\"short\",\"scores\":{\"sweet\":\"7\"}}",
            // 3. Boolean true rejected by StrictInt
            "{\"type\":\"short\",\"scores\":{\"sweet\":true}}",
            // 4. Boolean false rejected by StrictInt
            "{\"type\":\"short\",\"scores\":{\"sweet\":false}}",
            // 5. Below min (-1)
            "{\"type\":\"short\",\"scores\":{\"sweet\":-1}}",
            // 6. Above max (11)
            "{\"type\":\"short\",\"scores\":{\"sweet\":11}}",
            // 7. All scores null / empty object
            "{\"type\":\"short\",\"scores\":{}}",
            // 8. Explicit all-null scores
            "{\"type\":\"short\",\"scores\":{\"sweet\":null,\"body\":null}}",
            // 9. Unknown axis in scores (extra="forbid")
            "{\"type\":\"short\",\"scores\":{\"sweet\":5,\"smokiness\":7}}",
            // 10. Extra top-level field on short review (extra="forbid")
            "{\"type\":\"short\",\"scores\":{\"sweet\":5},\"body\":\"extra\"}",
            // 11. Extra top-level field on long review (extra="forbid")
            "{\"type\":\"long\",\"body\":\"충분히 긴 리뷰 본문입니다.\",\"scores\":{\"sweet\":5}}",
            // 12. Long review body too short (< 10 chars after strip)
            "{\"type\":\"long\",\"body\":\"   짧은글   \"}",
            // 13. Non-string body on long review
            "{\"type\":\"long\",\"body\":12345678901}",
            // 14. Invalid discriminator type
            "{\"type\":\"medium\",\"body\":\"충분히 긴 리뷰 본문입니다.\"}"
    })
    void rejectsInvalidPayloadsWith422ValidationError(String json) throws Exception {
        var node = objectMapper.readTree(json);
        assertThatThrownBy(() -> parser.parse(node))
                .isInstanceOf(ApiException.class)
                .extracting("errorCode")
                .isEqualTo(ErrorCode.VALIDATION_ERROR);
    }
}
