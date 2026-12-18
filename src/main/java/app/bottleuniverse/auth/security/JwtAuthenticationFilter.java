package app.bottleuniverse.auth.security;

import app.bottleuniverse.auth.entity.User;
import app.bottleuniverse.auth.repository.UserRepository;
import app.bottleuniverse.common.error.ApiException;
import app.bottleuniverse.common.error.ErrorCode;
import app.bottleuniverse.common.error.ErrorResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

/**
 * Required / Optional Auth 계약을 엄격히 분리하는 Bearer JWT 인증 필터.
 *
 * <ul>
 *   <li>Authorization 헤더 없음 → 익명 통과 (보호 경로는 EntryPoint가 401 {@code missing_access_token}, Optional 경로는 익명 진입)</li>
 *   <li>Authorization 헤더 존재 + 형식 오류/만료/위조/미존재 회원 → Optional 경로라도 즉시 401 {@code invalid_access_token}</li>
 *   <li>비활성 회원({@code is_active = false}) → 즉시 403 {@code user_unavailable}</li>
 * </ul>
 */
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private static final String BEARER_PREFIX = "Bearer ";

    private static final Set<String> SKIP_EXACT_PATHS = Set.of(
            "/health",
            "/v1/auth/refresh",
            "/v1/auth/logout",
            "/lookup",
            "/flavor/vectorize",
            "/flavor/position"
    );

    private static final Set<String> SKIP_PREFIXES = Set.of(
            "/actuator/",
            "/v1/auth/email/",
            "/v1/auth/oauth/"
    );

    private static final AntPathMatcher PATH_MATCHER = new AntPathMatcher();

    private final JwtTokenProvider jwtTokenProvider;
    private final UserRepository userRepository;
    private final ObjectMapper objectMapper;

    public JwtAuthenticationFilter(
            JwtTokenProvider jwtTokenProvider,
            UserRepository userRepository,
            ObjectMapper objectMapper
    ) {
        this.jwtTokenProvider = jwtTokenProvider;
        this.userRepository = userRepository;
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String uri = request.getRequestURI();
        if (SKIP_EXACT_PATHS.contains(uri)) {
            return true;
        }
        if (HttpMethod.GET.matches(request.getMethod())
                && (PATH_MATCHER.match("/v1/products/*/image", uri)
                || PATH_MATCHER.match("/v1/products/*/reviews", uri)
                || PATH_MATCHER.match("/v1/products/*/flavor", uri)
                || PATH_MATCHER.match("/v1/products/*/recommendations", uri))) {
            return true;
        }
        for (String prefix : SKIP_PREFIXES) {
            if (uri.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (header == null || header.isBlank()) {
            filterChain.doFilter(request, response);
            return;
        }
        if (!header.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
            writeError(response, ErrorCode.INVALID_ACCESS_TOKEN);
            return;
        }
        String rawToken = header.substring(BEARER_PREFIX.length()).trim();
        if (rawToken.isEmpty()) {
            writeError(response, ErrorCode.INVALID_ACCESS_TOKEN);
            return;
        }

        String userId;
        try {
            userId = jwtTokenProvider.decodeAccessUserId(rawToken);
        } catch (ApiException ex) {
            writeError(response, ex.errorCode());
            return;
        }

        User user = userRepository.findById(userId).orElse(null);
        if (user == null) {
            writeError(response, ErrorCode.INVALID_ACCESS_TOKEN);
            return;
        }
        if (!user.isActive()) {
            writeError(response, ErrorCode.USER_UNAVAILABLE);
            return;
        }

        AuthenticatedUser principal = AuthenticatedUser.from(user);
        UsernamePasswordAuthenticationToken auth = new UsernamePasswordAuthenticationToken(
                principal,
                null,
                List.of(new SimpleGrantedAuthority("ROLE_USER"))
        );
        SecurityContextHolder.getContext().setAuthentication(auth);
        filterChain.doFilter(request, response);
    }

    private void writeError(HttpServletResponse response, ErrorCode errorCode) throws IOException {
        SecurityContextHolder.clearContext();
        response.setStatus(errorCode.status().value());
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        objectMapper.writeValue(response.getWriter(), ErrorResponse.of(errorCode));
    }
}
