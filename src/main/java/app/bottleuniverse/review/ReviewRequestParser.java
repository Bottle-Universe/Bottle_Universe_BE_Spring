package app.bottleuniverse.review;

import app.bottleuniverse.common.error.ApiException;
import app.bottleuniverse.common.error.ErrorCode;
import app.bottleuniverse.common.error.ErrorResponse;
import app.bottleuniverse.flavor.FlavorAxes;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pydantic v2 {@code StrictInt} + {@code ConfigDict(extra="forbid")} + {@code Field(discriminator="type")}
 * 리뷰 입력 계약을 오류 위치({@code fields[].location})·오류 유형({@code fields[].type})·코드포인트 길이까지
 * 1:1로 일치시키는 파서.
 */
@Component
public class ReviewRequestParser {

    public static final int REVIEW_BODY_MIN_LENGTH = 10;
    public static final int REVIEW_BODY_MAX_LENGTH = 5000;

    public ReviewDtos.ParsedReviewRequest parse(JsonNode root) {
        if (root == null || !root.isObject()) {
            throw validationError(List.of(new ErrorResponse.ErrorField(List.of("body"), "model_attributes_type")));
        }

        JsonNode typeNode = root.get("type");
        if (typeNode == null) {
            throw validationError(List.of(new ErrorResponse.ErrorField(List.of("body"), "union_tag_not_found")));
        }
        if (!typeNode.isTextual()) {
            throw validationError(List.of(new ErrorResponse.ErrorField(List.of("body"), "union_tag_invalid")));
        }

        String type = typeNode.asText();
        return switch (type) {
            case "short" -> parseShort(root);
            case "long" -> parseLong(root);
            default -> throw validationError(List.of(new ErrorResponse.ErrorField(List.of("body"), "union_tag_invalid")));
        };
    }

    private ReviewDtos.ShortReviewPayload parseShort(JsonNode root) {
        List<ErrorResponse.ErrorField> errors = new ArrayList<>();
        Iterator<String> fieldNames = root.fieldNames();
        while (fieldNames.hasNext()) {
            String field = fieldNames.next();
            if (!"type".equals(field) && !"scores".equals(field)) {
                errors.add(new ErrorResponse.ErrorField(List.of("body", "short", field), "extra_forbidden"));
            }
        }

        JsonNode scoresNode = root.get("scores");
        if (scoresNode == null || scoresNode.isNull()) {
            errors.add(new ErrorResponse.ErrorField(List.of("body", "short", "scores"), "missing"));
            throw validationError(errors);
        }
        if (!scoresNode.isObject()) {
            errors.add(new ErrorResponse.ErrorField(List.of("body", "short", "scores"), "model_attributes_type"));
            throw validationError(errors);
        }

        Iterator<Map.Entry<String, JsonNode>> scoreEntries = scoresNode.fields();
        while (scoreEntries.hasNext()) {
            Map.Entry<String, JsonNode> entry = scoreEntries.next();
            String key = entry.getKey();
            if (!FlavorAxes.AXIS_SET.contains(key)) {
                errors.add(new ErrorResponse.ErrorField(List.of("body", "short", "scores", key), "extra_forbidden"));
            }
        }

        Map<String, Integer> scores = new LinkedHashMap<>();
        int nonNullCount = 0;
        for (String axis : FlavorAxes.AXES) {
            JsonNode val = scoresNode.get(axis);
            if (val == null || val.isNull()) {
                scores.put(axis, null);
                continue;
            }
            // StrictInt: reject boolean, float/double (e.g. 7.0), string ("7"), array, object
            if (!val.isIntegralNumber() || val.isBoolean() || val.isFloatingPointNumber() || val.isTextual()) {
                errors.add(new ErrorResponse.ErrorField(List.of("body", "short", "scores", axis), "int_type"));
                continue;
            }
            if (!val.canConvertToInt()) {
                BigInteger big = val.bigIntegerValue();
                String boundType = big.signum() < 0 ? "greater_than_equal" : "less_than_equal";
                errors.add(new ErrorResponse.ErrorField(List.of("body", "short", "scores", axis), boundType));
                continue;
            }
            int intVal = val.intValue();
            if (intVal < FlavorAxes.SCORE_MIN) {
                errors.add(new ErrorResponse.ErrorField(List.of("body", "short", "scores", axis), "greater_than_equal"));
                continue;
            }
            if (intVal > FlavorAxes.SCORE_MAX) {
                errors.add(new ErrorResponse.ErrorField(List.of("body", "short", "scores", axis), "less_than_equal"));
                continue;
            }
            scores.put(axis, intVal);
            nonNullCount++;
        }

        if (errors.isEmpty() && nonNullCount == 0) {
            errors.add(new ErrorResponse.ErrorField(List.of("body", "short", "scores"), "value_error"));
        }

        if (!errors.isEmpty()) {
            throw validationError(errors);
        }
        return new ReviewDtos.ShortReviewPayload(scores);
    }

    private ReviewDtos.LongReviewPayload parseLong(JsonNode root) {
        List<ErrorResponse.ErrorField> errors = new ArrayList<>();
        Iterator<String> fieldNames = root.fieldNames();
        while (fieldNames.hasNext()) {
            String field = fieldNames.next();
            if (!"type".equals(field) && !"body".equals(field)) {
                errors.add(new ErrorResponse.ErrorField(List.of("body", "long", field), "extra_forbidden"));
            }
        }

        JsonNode bodyNode = root.get("body");
        if (bodyNode == null || bodyNode.isNull()) {
            errors.add(new ErrorResponse.ErrorField(List.of("body", "long", "body"), "missing"));
            throw validationError(errors);
        }
        if (!bodyNode.isTextual()) {
            errors.add(new ErrorResponse.ErrorField(List.of("body", "long", "body"), "string_type"));
            throw validationError(errors);
        }

        String stripped = stripUnicodeWhitespace(bodyNode.asText());
        int codePointLen = stripped.codePointCount(0, stripped.length());
        if (codePointLen < REVIEW_BODY_MIN_LENGTH || codePointLen > REVIEW_BODY_MAX_LENGTH) {
            errors.add(new ErrorResponse.ErrorField(List.of("body", "long", "body"), "value_error"));
        }

        if (!errors.isEmpty()) {
            throw validationError(errors);
        }
        return new ReviewDtos.LongReviewPayload(stripped);
    }

    /** Python {@code str.strip()} 기준(U+00A0 NBSP, U+2007, U+202F 포함) 공백 제거 */
    static String stripUnicodeWhitespace(String s) {
        int start = 0;
        int end = s.length();
        while (start < end) {
            int cp = s.codePointAt(start);
            if (!isPythonSpace(cp)) {
                break;
            }
            start += Character.charCount(cp);
        }
        while (end > start) {
            int cp = s.codePointBefore(end);
            if (!isPythonSpace(cp)) {
                break;
            }
            end -= Character.charCount(cp);
        }
        return s.substring(start, end);
    }

    private static boolean isPythonSpace(int cp) {
        return cp == 0x0085 || Character.isWhitespace(cp) || Character.isSpaceChar(cp);
    }

    private static ApiException validationError(List<ErrorResponse.ErrorField> fields) {
        return new ApiException(ErrorCode.VALIDATION_ERROR, fields);
    }
}
