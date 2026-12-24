package com.tomato.live.auth;

import com.tomato.live.common.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

public final class SecurityUtils {
    private SecurityUtils() {}

    public static CurrentUser requireUser() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof CurrentUser user)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Authentication required");
        }
        return user;
    }

    public static CurrentUser requireRole(Role... allowed) {
        CurrentUser user = requireUser();
        for (Role r : allowed) {
            if (user.role() == r) {
                return user;
            }
        }
        throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Role " + user.role() + " is not allowed for this action");
    }
}
