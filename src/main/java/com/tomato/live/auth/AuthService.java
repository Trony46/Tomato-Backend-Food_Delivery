package com.tomato.live.auth;

import com.tomato.live.common.ApiException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;
import java.util.UUID;

@Service
public class AuthService {
    private final JdbcTemplate jdbc;
    private final PasswordEncoder encoder;
    private final JwtService jwtService;

    public AuthService(JdbcTemplate jdbc, PasswordEncoder encoder, JwtService jwtService) {
        this.jdbc = jdbc;
        this.encoder = encoder;
        this.jwtService = jwtService;
    }

    @Transactional
    public Map<String, Object> register(String email, String password, String name, Role role,
                                        Double lat, Double lng, Integer capacity) {
        UUID id = UUID.randomUUID();
        String hash = encoder.encode(password);
        try {
            jdbc.update("""
                    INSERT INTO users (id, email, password_hash, name, role)
                    VALUES (?, ?, ?, ?, ?)
                    """, id, email.toLowerCase().trim(), hash, name.trim(), role.name());
        } catch (DuplicateKeyException ex) {
            throw new ApiException(HttpStatus.CONFLICT, "EMAIL_EXISTS", "An account with this email already exists");
        }

        if (role == Role.RESTAURANT) {
            double rLat = lat != null ? lat : 12.9716;
            double rLng = lng != null ? lng : 77.5946;
            jdbc.update("""
                    INSERT INTO restaurants (id, name, lat, lng)
                    VALUES (?, ?, ?, ?)
                    """, id, name.trim(), rLat, rLng);
        } else if (role == Role.RIDER) {
            int cap = (capacity != null && capacity >= 1 && capacity <= 5) ? capacity : 2;
            jdbc.update("""
                    INSERT INTO riders (id, name, capacity, is_online)
                    VALUES (?, ?, ?, FALSE)
                    """, id, name.trim(), cap);
        }

        String token = jwtService.issueToken(id, role, name.trim());
        return Map.of("id", id, "email", email.toLowerCase().trim(), "name", name.trim(), "role", role.name(), "token", token);
    }

    public Map<String, Object> login(String email, String password) {
        var rows = jdbc.queryForList("""
                SELECT id, email, password_hash, name, role FROM users WHERE email = ?
                """, email.toLowerCase().trim());
        if (rows.isEmpty()) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "Invalid email or password");
        }
        var row = rows.get(0);
        String hash = (String) row.get("password_hash");
        if (!encoder.matches(password, hash)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "Invalid email or password");
        }
        UUID id = (UUID) row.get("id");
        Role role = Role.fromString((String) row.get("role"));
        String name = (String) row.get("name");
        String token = jwtService.issueToken(id, role, name);
        return Map.of("id", id, "email", row.get("email"), "name", name, "role", role.name(), "token", token);
    }
}
