package com.tomato.live.web;

import com.tomato.live.security.ActorPrincipal;
import com.tomato.live.service.AuthService;
import com.tomato.live.web.dto.Dtos;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/auth")
@Tag(name = "Auth", description = "JWT registration, login, and identity endpoints")
public class AuthController {
    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    @PostMapping("/register")
    @Operation(summary = "Register a new actor (customer, restaurant, rider, or admin)")
    public ResponseEntity<Dtos.AuthResponse> register(@Valid @RequestBody Dtos.RegisterRequest req) {
        return ResponseEntity.status(HttpStatus.CREATED).body(authService.register(req));
    }

    @PostMapping("/login")
    @Operation(summary = "Authenticate and obtain a JWT")
    public Dtos.AuthResponse login(@Valid @RequestBody Dtos.LoginRequest req) {
        return authService.login(req);
    }

    @GetMapping("/me")
    @Operation(summary = "Inspect authenticated actor identity and role")
    public Map<String, Object> me(@AuthenticationPrincipal ActorPrincipal principal) {
        return Map.of("id", principal.id(), "role", principal.role().lower());
    }
}
