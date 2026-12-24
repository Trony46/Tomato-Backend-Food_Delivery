package com.tomato.live.auth;

import com.tomato.live.config.AppProperties;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.UUID;

@Service
public class JwtService {
    private final SecretKey secretKey;
    private final int expiryHours;

    public JwtService(AppProperties props) {
        String raw = props.jwtSecret();
        if (raw == null || raw.length() < 32) {
            // Pad short dev secrets deterministically so HS256 always has >= 256 bits
            raw = (raw == null ? "tomato" : raw) + "-padding-to-ensure-256-bit-hs256-secret-key!";
        }
        this.secretKey = Keys.hmacShaKeyFor(raw.getBytes(StandardCharsets.UTF_8));
        this.expiryHours = props.jwtExpiryHours() > 0 ? props.jwtExpiryHours() : 24;
    }

    public String issueToken(UUID userId, Role role, String name) {
        Instant now = Instant.now();
        return Jwts.builder()
                .subject(userId.toString())
                .claim("role", role.name())
                .claim("name", name)
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plus(expiryHours, ChronoUnit.HOURS)))
                .signWith(secretKey)
                .compact();
    }

    public CurrentUser parseToken(String token) {
        Claims claims = Jwts.parser()
                .verifyWith(secretKey)
                .build()
                .parseSignedClaims(token)
                .getPayload();
        UUID id = UUID.fromString(claims.getSubject());
        Role role = Role.fromString(claims.get("role", String.class));
        String name = claims.get("name", String.class);
        return new CurrentUser(id, role, name != null ? name : "");
    }
}
