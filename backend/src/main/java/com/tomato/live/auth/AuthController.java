package com.tomato.live.auth;

import com.tomato.live.common.ApiException;
import com.tomato.live.common.AppProperties;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/auth")
@Tag(name = "Auth")
public class AuthController {
    private static final Logger log = LoggerFactory.getLogger(AuthController.class);

    private final JdbcClient db;
    private final PasswordEncoder encoder;
    private final JwtService jwt;
    private final AppProperties props;

    public AuthController(JdbcClient db, PasswordEncoder encoder, JwtService jwt, AppProperties props) {
        this.db = db;
        this.encoder = encoder;
        this.jwt = jwt;
        this.props = props;
    }

    public record LoginRequest(@NotBlank String email, @NotBlank String password) {}

    @PostMapping("/login")
    @Operation(summary = "Admin login. Returns a JWT with role ADMIN.")
    public Map<String, Object> login(@Valid @RequestBody LoginRequest req) {
        var row = db.sql("SELECT id, password_hash FROM admins WHERE email = :e")
                .param("e", req.email().trim().toLowerCase())
                .query((rs, n) -> Map.entry(rs.getObject("id", UUID.class), rs.getString("password_hash")))
                .optional()
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "Wrong email or password"));
        if (!encoder.matches(req.password(), row.getValue())) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "Wrong email or password");
        }
        return Map.of("token", jwt.issue(row.getKey(), Role.ADMIN), "role", "ADMIN", "id", row.getKey());
    }

    @GetMapping("/me")
    @Operation(summary = "Who am I (decoded token).")
    public Map<String, Object> me() {
        Principal p = Principal.current();
        return Map.of("id", p.id(), "role", p.role());
    }

    @EventListener(ApplicationReadyEvent.class)
    public void seedAdmin() {
        if (props.jwt().secret().startsWith("dev-only")) {
            log.warn("JWT_SECRET is not set: using the public development secret. Set JWT_SECRET in production.");
        }
        if ("admin12345".equals(props.admin().password())) {
            log.warn("ADMIN_PASSWORD is not set: using the development default. Set ADMIN_PASSWORD in production.");
        }
        String email = props.admin().email().trim().toLowerCase();
        int n = db.sql("INSERT INTO admins(id, email, password_hash) VALUES (:id, :e, :h) ON CONFLICT (email) DO NOTHING")
                .param("id", UUID.randomUUID()).param("e", email).param("h", encoder.encode(props.admin().password()))
                .update();
        if (n > 0) log.info("Seeded admin account {}", email);
    }
}
