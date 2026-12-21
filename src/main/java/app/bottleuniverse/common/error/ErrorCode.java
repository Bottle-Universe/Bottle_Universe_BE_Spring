package app.bottleuniverse.common.error;

import org.springframework.http.HttpStatus;

/**
 * Bottle Universe v0.2 API 계약과 1:1 매핑되는 표준 오류 코드.
 * 프론트엔드는 {@code error.code} 문자열로 분기한다.
 */
public enum ErrorCode {
    // Auth
    EMAIL_ALREADY_REGISTERED(HttpStatus.CONFLICT, "email_already_registered", "Email is already registered"),
    NICKNAME_ALREADY_TAKEN(HttpStatus.CONFLICT, "nickname_already_taken", "Nickname is already taken"),
    INVALID_NICKNAME(HttpStatus.UNPROCESSABLE_ENTITY, "invalid_nickname", "Nickname must be 2-20 Korean/English letters, numbers, or underscores"),
    NICKNAME_REQUIRED(HttpStatus.UNPROCESSABLE_ENTITY, "nickname_required", "Nickname is required for a new social account"),
    INVALID_OR_EXPIRED_SIGNUP_TOKEN(HttpStatus.BAD_REQUEST, "invalid_or_expired_signup_token", "Signup token is invalid or expired"),
    INVALID_CREDENTIALS(HttpStatus.UNAUTHORIZED, "invalid_credentials", "Email or password is incorrect"),
    EMAIL_NOT_VERIFIED(HttpStatus.FORBIDDEN, "email_not_verified", "Email verification is required"),
    INVALID_OR_EXPIRED_VERIFICATION_TOKEN(HttpStatus.BAD_REQUEST, "invalid_or_expired_verification_token", "Verification token is invalid or expired"),
    USER_UNAVAILABLE(HttpStatus.FORBIDDEN, "user_unavailable", "User account is unavailable"),
    MISSING_ACCESS_TOKEN(HttpStatus.UNAUTHORIZED, "missing_access_token", "Access token is required"),
    INVALID_ACCESS_TOKEN(HttpStatus.UNAUTHORIZED, "invalid_access_token", "Access token is invalid or expired"),
    INVALID_REFRESH_TOKEN(HttpStatus.UNAUTHORIZED, "invalid_refresh_token", "Refresh token is invalid or expired"),
    INVALID_REDIRECT_URI(HttpStatus.BAD_REQUEST, "invalid_redirect_uri", "Redirect URI is not allowed for this provider"),
    OAUTH_EXCHANGE_FAILED(HttpStatus.UNAUTHORIZED, "oauth_exchange_failed", "OAuth authentication failed; please start again"),
    PROVIDER_REVOKE_FAILED(HttpStatus.SERVICE_UNAVAILABLE, "provider_revoke_failed", "External sign-in provider revocation failed; please try again"),
    PROVIDER_REVOKE_MISCONFIGURED(HttpStatus.INTERNAL_SERVER_ERROR, "provider_revoke_misconfigured", "Account deletion is temporarily unavailable due to a server configuration error; please contact support"),
    AUTH_TEMPORARILY_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "auth_temporarily_unavailable", "Authentication is temporarily unavailable; please try again"),
    ACCOUNT_EXISTS_WITH_DIFFERENT_METHOD(HttpStatus.CONFLICT, "account_exists_with_different_method", "An account with this email already exists; sign in with your existing method"),
    SOCIAL_ACCOUNT_CONFLICT(HttpStatus.CONFLICT, "social_account_conflict", "Social account could not be linked"),
    EMAIL_DELIVERY_FAILED(HttpStatus.SERVICE_UNAVAILABLE, "email_delivery_failed", "Verification email could not be sent; please request a resend"),
    RATE_LIMIT_EXCEEDED(HttpStatus.TOO_MANY_REQUESTS, "rate_limit_exceeded", "Too many requests; please try again later"),

    // Catalog, Flavor, Reviews, Personal, Dogam
    CATALOG_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "catalog_unavailable", "Product catalog is unavailable"),
    VISION_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "vision_unavailable", "Label recognition service is temporarily unavailable; please try again"),
    FLAVOR_SPACE_NOT_BUILT(HttpStatus.CONFLICT, "flavor_space_not_built", "Flavor space has not been built"),
    TEXT_OR_SCORES_REQUIRED(HttpStatus.BAD_REQUEST, "text_or_scores_required", "Text or scores are required"),
    PRODUCT_NOT_FOUND(HttpStatus.NOT_FOUND, "product_not_found", "Product was not found or is not available"),
    IMAGE_NOT_AVAILABLE(HttpStatus.NOT_FOUND, "image_not_available", "Product image is not available"),
    REVIEW_NOT_FOUND(HttpStatus.NOT_FOUND, "review_not_found", "Review was not found"),
    REVIEW_ALREADY_EXISTS(HttpStatus.CONFLICT, "review_already_exists", "You have already reviewed this product; update your review instead"),
    INVALID_CURSOR(HttpStatus.BAD_REQUEST, "invalid_cursor", "Pagination cursor is invalid"),
    ANALYSIS_NOT_RETRYABLE(HttpStatus.CONFLICT, "analysis_not_retryable", "Only a long review whose analysis failed can be retried"),
    SCAN_NOT_FOUND(HttpStatus.NOT_FOUND, "scan_not_found", "Scan history was not found"),
    COUNTRY_NOT_FOUND(HttpStatus.NOT_FOUND, "country_not_found", "Country was not found in the dogam"),
    TASTED_AT_IN_FUTURE(HttpStatus.UNPROCESSABLE_ENTITY, "tasted_at_in_future", "Tasted time cannot be in the future"),
    TASTED_AT_TIMEZONE_REQUIRED(HttpStatus.UNPROCESSABLE_ENTITY, "tasted_at_timezone_required", "Tasted time must include a timezone"),

    // Generic HTTP & Validation
    VALIDATION_ERROR(HttpStatus.UNPROCESSABLE_ENTITY, "validation_error", "Request validation failed"),
    BAD_REQUEST(HttpStatus.BAD_REQUEST, "bad_request", "Bad Request"),
    FORBIDDEN(HttpStatus.FORBIDDEN, "forbidden", "Forbidden"),
    NOT_FOUND(HttpStatus.NOT_FOUND, "not_found", "Not Found"),
    METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED, "method_not_allowed", "Method Not Allowed"),
    INTERNAL_SERVER_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "internal_server_error", "An unexpected server error occurred");

    private final HttpStatus status;
    private final String code;
    private final String message;

    ErrorCode(HttpStatus status, String code, String message) {
        this.status = status;
        this.code = code;
        this.message = message;
    }

    public HttpStatus status() {
        return status;
    }

    public String code() {
        return code;
    }

    public String message() {
        return message;
    }
}
