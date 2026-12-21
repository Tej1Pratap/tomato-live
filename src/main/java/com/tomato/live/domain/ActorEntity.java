package com.tomato.live.domain;

import com.tomato.live.security.Role;
import jakarta.persistence.*;

import java.time.Instant;

@Entity
@Table(name = "actors", indexes = {
        @Index(name = "idx_actors_email", columnList = "email", unique = true),
        @Index(name = "idx_actors_role", columnList = "role")
})
public class ActorEntity {
    @Id
    @Column(length = 64)
    private String id;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private Role role;

    @Column(nullable = false, length = 120)
    private String name;

    @Column(unique = true, length = 180)
    private String email;

    @Column(name = "password_hash", length = 120)
    private String passwordHash;

    @Column(name = "default_lat")
    private Double defaultLat;

    @Column(name = "default_lng")
    private Double defaultLng;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    public ActorEntity() {
    }

    public ActorEntity(String id, Role role, String name, String email, String passwordHash,
                       Double defaultLat, Double defaultLng, Instant createdAt) {
        this.id = id;
        this.role = role;
        this.name = name;
        this.email = email;
        this.passwordHash = passwordHash;
        this.defaultLat = defaultLat;
        this.defaultLng = defaultLng;
        this.createdAt = createdAt;
    }

    public String getId() { return id; }
    public Role getRole() { return role; }
    public String getName() { return name; }
    public String getEmail() { return email; }
    public String getPasswordHash() { return passwordHash; }
    public Double getDefaultLat() { return defaultLat; }
    public Double getDefaultLng() { return defaultLng; }
    public Instant getCreatedAt() { return createdAt; }
}
