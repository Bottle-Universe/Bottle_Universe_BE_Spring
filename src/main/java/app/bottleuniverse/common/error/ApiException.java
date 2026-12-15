package app.bottleuniverse.common.error;

import java.util.List;

public class ApiException extends RuntimeException {

    private final ErrorCode errorCode;
    private final List<ErrorResponse.ErrorField> fields;

    public ApiException(ErrorCode errorCode) {
        super(errorCode.message());
        this.errorCode = errorCode;
        this.fields = null;
    }

    public ApiException(ErrorCode errorCode, List<ErrorResponse.ErrorField> fields) {
        super(errorCode.message());
        this.errorCode = errorCode;
        this.fields = fields;
    }

    public ErrorCode errorCode() {
        return errorCode;
    }

    public List<ErrorResponse.ErrorField> fields() {
        return fields;
    }
}
