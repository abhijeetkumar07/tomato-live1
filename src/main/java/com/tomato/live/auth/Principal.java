package com.tomato.live.auth;

import com.tomato.live.common.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.Arrays;
import java.util.UUID;

/** The authenticated actor taken from the JWT. */
public record Principal(UUID id, Role role) {

    public static Principal current() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof Principal p) return p;
        throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Authentication required");
    }

    public static Principal currentOrNull() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return (auth != null && auth.getPrincipal() instanceof Principal p) ? p : null;
    }

    public Principal require(Role... allowed) {
        if (Arrays.asList(allowed).contains(role)) return this;
        throw ApiException.forbidden("Role " + role + " cannot do this");
    }

    public boolean is(Role r) { return role == r; }

    public boolean isAdmin() { return role == Role.ADMIN; }

    /** Riders may only act on their own /api/riders/{id}/** resources (admins may act for anyone). */
    public void requireSelfRider(UUID riderId) {
        if (isAdmin()) return;
        require(Role.RIDER);
        if (!id.equals(riderId)) throw ApiException.forbidden("A rider can only act as themselves");
    }
}
