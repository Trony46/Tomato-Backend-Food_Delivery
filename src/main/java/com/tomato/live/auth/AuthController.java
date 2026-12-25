package com.tomato.live.auth;

import com.tomato.live.common.ApiException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/auth")
@Tag(name = "Auth")
public class AuthController {
    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    public record RegisterRequest(
            @Email @NotBlank String email,
            @NotBlank @Size(min = 6, max = 100) String password,
            @NotBlank @Size(min = 1, max = 120) String name,
            @NotBlank String role,
            @DecimalMin("-90.0") @DecimalMax("90.0") Double lat,
            @DecimalMin("-180.0") @DecimalMax("180.0") Double lng,
            @Min(1) @Max(5) Integer capacity
    ) {}

    public record LoginRequest(
            @Email @NotBlank String email,
            @NotBlank String password
    ) {}

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Register a customer, restaurant, or rider account (admin self-registration is blocked)")
    public Map<String, Object> register(@Valid @RequestBody RegisterRequest req) {
        Role role;
        try {
            role = Role.fromString(req.role());
        } catch (IllegalArgumentException ex) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_ROLE", "Role must be CUSTOMER, RESTAURANT, or RIDER");
        }
        if (role == Role.ADMIN) {
            throw new ApiException(HttpStatus.FORBIDDEN, "ADMIN_SIGNUP_DISABLED",
                    "ADMIN accounts cannot be self-registered through the public signup endpoint");
        }
        return authService.register(req.email(), req.password(), req.name(), role, req.lat(), req.lng(), req.capacity());
    }

    @PostMapping("/login")
    @Operation(summary = "Login and receive a JWT access token")
    public Map<String, Object> login(@Valid @RequestBody LoginRequest req) {
        return authService.login(req.email(), req.password());
    }
}
