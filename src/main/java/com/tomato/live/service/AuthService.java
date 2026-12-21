package com.tomato.live.service;

import com.tomato.live.domain.ActorEntity;
import com.tomato.live.domain.RiderEntity;
import com.tomato.live.error.ApiException;
import com.tomato.live.repository.ActorRepository;
import com.tomato.live.repository.RiderRepository;
import com.tomato.live.security.JwtService;
import com.tomato.live.security.Role;
import com.tomato.live.web.dto.Dtos;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Locale;
import java.util.UUID;

@Service
public class AuthService {
    private final ActorRepository actorRepository;
    private final RiderRepository riderRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final LocationStore locationStore;

    public AuthService(ActorRepository actorRepository,
                       RiderRepository riderRepository,
                       PasswordEncoder passwordEncoder,
                       JwtService jwtService,
                       LocationStore locationStore) {
        this.actorRepository = actorRepository;
        this.riderRepository = riderRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.locationStore = locationStore;
    }

    @Transactional
    public Dtos.AuthResponse register(Dtos.RegisterRequest req) {
        String email = req.email().trim().toLowerCase(Locale.ROOT);
        if (actorRepository.existsByEmail(email)) {
            throw new ApiException(HttpStatus.CONFLICT, "EMAIL_EXISTS", "An account with this email already exists");
        }
        Role role;
        try {
            role = Role.fromString(req.role());
        } catch (IllegalArgumentException e) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_ROLE", "Role must be customer, restaurant, rider, or admin");
        }

        String prefix = switch (role) {
            case CUSTOMER -> "cust_";
            case RESTAURANT -> "rest_";
            case RIDER -> "rider_";
            case ADMIN -> "admin_";
        };
        String id = prefix + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        Double lat = req.location() != null ? req.location().lat() : 12.9716;
        Double lng = req.location() != null ? req.location().lng() : 77.5946;
        Instant now = Instant.now();

        ActorEntity actor = new ActorEntity(id, role, req.name().trim(), email,
                passwordEncoder.encode(req.password()), lat, lng, now);
        actorRepository.save(actor);

        if (role == Role.RIDER) {
            int capacity = req.capacity() != null ? req.capacity() : 2;
            riderRepository.save(new RiderEntity(id, capacity, false, lat, lng, null));
        }

        String token = jwtService.issueToken(id, role);
        return new Dtos.AuthResponse(token, id, role.lower(), actor.getName(), email);
    }

    @Transactional(readOnly = true)
    public Dtos.AuthResponse login(Dtos.LoginRequest req) {
        String email = req.email().trim().toLowerCase(Locale.ROOT);
        ActorEntity actor = actorRepository.findByEmail(email)
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "Invalid email or password"));
        if (actor.getPasswordHash() == null || !passwordEncoder.matches(req.password(), actor.getPasswordHash())) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "Invalid email or password");
        }
        String token = jwtService.issueToken(actor.getId(), actor.getRole());
        return new Dtos.AuthResponse(token, actor.getId(), actor.getRole().lower(), actor.getName(), email);
    }
}
