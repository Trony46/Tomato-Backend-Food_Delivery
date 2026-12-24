package com.tomato.live.auth;

import java.util.UUID;

public record CurrentUser(UUID id, Role role, String name) {
    public boolean isAdmin() {
        return role == Role.ADMIN;
    }
}
