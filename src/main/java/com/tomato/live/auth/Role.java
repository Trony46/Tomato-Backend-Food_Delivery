package com.tomato.live.auth;

public enum Role {
    CUSTOMER,
    RESTAURANT,
    RIDER,
    ADMIN;

    public static Role fromString(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Role is required");
        }
        return Role.valueOf(value.trim().toUpperCase());
    }
}
