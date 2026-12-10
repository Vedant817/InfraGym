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
 * <p>Four properties matter more than the code:
 *
 * <ul>
 *   <li>Public registration can never mint an administrator. The role comes from the
 *       stored account, and the only trusted path that stores ADMIN is the
 *       environment-driven bootstrap -- a username listed as an administrator is
 *       <em>reserved</em>, so nobody can claim it by registering it.</li>
 *   <li>No identity can be shared between Basic service accounts and registered
 *       users: the configured Basic usernames are reserved too, or a registrant
 *       could inherit the ownership identity of a service account.</li>
 *   <li>No user enumeration. A wrong password and an unknown username produce the
 *       same 401, and an unknown username still costs one BCrypt comparison.</li>
 *   <li>Passwords are BCrypt, never logged, never echoed, and required to be long
 *       rather than merely complicated. The token is the session: signed, expiring,
 *       and carrying the username and role so downstream services need no lookup.</li>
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

    /** For the links column; no constructor wiring for one small use. */
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    private final UserRepository users;
    private final PasswordEncoder passwordEncoder;
    private final LoginThrottle throttle;
    private final String secret;
    private final Duration tokenTtl;
    private final Set<String> reservedUsernames;

    public AuthService(UserRepository users, PasswordEncoder passwordEncoder,
                       LoginThrottle throttle,
                       @Value("${archforge.auth.secret:}") String secret,
                       @Value("${archforge.auth.token-ttl:12h}") Duration tokenTtl,
                       @Value("${archforge.auth.reserved-users:}") String reservedUsers,
                       @Value("${archforge.auth.bootstrap-admin-user:}") String bootstrapAdmin,
                       @Value("${archforge.security.user:}") String basicUser,
                       @Value("${archforge.security.admin-user:}") String basicAdmin) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.throttle = throttle;
        this.secret = secret;
        this.tokenTtl = tokenTtl;
        this.reservedUsernames = new LinkedHashSet<>();
        for (String source : Arrays.asList(reservedUsers, bootstrapAdmin, basicUser, basicAdmin)) {
            if (source == null) {
                continue;
            }
            for (String name : source.split(",")) {
                String key = UserEntity.key(name);
                if (!key.isEmpty()) {
                    reservedUsernames.add(key);
                }
            }
        }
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
        String key = UserEntity.key(username);
        if (reservedUsernames.contains(key)) {
            // Same answer as taken, and deliberately so: saying "that is the administrator"
            // would confirm which name to attack.
            throw new ResponseStatusException(HttpStatus.CONFLICT, "That username is taken");
        }
        if (users.existsByUsernameKey(key)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "That username is taken");
        }
        UserEntity user;
        try {
            // Always USER. Reviewer access is provisioned, never claimed.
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
        String key = UserEntity.key(username);
        boolean locked = throttle.isLocked(key);
        UserEntity user = users.findByUsernameKey(key).orElse(null);
        if (user == null) {
            passwordEncoder.matches(password, DUMMY_HASH);
            throttle.recordFailure(key);
            throw locked ? tooMany() : unauthorized();
        }
        if (!passwordEncoder.matches(password, user.getPasswordHash())) {
            throttle.recordFailure(key);
            throw locked ? tooMany() : unauthorized();
        }
        // A correct password is always accepted and clears the count: a lockout an
        // attacker can trigger must not be able to shut the owner out.
        throttle.recordSuccess(key);
        user.recordLogin();
        users.save(user);
        return session(user);
    }

    private AuthDtos.SessionResponse session(UserEntity user) {
        Instant now = Instant.now();
        Instant expiresAt = now.plus(tokenTtl);
        String token = JwtCodec.issue(new JwtCodec.Claims(user.getUsername(), user.getRole(),
                user.getDisplayName(), now, expiresAt), secret);
        return new AuthDtos.SessionResponse(token, "Bearer", expiresAt,
                new AuthDtos.UserView(user.getUsername(), user.getDisplayName(), user.getRole()));
    }

    /**
     * Replaces the caller's bio and links.
     *
     * Both fields are user data rendered on a page, so both are bounded, and a link
     * must be http(s): a scheme like javascript: stored here would be a script
     * injection the day someone renders it as an anchor.
     */
    @Transactional
    public AuthDtos.UserView updateProfile(String username, AuthDtos.UpdateProfileRequest request) {
        UserEntity user = users.findByUsernameKey(UserEntity.key(username))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No such account"));
        String bio = request == null || request.bio() == null ? null : request.bio().trim();
        if (bio != null && bio.length() > 5000) {
            throw badRequest("A bio is at most 5000 characters");
        }
        java.util.List<AuthDtos.LinkView> links = request == null || request.links() == null
                ? java.util.List.of() : request.links();
        if (links.size() > 10) {
            throw badRequest("At most 10 links");
        }
        for (AuthDtos.LinkView link : links) {
            if (link == null || link.url() == null || link.url().length() > 2000
                    || !(link.url().startsWith("https://") || link.url().startsWith("http://"))) {
                throw badRequest("Each link needs an http(s) URL of at most 2000 characters");
            }
            if (link.label() != null && link.label().length() > 50) {
                throw badRequest("A link label is at most 50 characters");
            }
        }
        String json;
        try {
            json = JSON.writeValueAsString(links);
        } catch (Exception e) {
            throw badRequest("Links could not be stored");
        }
        user.updateProfile(bio, json);
        users.save(user);
        return new AuthDtos.UserView(user.getUsername(), user.getDisplayName(), user.getRole());
    }

    /** Reads a caller's own account from their authenticated name. */
    @Transactional(readOnly = true)
    public AuthDtos.ProfileDetails profile(String username, String role) {
        UserEntity user = users.findByUsernameKey(UserEntity.key(username)).orElse(null);
        if (user == null) {
            // A Basic credential need not be a registered account.
            return new AuthDtos.ProfileDetails(username, username, role, null, java.util.List.of());
        }
        return new AuthDtos.ProfileDetails(user.getUsername(), user.getDisplayName(), role,
                user.getBio(), readLinks(user.getLinks()));
    }

    /** Stored links JSON back to the wire shape; an unreadable entry is no links. */
    private static java.util.List<AuthDtos.LinkView> readLinks(String json) {
        if (json == null || json.isBlank()) {
            return java.util.List.of();
        }
        try {
            return java.util.List.of(JSON.readValue(json, AuthDtos.LinkView[].class));
        } catch (Exception e) {
            return java.util.List.of();
        }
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

    private static ResponseStatusException unauthorized() {
        return new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid username or password");
    }

    private static ResponseStatusException tooMany() {
        return new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                "Too many failed sign-in attempts for this account. Try again later.");
    }
}
