package app.bottleuniverse.auth.security;

import app.bottleuniverse.auth.config.AuthProperties;
import app.bottleuniverse.common.error.ApiException;
import app.bottleuniverse.common.error.ErrorCode;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;

/**
 * PyJWT(HS256, Raw UTF-8 secret bytes)와 100% 상호 호환되는 Access Token 발급·검증기.
 * 기동 시점에 UTF-8 바이트 길이(>= 32)를 검증하고 {@link SecretKey}를 1회 캐싱한다.
 */
@Component
public class JwtTokenProvider {

    private static final String CLAIM_TYPE = "type";
    private static final String ACCESS_TYPE = "access";

    private final AuthProperties authProperties;
    private final SecretKey cachedSigningKey;

    public JwtTokenProvider(AuthProperties authProperties) {
        this.authProperties = authProperties;
        byte[] rawBytes = authProperties.getJwtSecret().getBytes(StandardCharsets.UTF_8);
        if (rawBytes.length < 32) {
            throw new IllegalStateException("JWT_SECRET must be at least 32 UTF-8 bytes");
        }
        this.cachedSigningKey = Keys.hmacShaKeyFor(rawBytes);
    }

    public record IssuedAccessToken(String token, int expiresInSeconds) {
    }

    public IssuedAccessToken issueAccessToken(String userId) {
        int expiresInSeconds = authProperties.getAccessTokenMinutes() * 60;
        Instant now = Instant.now();
        String token = Jwts.builder()
                .subject(userId)
                .claim(CLAIM_TYPE, ACCESS_TYPE)
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plusSeconds(expiresInSeconds)))
                .signWith(cachedSigningKey, Jwts.SIG.HS256)
                .compact();
        return new IssuedAccessToken(token, expiresInSeconds);
    }

    public String decodeAccessUserId(String token) {
        try {
            Claims claims = Jwts.parser()
                    .verifyWith(cachedSigningKey)
                    .build()
                    .parseSignedClaims(token)
                    .getPayload();
            String type = claims.get(CLAIM_TYPE, String.class);
            String subject = claims.getSubject();
            if (!ACCESS_TYPE.equals(type) || subject == null || subject.isBlank()) {
                throw new ApiException(ErrorCode.INVALID_ACCESS_TOKEN);
            }
            return subject;
        } catch (JwtException | IllegalArgumentException ex) {
            throw new ApiException(ErrorCode.INVALID_ACCESS_TOKEN);
        }
    }
}
