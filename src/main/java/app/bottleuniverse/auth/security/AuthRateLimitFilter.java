package app.bottleuniverse.auth.security;

import app.bottleuniverse.common.error.ErrorCode;
import app.bottleuniverse.common.error.ErrorResponse;
import app.bottleuniverse.common.ratelimit.ClientIp;
import app.bottleuniverse.common.ratelimit.FixedWindowRateLimiter;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UrlPathHelper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Set;

/** 민감 인증 엔드포인트에 대한 Redis 기반 IP Rate Limit 필터. */
public class AuthRateLimitFilter extends OncePerRequestFilter {

    private static final Set<String> PROTECTED_PATHS = Set.of(
            "/v1/auth/email/signup",
            "/v1/auth/email/resend",
            "/v1/auth/email/verify",
            "/v1/auth/email/login",
            "/v1/auth/oauth/google",
            "/v1/auth/oauth/kakao",
            "/v1/auth/oauth/apple",
            "/v1/auth/oauth/complete",
            "/v1/auth/refresh"
    );

    private final AuthRateLimiter rateLimiter;
    private final ObjectMapper objectMapper;

    public AuthRateLimitFilter(AuthRateLimiter rateLimiter, ObjectMapper objectMapper) {
        this.rateLimiter = rateLimiter;
        this.objectMapper = objectMapper;
    }

    private static String canonicalPath(HttpServletRequest request) {
        return UrlPathHelper.defaultInstance.getPathWithinApplication(request);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !"POST".equalsIgnoreCase(request.getMethod())
                || !PROTECTED_PATHS.contains(canonicalPath(request));
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        String bucket = canonicalPath(request).replace('/', '_');
        FixedWindowRateLimiter.Decision decision = rateLimiter.check(bucket, ClientIp.of(request));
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
}
