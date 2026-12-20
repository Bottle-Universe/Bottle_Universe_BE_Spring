package app.bottleuniverse.common.error;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/**
 * FastAPI v0.2 호환 오류 응답 봉투:
 * {@code {"error": {"code": "...", "message": "...", "fields": [...]}}}
 * 입력 원문(비밀번호·토큰·이메일 등)은 절대 포함하지 않는다.
 */
public record ErrorResponse(ErrorDetail error) {

    public static ErrorResponse of(ErrorCode errorCode) {
        return new ErrorResponse(new ErrorDetail(errorCode.code(), errorCode.message(), null, null, null));
    }

    public static ErrorResponse of(ErrorCode errorCode, List<ErrorField> fields) {
        List<ErrorField> normalized = (fields == null || fields.isEmpty()) ? null : List.copyOf(fields);
        return new ErrorResponse(new ErrorDetail(errorCode.code(), errorCode.message(), normalized, null, null));
    }

    public static ErrorResponse signupRequired(String signupToken) {
        ErrorCode code = ErrorCode.NICKNAME_REQUIRED;
        return new ErrorResponse(new ErrorDetail(code.code(), code.message(), null, signupToken, null));
    }

    public static ErrorResponse accountExistsWithDifferentMethod(List<String> existingProviders) {
        ErrorCode code = ErrorCode.ACCOUNT_EXISTS_WITH_DIFFERENT_METHOD;
        List<String> normalized = existingProviders == null ? List.of() : List.copyOf(existingProviders);
        return new ErrorResponse(new ErrorDetail(code.code(), code.message(), null, null, normalized));
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ErrorDetail(
            String code,
            String message,
            List<ErrorField> fields,
            @JsonProperty("signup_token") String signupToken,
            @JsonProperty("existing_providers") List<String> existingProviders
    ) {
    }

    public record ErrorField(
            List<Object> location,
            String type
    ) {
    }
}
