package com.tomato.live.security;

import java.security.Principal;

public record ActorPrincipal(String id, Role role) implements Principal {
    @Override
    public String getName() {
        return id;
    }

    public boolean isAdmin() {
        return role == Role.ADMIN;
    }
}
