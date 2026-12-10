package com.archforge.design.web;

import java.time.Instant;

/** Wire shapes for accounts and sessions. */
public final class AuthDtos {

    private AuthDtos() {
    }

    public record RegisterRequest(String username, String password, String displayName) {
    }

    public record LoginRequest(String username, String password) {
    }

    /** Who the caller is, as the UI shows them. */
    public record UserView(String username, String displayName, String role) {
    }

    /** A signed-in session. The token is a Bearer credential with an expiry. */
    public record SessionResponse(String token, String tokenType, Instant expiresAt,
                                  UserView user) {
    }

    /** One editable profile link. */
    public record LinkView(String label, String url) {
    }

    /** A profile update: both fields replace what is stored. */
    public record UpdateProfileRequest(String bio, java.util.List<LinkView> links) {
    }

    /** The caller's own account including the public profile fields. */
    public record ProfileDetails(String username, String displayName, String role,
                                 String bio, java.util.List<LinkView> links) {
    }
}
