package app.bottleuniverse.common.error;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * FastAPI v0.2 호환 오류 응답 봉투:
 * {@code {"error": {"code": "...", "message": "...", "fields": [...]}}}
 * 입력 원문(비밀번호·토큰 등)은 절대 포함하지 않는다.
 */
public record ErrorResponse(ErrorDetail error) {

    public static ErrorResponse of(ErrorCode errorCode) {
        return new ErrorResponse(new ErrorDetail(errorCode.code(), errorCode.message(), null));
    }

    public static ErrorResponse of(ErrorCode errorCode, List<ErrorField> fields) {
        List<ErrorField> normalized = (fields == null || fields.isEmpty()) ? null : List.copyOf(fields);
        return new ErrorResponse(new ErrorDetail(errorCode.code(), errorCode.message(), normalized));
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ErrorDetail(
            String code,
            String message,
            List<ErrorField> fields
    ) {
    }

    public record ErrorField(
            List<Object> location,
            String type
    ) {
    }
}
