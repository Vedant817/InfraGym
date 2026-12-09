package com.archforge.design.service;

import com.archforge.contracts.auth.JwtCodec;
import com.archforge.design.domain.UserEntity;
import com.archforge.design.repository.UserRepository;
import com.archforge.design.web.AuthDtos;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Registration and sign-in.
 *
 * <p>Three properties matter more than the code:
 *
 * <ul>
 *   <li>No user enumeration. A wrong password and an unknown username produce the
 *       same 401 with the same message, and an unknown username still costs one
 *       BCrypt comparison so the two do not differ by timing either.</li>
 *   <li>Passwords are BCrypt, never logged, never echoed, and required to be long
 *       rather than merely complicated.</li>
 *   <li>The token is the session. It carries the username and role so downstream
 *       services do not consult the user table on every request, and it expires
 *       because there is no revocation list.</li>
 * </ul>
 */
@Service
public class AuthService {

    /** 3-32 characters, starting with a letter or digit. */
    static final Pattern USERNAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{2,31}");
    static final int MIN_PASSWORD = 10;
    static final int MAX_PASSWORD = 200;

    /**
     * A BCrypt hash of a value nobody can supply, compared against when the username is
     * unknown so the response time does not reveal whether the account exists. Generated
     * once so it is always a well-formed hash -- a malformed constant would be rejected
     * without hashing and reintroduce exactly the timing difference it exists to hide.
     */
    private static final String DUMMY_HASH =
            new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder()
                    .encode(java.util.UUID.randomUUID().toString());

    private final UserRepository users;
    private final PasswordEncoder passwordEncoder;
    private final String secret;
    private final Duration tokenTtl;
    private final Set<String> adminUsers;

    public AuthService(UserRepository users, PasswordEncoder passwordEncoder,
                       @Value("${archforge.auth.secret:}") String secret,
                       @Value("${archforge.auth.token-ttl:12h}") Duration tokenTtl,
                       @Value("${archforge.auth.admin-users:}") String adminUsers) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.secret = secret;
        this.tokenTtl = tokenTtl;
        this.adminUsers = new LinkedHashSet<>(Arrays.stream(adminUsers.split(","))
                .map(value -> value.trim().toLowerCase(Locale.ROOT))
                .filter(value -> !value.isEmpty())
                .toList());
    }

    @Transactional
    public AuthDtos.SessionResponse register(AuthDtos.RegisterRequest request) {
        requireConfigured();
        String username = request == null || request.username() == null ? "" : request.username().trim();
        String password = request == null || request.password() == null ? "" : request.password();
        if (!USERNAME.matcher(username).matches()) {
            throw badRequest("Username must be 3-32 characters: letters, digits, '_' or '-', "
                    + "starting with a letter or digit");
        }
        if (password.length() < MIN_PASSWORD || password.length() > MAX_PASSWORD) {
            throw badRequest("Password must be between " + MIN_PASSWORD + " and "
                    + MAX_PASSWORD + " characters");
        }
        String displayName = request.displayName() == null ? null : request.displayName().trim();
        if (displayName != null && displayName.length() > 128) {
            throw badRequest("Display name is at most 128 characters");
        }
        if (users.existsByUsernameKey(UserEntity.key(username))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "That username is taken");
        }
        UserEntity user;
        try {
            user = users.saveAndFlush(UserEntity.create(username, displayName,
                    passwordEncoder.encode(password), UserEntity.ROLE_USER));
        } catch (DataIntegrityViolationException e) {
            // Lost the race between the check and the insert; the unique index is the
            // authority and the answer is the same.
            throw new ResponseStatusException(HttpStatus.CONFLICT, "That username is taken");
        }
        return session(user);
    }

    @Transactional
    public AuthDtos.SessionResponse login(AuthDtos.LoginRequest request) {
        requireConfigured();
        String username = request == null || request.username() == null ? "" : request.username().trim();
        String password = request == null || request.password() == null ? "" : request.password();
        UserEntity user = users.findByUsernameKey(UserEntity.key(username)).orElse(null);
        if (user == null) {
            passwordEncoder.matches(password, DUMMY_HASH);
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,
                    "Invalid username or password");
        }
        if (!passwordEncoder.matches(password, user.getPasswordHash())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,
                    "Invalid username or password");
        }
        user.recordLogin();
        users.save(user);
        return session(user);
    }

    private AuthDtos.SessionResponse session(UserEntity user) {
        Instant now = Instant.now();
        Instant expiresAt = now.plus(tokenTtl);
        String role = adminUsers.contains(user.getUsernameKey())
                ? UserEntity.ROLE_ADMIN : user.getRole();
        String token = JwtCodec.issue(new JwtCodec.Claims(user.getUsername(), role,
                user.getDisplayName(), now, expiresAt), secret);
        return new AuthDtos.SessionResponse(token, "Bearer", expiresAt,
                new AuthDtos.UserView(user.getUsername(), user.getDisplayName(), role));
    }

    /** Reads a caller's own account from their authenticated name. */
    @Transactional(readOnly = true)
    public AuthDtos.UserView profile(String username, String role) {
        UserEntity user = users.findByUsernameKey(UserEntity.key(username)).orElse(null);
        if (user == null) {
            // A Basic credential need not be a registered account.
            return new AuthDtos.UserView(username, username, role);
        }
        return new AuthDtos.UserView(user.getUsername(), user.getDisplayName(), role);
    }

    private void requireConfigured() {
        if (secret == null || secret.length() < JwtCodec.MIN_SECRET_LENGTH) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Account sign-in is not configured: archforge.auth.secret is missing or too short");
        }
    }

    private static ResponseStatusException badRequest(String reason) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, reason);
    }
}
