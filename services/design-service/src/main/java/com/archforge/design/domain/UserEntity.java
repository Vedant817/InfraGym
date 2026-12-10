package com.archforge.design.domain;

import jakarta.persistence.Column;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.Locale;
import java.util.UUID;

/**
 * A registered account.
 *
 * <p>The username is stored twice on purpose: as the author typed it, and lowercased
 * as the unique identity. A single case-insensitive column would either lose the
 * display casing or let "Alice" and "alice" both register; a case-insensitive unique
 * index would do it too, but then every lookup has to remember to lower its argument.
 */
@Entity
@Table(name = "users")
@Getter
@NoArgsConstructor(access = lombok.AccessLevel.PROTECTED)
public class UserEntity {

    public static final String ROLE_USER = "USER";
    public static final String ROLE_ADMIN = "ADMIN";

    @Id
    private UUID id;

    @Column(nullable = false, length = 64)
    private String username;

    @Column(name = "username_key", nullable = false, unique = true, length = 64)
    private String usernameKey;

    @Column(name = "display_name", length = 128)
    private String displayName;

    @Column(name = "password_hash", nullable = false, length = 100)
    private String passwordHash;

    @Column(nullable = false, length = 16)
    private String role = ROLE_USER;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "last_login_at")
    private Instant lastLoginAt;

    /** Free text the user writes about themselves. */
    @Column(columnDefinition = "text")
    private String bio;

    /** [{label, url}] as JSON; read whole, never queried by field. */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(columnDefinition = "jsonb")
    private String links;

    public static UserEntity create(String username, String displayName, String passwordHash,
                                    String role) {
        UserEntity user = new UserEntity();
        user.id = UUID.randomUUID();
        user.username = username;
        user.usernameKey = key(username);
        user.displayName = displayName == null || displayName.isBlank() ? username : displayName.trim();
        user.passwordHash = passwordHash;
        user.role = role == null || role.isBlank() ? ROLE_USER : role;
        user.createdAt = Instant.now();
        return user;
    }

    /** The case-insensitive identity of a username. */
    public static String key(String username) {
        return username == null ? "" : username.trim().toLowerCase(Locale.ROOT);
    }

    public void recordLogin() {
        this.lastLoginAt = Instant.now();
    }

    public void changePassword(String passwordHash) {
        this.passwordHash = passwordHash;
    }

    /** Replaces the public profile fields. Callers validate lengths and URLs. */
    public void updateProfile(String bio, String linksJson) {
        this.bio = bio;
        this.links = linksJson;
    }
}
