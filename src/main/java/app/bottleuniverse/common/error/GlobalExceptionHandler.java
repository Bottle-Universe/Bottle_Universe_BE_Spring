package app.bottleuniverse.common.error;

import app.bottleuniverse.config.CorsProperties;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.exc.InvalidFormatException;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException;
import jakarta.persistence.PersistenceException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Path;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.context.MessageSourceResolvable;
import org.springframework.dao.DataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.validation.ObjectError;
import org.springframework.validation.method.ParameterValidationResult;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * FastAPI v0.2 오류 계약과 100% 호환되는 전역 예외 처리기.
 *
 * <ul>
 *   <li>모든 검증 오류는 HTTP 422 {@code validation_error} + {@code fields} 배열로 반환</li>
 *   <li>비밀번호·토큰 등 입력 원문({@code rejectedValue})은 절대 응답이나 로그에 남기지 않음</li>
 *   <li>처리되지 않은 500 오류에도 허용된 Origin의 CORS 헤더를 부착</li>
 * </ul>
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    private final CorsProperties corsProperties;

    public GlobalExceptionHandler(CorsProperties corsProperties) {
        this.corsProperties = corsProperties;
    }

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ErrorResponse> handleApiException(ApiException ex) {
        ErrorCode code = ex.errorCode();
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(code.status());
        if (code == ErrorCode.AUTH_TEMPORARILY_UNAVAILABLE || code == ErrorCode.VISION_UNAVAILABLE) {
            builder.cacheControl(CacheControl.noStore())
                    .header(HttpHeaders.RETRY_AFTER, "5");
        }
        if (ex instanceof RateLimitExceededException limited) {
            builder.header(HttpHeaders.RETRY_AFTER, String.valueOf(limited.retryAfterSeconds()));
        }
        return builder.body(ErrorResponse.of(code, ex.fields()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ErrorResponse> handleMethodArgumentNotValid(MethodArgumentNotValidException ex) {
        List<ErrorResponse.ErrorField> fields = new ArrayList<>();
        for (FieldError fieldError : ex.getBindingResult().getFieldErrors()) {
            fields.add(new ErrorResponse.ErrorField(
                    toBodyLocation(fieldError.getField()),
                    normalizeConstraintCode(fieldError.getCode())
            ));
        }
        for (ObjectError globalError : ex.getBindingResult().getGlobalErrors()) {
            fields.add(new ErrorResponse.ErrorField(
                    List.of("body"),
                    normalizeConstraintCode(globalError.getCode())
            ));
        }
        return validationResponse(fields);
    }

    @ExceptionHandler(HandlerMethodValidationException.class)
    public ResponseEntity<ErrorResponse> handleHandlerMethodValidation(HandlerMethodValidationException ex) {
        List<ErrorResponse.ErrorField> fields = new ArrayList<>();
        for (ParameterValidationResult result : ex.getParameterValidationResults()) {
            String paramName = result.getMethodParameter().getParameterName();
            List<Object> location = paramName != null
                    ? List.of("query", toSnakeCase(paramName))
                    : List.of("query");
            for (MessageSourceResolvable error : result.getResolvableErrors()) {
                String code = (error.getCodes() != null && error.getCodes().length > 0)
                        ? error.getCodes()[error.getCodes().length - 1]
                        : "value_error";
                fields.add(new ErrorResponse.ErrorField(location, normalizeConstraintCode(code)));
            }
        }
        return validationResponse(fields);
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ErrorResponse> handleConstraintViolation(ConstraintViolationException ex) {
        List<ErrorResponse.ErrorField> fields = ex.getConstraintViolations().stream()
                .map(this::toConstraintErrorField)
                .toList();
        return validationResponse(fields);
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<ErrorResponse> handleMissingParam(MissingServletRequestParameterException ex) {
        List<ErrorResponse.ErrorField> fields = List.of(
                new ErrorResponse.ErrorField(List.of("query", toSnakeCase(ex.getParameterName())), "missing")
        );
        return validationResponse(fields);
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ErrorResponse> handleTypeMismatch(MethodArgumentTypeMismatchException ex) {
        String name = ex.getName();
        List<ErrorResponse.ErrorField> fields = List.of(
                new ErrorResponse.ErrorField(List.of("query", toSnakeCase(name)), "type_error")
        );
        return validationResponse(fields);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ErrorResponse> handleUnreadableBody(HttpMessageNotReadableException ex) {
        Throwable cause = ex.getCause();
        if (cause instanceof UnrecognizedPropertyException unrecognized) {
            List<Object> loc = fromJacksonPath(unrecognized.getPath());
            return validationResponse(List.of(new ErrorResponse.ErrorField(loc, "extra_forbidden")));
        }
        if (cause instanceof InvalidFormatException invalidFormat) {
            List<Object> loc = fromJacksonPath(invalidFormat.getPath());
            return validationResponse(List.of(new ErrorResponse.ErrorField(loc, "type_error")));
        }
        if (cause instanceof MismatchedInputException mismatched) {
            List<Object> loc = fromJacksonPath(mismatched.getPath());
            return validationResponse(List.of(new ErrorResponse.ErrorField(loc, "type_error")));
        }
        return validationResponse(List.of(new ErrorResponse.ErrorField(List.of("body"), "json_invalid")));
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ErrorResponse> handleNotFound(NoResourceFoundException ex) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(ErrorResponse.of(ErrorCode.NOT_FOUND));
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ErrorResponse> handleMethodNotAllowed(HttpRequestMethodNotSupportedException ex) {
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
                .body(ErrorResponse.of(ErrorCode.METHOD_NOT_ALLOWED));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorResponse> handleUnexpected(Exception ex, HttpServletRequest request) {
        DatabaseErrorMetadata dbMeta = extractDatabaseErrorMetadata(ex);
        if (dbMeta != null) {
            // Never log raw SQL exception messages or PostgreSQL DETAIL (may contain email/token PII).
            log.error("Unhandled database exception on {} {} exception_type={} sql_state={} constraint={} request_id={}",
                    request.getMethod(),
                    request.getRequestURI(),
                    ex.getClass().getSimpleName(),
                    dbMeta.sqlState(),
                    dbMeta.constraint(),
                    resolveRequestId(request));
        } else {
            log.error("Unhandled server exception on {} {}", request.getMethod(), request.getRequestURI(), ex);
        }
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR);
        String origin = request.getHeader(HttpHeaders.ORIGIN);
        if (origin != null && corsProperties.allowedOrigins().contains(origin)) {
            builder.header(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, origin);
            builder.header(HttpHeaders.VARY, HttpHeaders.ORIGIN);
        }
        return builder.body(ErrorResponse.of(ErrorCode.INTERNAL_SERVER_ERROR));
    }

    private record DatabaseErrorMetadata(String sqlState, String constraint) {}

    private static DatabaseErrorMetadata extractDatabaseErrorMetadata(Throwable ex) {
        boolean isDbException = false;
        String sqlState = "unknown";
        String constraint = "none";
        Throwable cursor = ex;
        int depth = 0;
        while (cursor != null && depth++ < 16) {
            if (cursor instanceof DataAccessException || cursor instanceof PersistenceException || cursor instanceof SQLException) {
                isDbException = true;
            }
            if (cursor instanceof org.hibernate.exception.ConstraintViolationException hibernateCve
                    && hibernateCve.getConstraintName() != null
                    && !hibernateCve.getConstraintName().isBlank()) {
                constraint = hibernateCve.getConstraintName();
            }
            if (cursor instanceof SQLException sqlEx) {
                if ("unknown".equals(sqlState) && sqlEx.getSQLState() != null) {
                    sqlState = sqlEx.getSQLState();
                }
                if ("none".equals(constraint)) {
                    String pgConstraint = extractPgConstraintName(sqlEx);
                    if (pgConstraint != null && !pgConstraint.isBlank()) {
                        constraint = pgConstraint;
                    }
                }
            }
            cursor = cursor.getCause();
        }
        return isDbException ? new DatabaseErrorMetadata(sqlState, constraint) : null;
    }

    private static String extractPgConstraintName(SQLException sqlEx) {
        try {
            Object serverError = sqlEx.getClass().getMethod("getServerErrorMessage").invoke(sqlEx);
            if (serverError == null) {
                return null;
            }
            Object constraintName = serverError.getClass().getMethod("getConstraint").invoke(serverError);
            return constraintName instanceof String s ? s : null;
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }

    private static String resolveRequestId(HttpServletRequest request) {
        String mdcId = MDC.get("request_id");
        if (mdcId != null && !mdcId.isBlank()) {
            return mdcId;
        }
        String header = request.getHeader("X-Request-Id");
        if (header == null || header.isBlank()) {
            return "none";
        }
        String cleaned = header.replaceAll("[^A-Za-z0-9._-]", "");
        return cleaned.isEmpty() ? "none" : cleaned.substring(0, Math.min(64, cleaned.length()));
    }

    private ResponseEntity<ErrorResponse> validationResponse(List<ErrorResponse.ErrorField> fields) {
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY)
                .body(ErrorResponse.of(ErrorCode.VALIDATION_ERROR, fields));
    }

    private ErrorResponse.ErrorField toConstraintErrorField(ConstraintViolation<?> violation) {
        List<Object> location = new ArrayList<>();
        location.add("query");
        String leaf = null;
        for (Path.Node node : violation.getPropertyPath()) {
            if (node.getName() != null) {
                leaf = node.getName();
            }
        }
        if (leaf != null) {
            location.add(toSnakeCase(leaf));
        }
        String annotationName = violation.getConstraintDescriptor().getAnnotation().annotationType().getSimpleName();
        return new ErrorResponse.ErrorField(location, normalizeConstraintCode(annotationName));
    }

    private List<Object> fromJacksonPath(List<JsonMappingException.Reference> path) {
        List<Object> location = new ArrayList<>();
        location.add("body");
        for (JsonMappingException.Reference ref : path) {
            if (ref.getFieldName() != null) {
                location.add(toSnakeCase(ref.getFieldName()));
            } else if (ref.getIndex() >= 0) {
                location.add(ref.getIndex());
            }
        }
        return location;
    }

    private List<Object> toBodyLocation(String fieldPath) {
        List<Object> location = new ArrayList<>();
        location.add("body");
        if (fieldPath == null || fieldPath.isBlank()) {
            return location;
        }
        for (String segment : fieldPath.split("\\.")) {
            int bracketStart = segment.indexOf('[');
            if (bracketStart >= 0 && segment.endsWith("]")) {
                String namePart = segment.substring(0, bracketStart);
                String indexPart = segment.substring(bracketStart + 1, segment.length() - 1);
                if (!namePart.isEmpty()) {
                    location.add(toSnakeCase(namePart));
                }
                try {
                    location.add(Integer.parseInt(indexPart));
                } catch (NumberFormatException ignored) {
                    location.add(indexPart);
                }
            } else {
                location.add(toSnakeCase(segment));
            }
        }
        return location;
    }

    private String normalizeConstraintCode(String code) {
        if (code == null || code.isBlank()) {
            return "value_error";
        }
        return switch (code) {
            case "NotNull", "NotBlank", "NotEmpty" -> "missing";
            case "Email" -> "email_format";
            case "Size", "Length" -> "string_length";
            case "Min", "DecimalMin" -> "greater_than_equal";
            case "Max", "DecimalMax" -> "less_than_equal";
            case "Pattern" -> "string_pattern_mismatch";
            default -> toSnakeCase(code);
        };
    }

    static String toSnakeCase(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(input.length() + 4);
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (Character.isUpperCase(c)) {
                if (i > 0 && input.charAt(i - 1) != '_') {
                    sb.append('_');
                }
                sb.append(Character.toLowerCase(c));
            } else {
                sb.append(c);
            }
        }
        return sb.toString().toLowerCase(Locale.ROOT);
    }
}
