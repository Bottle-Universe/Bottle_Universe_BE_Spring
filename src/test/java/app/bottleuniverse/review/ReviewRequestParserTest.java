package app.bottleuniverse.review;

import app.bottleuniverse.common.error.ApiException;
import app.bottleuniverse.common.error.ErrorCode;
import app.bottleuniverse.common.error.ErrorResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ReviewRequestParserTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final ReviewRequestParser parser = new ReviewRequestParser();

    @Test
    void acceptsValidShortReviewWithZeroAndNullScoresAndValidLongReviewWithUnicodeCodePoints() throws Exception {
        var parsedShort = parser.parse(objectMapper.readTree("""
                {"type":"short","scores":{"sweet":0,"peat_smoky":10,"body":null}}
                """));
        assertThat(parsedShort).isInstanceOf(ReviewDtos.ShortReviewPayload.class);
        var scores = ((ReviewDtos.ShortReviewPayload) parsedShort).scores();
        assertThat(scores.get("sweet")).isEqualTo(0);
        assertThat(scores.get("peat_smoky")).isEqualTo(10);
        assertThat(scores.get("body")).isNull();
        assertThat(scores).hasSize(15);

        // 10 emojis (20 UTF-16 chars, 10 code points) and 5000 emojis (10000 UTF-16 chars, 5000 code points) must PASS
        String tenEmojis = "🥃".repeat(10);
        var parsed10 = parser.parse(objectMapper.readTree("{\"type\":\"long\",\"body\":\"" + tenEmojis + "\"}"));
        assertThat(((ReviewDtos.LongReviewPayload) parsed10).body()).isEqualTo(tenEmojis);

        String fiveThousandEmojis = "🥃".repeat(5000);
        var parsed5000 = parser.parse(objectMapper.readTree("{\"type\":\"long\",\"body\":\"" + fiveThousandEmojis + "\"}"));
        assertThat(((ReviewDtos.LongReviewPayload) parsed5000).body()).isEqualTo(fiveThousandEmojis);
    }

    @Test
    void matchesPydanticV2DiscriminatedUnionLocationsAndTypesExactly() throws Exception {
        // Non-object root -> ["body"] model_attributes_type
        assertExactValidationError("[]", List.of("body"), "model_attributes_type");
        // Missing type -> ["body"] union_tag_not_found
        assertExactValidationError("{\"scores\":{\"sweet\":5}}", List.of("body"), "union_tag_not_found");
        // Invalid type / numeric type -> ["body"] union_tag_invalid
        assertExactValidationError("{\"type\":\"medium\",\"body\":\"0123456789\"}", List.of("body"), "union_tag_invalid");
        assertExactValidationError("{\"type\":123}", List.of("body"), "union_tag_invalid");
        // Extra field on short -> ["body","short","x"] extra_forbidden
        assertExactValidationError("{\"type\":\"short\",\"scores\":{\"sweet\":5},\"x\":1}",
                List.of("body", "short", "x"), "extra_forbidden");
        // Float score -> ["body","short","scores","sweet"] int_type
        assertExactValidationError("{\"type\":\"short\",\"scores\":{\"sweet\":7.0}}",
                List.of("body", "short", "scores", "sweet"), "int_type");
        // Huge integer > int range -> ["body","short","scores","sweet"] less_than_equal
        assertExactValidationError("{\"type\":\"short\",\"scores\":{\"sweet\":1000000000000000000000000000000}}",
                List.of("body", "short", "scores", "sweet"), "less_than_equal");
        // 5 emojis (UTF-16 len=10, code points=5) -> ["body","long","body"] value_error
        assertExactValidationError("{\"type\":\"long\",\"body\":\"🥃🥃🥃🥃🥃\"}",
                List.of("body", "long", "body"), "value_error");
        // NBSP-wrapped 9 chars -> ["body","long","body"] value_error
        assertExactValidationError("{\"type\":\"long\",\"body\":\"\\u00a0123456789\\u00a0\"}",
                List.of("body", "long", "body"), "value_error");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"type\":\"short\",\"scores\":{\"sweet\":7.0}}",
            "{\"type\":\"short\",\"scores\":{\"sweet\":\"7\"}}",
            "{\"type\":\"short\",\"scores\":{\"sweet\":true}}",
            "{\"type\":\"short\",\"scores\":{\"sweet\":false}}",
            "{\"type\":\"short\",\"scores\":{\"sweet\":-1}}",
            "{\"type\":\"short\",\"scores\":{\"sweet\":11}}",
            "{\"type\":\"short\",\"scores\":{}}",
            "{\"type\":\"short\",\"scores\":{\"sweet\":null,\"body\":null}}",
            "{\"type\":\"short\",\"scores\":{\"sweet\":5,\"smokiness\":7}}",
            "{\"type\":\"short\",\"scores\":{\"sweet\":5},\"body\":\"extra\"}",
            "{\"type\":\"long\",\"body\":\"충분히 긴 리뷰 본문입니다.\",\"scores\":{\"sweet\":5}}",
            "{\"type\":\"long\",\"body\":\"   짧은글   \"}",
            "{\"type\":\"long\",\"body\":\"\\u0085123456789\\u0085\"}",
            "{\"type\":\"long\",\"body\":12345678901}",
            "{\"type\":\"medium\",\"body\":\"충분히 긴 리뷰 본문입니다.\"}"
    })
    void rejectsInvalidPayloadsWith422ValidationError(String json) throws Exception {
        var node = objectMapper.readTree(json);
        assertThatThrownBy(() -> parser.parse(node))
                .isInstanceOf(ApiException.class)
                .extracting("errorCode")
                .isEqualTo(ErrorCode.VALIDATION_ERROR);
    }

    private void assertExactValidationError(String json, List<Object> expectedLoc, String expectedType) throws Exception {
        var node = objectMapper.readTree(json);
        assertThatThrownBy(() -> parser.parse(node))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException api = (ApiException) ex;
                    assertThat(api.errorCode()).isEqualTo(ErrorCode.VALIDATION_ERROR);
                    assertThat(api.fields()).isNotEmpty();
                    ErrorResponse.ErrorField first = api.fields().get(0);
                    assertThat(first.location()).isEqualTo(expectedLoc);
                    assertThat(first.type()).isEqualTo(expectedType);
                });
    }
}
