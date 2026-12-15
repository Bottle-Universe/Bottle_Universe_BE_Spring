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
 */
@Component
public class JwtTokenProvider {

    private static final String CLAIM_TYPE = "type";
    private static final String ACCESS_TYPE = "access";

    private final AuthProperties authProperties;

    public JwtTokenProvider(AuthProperties authProperties) {
        this.authProperties = authProperties;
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
                .signWith(signingKey(), Jwts.SIG.HS256)
                .compact();
        return new IssuedAccessToken(token, expiresInSeconds);
    }

    public String decodeAccessUserId(String token) {
        try {
            Claims claims = Jwts.parser()
                    .verifyWith(signingKey())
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

    private SecretKey signingKey() {
        byte[] rawBytes = authProperties.getJwtSecret().getBytes(StandardCharsets.UTF_8);
        return Keys.hmacShaKeyFor(rawBytes);
    }
}
