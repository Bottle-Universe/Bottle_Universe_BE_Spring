package app.bottleuniverse.config;

import app.bottleuniverse.auth.repository.UserRepository;
import app.bottleuniverse.auth.security.AuthRateLimitFilter;
import app.bottleuniverse.auth.security.AuthRateLimiter;
import app.bottleuniverse.auth.security.JwtAuthenticationFilter;
import app.bottleuniverse.auth.security.JwtTokenProvider;
import app.bottleuniverse.common.error.ErrorCode;
import app.bottleuniverse.common.error.ErrorResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Stateless JWT + Redis Rate Limit 기반 Spring Security 설정.
 * {@code @WebMvcTest} 슬라이스 테스트에서도 불필요한 JPA/Redis 빈 없이 동작하도록
 * {@link ObjectProvider}로 필터 의존성을 선택 주입한다.
 */
@Configuration
public class SecurityConfig {

    private final CorsProperties corsProperties;
    private final ObjectMapper objectMapper;

    public SecurityConfig(CorsProperties corsProperties, ObjectMapper objectMapper) {
        this.corsProperties = corsProperties;
        this.objectMapper = objectMapper;
    }

    @Bean
    SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            ObjectProvider<JwtTokenProvider> jwtTokenProvider,
            ObjectProvider<UserRepository> userRepository,
            ObjectProvider<AuthRateLimiter> authRateLimiter
    ) throws Exception {
        http
                .csrf(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .cors(cors -> cors.configurationSource(corsConfigurationSource()))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/health", "/actuator/health", "/actuator/health/**",
                                "/actuator/info", "/actuator/prometheus").permitAll()
                        .requestMatchers(HttpMethod.POST,
                                "/v1/auth/email/signup",
                                "/v1/auth/email/resend",
                                "/v1/auth/email/verify",
                                "/v1/auth/email/login",
                                "/v1/auth/oauth/google",
                                "/v1/auth/oauth/kakao",
                                "/v1/auth/oauth/apple",
                                "/v1/auth/oauth/complete",
                                "/v1/auth/refresh",
                                "/v1/auth/logout",
                                "/lookup",
                                "/scan",
                                "/scan_base64").permitAll()
                        .requestMatchers(HttpMethod.GET,
                                "/v1/dogam/countries",
                                "/v1/dogam/countries/*/products",
                                "/v1/products/*",
                                "/v1/products/*/image",
                                "/v1/products/*/reviews",
                                "/v1/products/*/flavor",
                                "/v1/products/*/recommendations").permitAll()
                        // 앱이 쓰지 않는 유료 AI 호출이라 막아 둔다. 다시 열려면 AiUsageLimiter로 횟수부터 제한한다.
                        .requestMatchers("/flavor/**").denyAll()
                        .anyRequest().authenticated()
                )
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint((request, response, authException) ->
                                writeError(response, ErrorCode.MISSING_ACCESS_TOKEN))
                        .accessDeniedHandler((request, response, accessDeniedException) ->
                                writeError(response, ErrorCode.FORBIDDEN))
                );

        AuthRateLimiter rateLimiter = authRateLimiter.getIfAvailable();
        if (rateLimiter != null) {
            http.addFilterBefore(new AuthRateLimitFilter(rateLimiter, objectMapper),
                    UsernamePasswordAuthenticationFilter.class);
        }

        JwtTokenProvider tokenProvider = jwtTokenProvider.getIfAvailable();
        UserRepository users = userRepository.getIfAvailable();
        if (tokenProvider != null && users != null) {
            http.addFilterBefore(new JwtAuthenticationFilter(tokenProvider, users, objectMapper),
                    UsernamePasswordAuthenticationFilter.class);
        }

        return http.build();
    }

    @Bean
    CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration config = new CorsConfiguration();
        config.setAllowedOrigins(corsProperties.allowedOrigins());
        config.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "OPTIONS"));
        config.setAllowedHeaders(List.of("Authorization", "Content-Type"));
        config.setAllowCredentials(false);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", config);
        return source;
    }

    private void writeError(HttpServletResponse response, ErrorCode errorCode) throws java.io.IOException {
        response.setStatus(errorCode.status().value());
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        objectMapper.writeValue(response.getWriter(), ErrorResponse.of(errorCode));
    }
}
