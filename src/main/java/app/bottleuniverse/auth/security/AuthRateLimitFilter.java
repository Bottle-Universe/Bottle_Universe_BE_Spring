package app.bottleuniverse.auth.security;

import app.bottleuniverse.common.error.ErrorCode;
import app.bottleuniverse.common.error.ErrorResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Set;

/**
 * 민감 인증 엔드포인트(로그인·가입·재발송·인증·OAuth·갱신)에 대한 Redis 기반 Rate Limit 필터.
 */
public class AuthRateLimitFilter extends OncePerRequestFilter {

    private static final Set<String> PROTECTED_PATHS = Set.of(
            "/v1/auth/email/signup",
            "/v1/auth/email/resend",
            "/v1/auth/email/verify",
            "/v1/auth/email/login",
            "/v1/auth/oauth/google",
            "/v1/auth/oauth/kakao",
            "/v1/auth/refresh"
    );

    private final AuthRateLimiter rateLimiter;
    private final ObjectMapper objectMapper;

    public AuthRateLimitFilter(AuthRateLimiter rateLimiter, ObjectMapper objectMapper) {
        this.rateLimiter = rateLimiter;
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !"POST".equalsIgnoreCase(request.getMethod())
                || !PROTECTED_PATHS.contains(request.getRequestURI());
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        String bucket = request.getRequestURI().replace('/', '_');
        String clientIp = extractClientIp(request);
        AuthRateLimiter.RateLimitDecision decision = rateLimiter.check(bucket, clientIp);
        if (!decision.allowed()) {
            response.setStatus(ErrorCode.RATE_LIMIT_EXCEEDED.status().value());
            response.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(decision.retryAfterSeconds()));
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            objectMapper.writeValue(response.getWriter(), ErrorResponse.of(ErrorCode.RATE_LIMIT_EXCEEDED));
            return;
        }
        filterChain.doFilter(request, response);
    }

    private String extractClientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return forwarded.split(",")[0].trim();
        }
        return request.getRemoteAddr() != null ? request.getRemoteAddr() : "unknown";
    }
}
