package app.bottleuniverse.review;

import app.bottleuniverse.common.error.ApiException;
import app.bottleuniverse.common.error.ErrorCode;
import app.bottleuniverse.common.error.ErrorResponse;
import app.bottleuniverse.flavor.FlavorAxes;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pydantic {@code StrictInt} + {@code ConfigDict(extra="forbid")} + {@code Field(discriminator="type")}
 * 리뷰 입력 계약을 100% 엄격하게 검증하는 파서.
 *
 * <ul>
 *   <li>알 수 없는 최상위/점수 필드 → 422 {@code extra_forbidden}</li>
 *   <li>{@code 7.0}, {@code "7"}, {@code true}, {@code false} 등 비정수 JSON 토큰 → 422 {@code int_type}</li>
 *   <li>범위 외 점수(&lt;0 또는 &gt;10) → 422 {@code greater_than_equal} / {@code less_than_equal}</li>
 *   <li>모든 축이 null/생략된 짧은 리뷰 → 422 {@code value_error}</li>
 *   <li>긴 리뷰 본문 공백 제거 후 길이 &lt;10 또는 &gt;5000 → 422 {@code value_error}</li>
 * </ul>
 */
@Component
public class ReviewRequestParser {

    public static final int REVIEW_BODY_MIN_LENGTH = 10;
    public static final int REVIEW_BODY_MAX_LENGTH = 5000;

    public ReviewDtos.ParsedReviewRequest parse(JsonNode root) {
        if (root == null || !root.isObject()) {
            throw validationError(List.of(new ErrorResponse.ErrorField(List.of("body"), "model_type")));
        }

        JsonNode typeNode = root.get("type");
        if (typeNode == null || !typeNode.isTextual()) {
            throw validationError(List.of(new ErrorResponse.ErrorField(List.of("body", "type"), "union_tag_invalid")));
        }

        String type = typeNode.asText();
        return switch (type) {
            case "short" -> parseShort(root);
            case "long" -> parseLong(root);
            default -> throw validationError(List.of(new ErrorResponse.ErrorField(List.of("body", "type"), "union_tag_invalid")));
        };
    }

    private ReviewDtos.ShortReviewPayload parseShort(JsonNode root) {
        List<ErrorResponse.ErrorField> errors = new ArrayList<>();
        Iterator<String> fieldNames = root.fieldNames();
        while (fieldNames.hasNext()) {
            String field = fieldNames.next();
            if (!"type".equals(field) && !"scores".equals(field)) {
                errors.add(new ErrorResponse.ErrorField(List.of("body", field), "extra_forbidden"));
            }
        }

        JsonNode scoresNode = root.get("scores");
        if (scoresNode == null || scoresNode.isNull()) {
            errors.add(new ErrorResponse.ErrorField(List.of("body", "scores"), "missing"));
            throw validationError(errors);
        }
        if (!scoresNode.isObject()) {
            errors.add(new ErrorResponse.ErrorField(List.of("body", "scores"), "model_type"));
            throw validationError(errors);
        }

        Iterator<Map.Entry<String, JsonNode>> scoreEntries = scoresNode.fields();
        while (scoreEntries.hasNext()) {
            Map.Entry<String, JsonNode> entry = scoreEntries.next();
            String key = entry.getKey();
            if (!FlavorAxes.AXIS_SET.contains(key)) {
                errors.add(new ErrorResponse.ErrorField(List.of("body", "scores", key), "extra_forbidden"));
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
                errors.add(new ErrorResponse.ErrorField(List.of("body", "scores", axis), "int_type"));
                continue;
            }
            if (!val.canConvertToInt()) {
                errors.add(new ErrorResponse.ErrorField(List.of("body", "scores", axis), "int_type"));
                continue;
            }
            int intVal = val.intValue();
            if (intVal < FlavorAxes.SCORE_MIN) {
                errors.add(new ErrorResponse.ErrorField(List.of("body", "scores", axis), "greater_than_equal"));
                continue;
            }
            if (intVal > FlavorAxes.SCORE_MAX) {
                errors.add(new ErrorResponse.ErrorField(List.of("body", "scores", axis), "less_than_equal"));
                continue;
            }
            scores.put(axis, intVal);
            nonNullCount++;
        }

        if (errors.isEmpty() && nonNullCount == 0) {
            errors.add(new ErrorResponse.ErrorField(List.of("body", "scores"), "value_error"));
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
                errors.add(new ErrorResponse.ErrorField(List.of("body", field), "extra_forbidden"));
            }
        }

        JsonNode bodyNode = root.get("body");
        if (bodyNode == null || bodyNode.isNull()) {
            errors.add(new ErrorResponse.ErrorField(List.of("body", "body"), "missing"));
            throw validationError(errors);
        }
        if (!bodyNode.isTextual()) {
            errors.add(new ErrorResponse.ErrorField(List.of("body", "body"), "string_type"));
            throw validationError(errors);
        }

        String stripped = bodyNode.asText().strip();
        if (stripped.length() < REVIEW_BODY_MIN_LENGTH || stripped.length() > REVIEW_BODY_MAX_LENGTH) {
            errors.add(new ErrorResponse.ErrorField(List.of("body", "body"), "value_error"));
        }

        if (!errors.isEmpty()) {
            throw validationError(errors);
        }
        return new ReviewDtos.LongReviewPayload(stripped);
    }

    private static ApiException validationError(List<ErrorResponse.ErrorField> fields) {
        return new ApiException(ErrorCode.VALIDATION_ERROR, fields);
    }
}
