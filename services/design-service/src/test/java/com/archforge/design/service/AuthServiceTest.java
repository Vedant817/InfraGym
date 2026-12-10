package com.archforge.design.service;

import com.archforge.contracts.auth.JwtCodec;
import com.archforge.design.domain.UserEntity;
import com.archforge.design.repository.UserRepository;
import com.archforge.design.web.AuthDtos;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What registration and sign-in must never do: store the password, mint a reviewer
 * from a public registration, let a registrant inherit a service account's identity,
 * reveal which half of a credential was wrong, or let an attacker lock an owner out.
 */
class AuthServiceTest {

    private static final String SECRET = "a-test-secret-that-is-long-enough-for-hs256";

    private UserRepository users;
    private PasswordEncoder encoder;
    private LoginThrottle throttle;
    private AuthService auth;

    @BeforeEach
    void setup() {
        users = mock(UserRepository.class);
        // Real BCrypt at the cheapest legal strength: the tests check the hash, not its cost.
        encoder = new BCryptPasswordEncoder(4);
        throttle = mock(LoginThrottle.class);
        when(throttle.isLocked(anyString())).thenReturn(false);
        auth = new AuthService(users, encoder, throttle, SECRET, Duration.ofHours(12),
                "reviewer", "root", "designer", "operator");
        when(users.saveAndFlush(any(UserEntity.class))).thenAnswer(call -> call.getArgument(0));
        when(users.save(any(UserEntity.class))).thenAnswer(call -> call.getArgument(0));
    }

    @Test
    void registrationStoresABcryptHashAndIssuesAVerifiableToken() {
        when(users.existsByUsernameKey("solver")).thenReturn(false);

        AuthDtos.SessionResponse session = auth.register(
                new AuthDtos.RegisterRequest("Solver", "a-long-enough-password", "A Solver"));

        assertThat(session.tokenType()).isEqualTo("Bearer");
        JwtCodec.Claims claims = JwtCodec.verify(session.token(), SECRET);
        assertThat(claims.subject()).isEqualTo("Solver");
        assertThat(claims.role()).isEqualTo("USER");
        assertThat(session.user().displayName()).isEqualTo("A Solver");
    }

    @Test
    void aStoredHashNeverContainsThePassword() {
        when(users.existsByUsernameKey("solver")).thenReturn(false);
        String password = "a-long-enough-password";

        auth.register(new AuthDtos.RegisterRequest("solver", password, null));

        var captor = org.mockito.ArgumentCaptor.forClass(UserEntity.class);
        verify(users).saveAndFlush(captor.capture());
        assertThat(captor.getValue().getPasswordHash()).doesNotContain(password);
        assertThat(encoder.matches(password, captor.getValue().getPasswordHash())).isTrue();
    }

    @Test
    void usernamesAreUniqueCaseInsensitively() {
        when(users.existsByUsernameKey("solver")).thenReturn(true);

        assertThatThrownBy(() -> auth.register(
                new AuthDtos.RegisterRequest("SoLvEr", "a-long-enough-password", null)))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("taken");
    }

    /**
     * Property: no spelling of a reserved identity can be registered.
     *
     * Reserved means a Basic service account or the bootstrap administrator. If any
     * casing or surrounding whitespace slipped through, a registrant would share an
     * ownership identity with a service account. Generated spellings, not one example.
     */
    @Test
    void reservedIdentitiesCannotBeClaimedByRegistration() {
        java.util.Random random = new java.util.Random(3);
        String[] reserved = {"reviewer", "root", "designer", "operator"};
        for (int i = 0; i < 40; i++) {
            String base = reserved[random.nextInt(reserved.length)];
            StringBuilder spelling = new StringBuilder();
            for (char c : base.toCharArray()) {
                spelling.append(random.nextBoolean() ? Character.toUpperCase(c) : c);
            }
            if (random.nextBoolean()) spelling.insert(0, " ");
            String attempt = spelling.toString();
            assertThatThrownBy(() -> auth.register(
                    new AuthDtos.RegisterRequest(attempt, "a-long-enough-password", null)))
                    .as(attempt)
                    .isInstanceOf(ResponseStatusException.class)
                    .extracting(error -> ((ResponseStatusException) error).getStatusCode())
                    .isEqualTo(HttpStatus.CONFLICT);
        }
        verify(users, never()).saveAndFlush(any(UserEntity.class));
    }

    @Test
    void invalidUsernamesAndShortPasswordsAreRefused() {
        for (var request : new AuthDtos.RegisterRequest[]{
                new AuthDtos.RegisterRequest("ab", "a-long-enough-password", null),
                new AuthDtos.RegisterRequest("has space", "a-long-enough-password", null),
                new AuthDtos.RegisterRequest("solver", "short", null)}) {
            assertThatThrownBy(() -> auth.register(request))
                    .isInstanceOf(ResponseStatusException.class);
        }
    }

    @Test
    void anUnknownUserAndAWrongPasswordAreIndistinguishable() {
        when(users.findByUsernameKey("ghost")).thenReturn(Optional.empty());
        UserEntity existing = UserEntity.create("solver", null, encoder.encode("right-password"), "USER");
        when(users.findByUsernameKey("solver")).thenReturn(Optional.of(existing));

        for (AuthDtos.LoginRequest request : new AuthDtos.LoginRequest[]{
                new AuthDtos.LoginRequest("ghost", "whatever-password"),
                new AuthDtos.LoginRequest("solver", "wrong-password")}) {
            assertThatThrownBy(() -> auth.login(request))
                    .isInstanceOf(ResponseStatusException.class)
                    .hasMessageContaining("Invalid username or password");
        }
        verify(throttle, org.mockito.Mockito.times(2)).recordFailure(anyString());
    }

    @Test
    void aCorrectLoginRecordsTheLoginClearsFailuresAndKeepsTheStoredRole() {
        UserEntity reviewer = UserEntity.create("Reviewer", "Reviewer",
                encoder.encode("right-password"), UserEntity.ROLE_ADMIN);
        when(users.findByUsernameKey("reviewer")).thenReturn(Optional.of(reviewer));

        AuthDtos.SessionResponse session = auth.login(
                new AuthDtos.LoginRequest("Reviewer", "right-password"));

        assertThat(reviewer.getLastLoginAt()).isNotNull();
        verify(throttle).recordSuccess("reviewer");
        assertThat(JwtCodec.verify(session.token(), SECRET).role()).isEqualTo("ADMIN");
    }

    @Test
    void aLockedAccountWithTheRightPasswordStillSignsIn() {
        UserEntity existing = UserEntity.create("solver", null, encoder.encode("right-password"), "USER");
        when(users.findByUsernameKey("solver")).thenReturn(Optional.of(existing));
        when(throttle.isLocked("solver")).thenReturn(true);

        assertThat(auth.login(new AuthDtos.LoginRequest("solver", "right-password")).token())
                .isNotBlank();
        verify(throttle).recordSuccess("solver");
    }

    @Test
    void aLockedAccountWithAWrongPasswordGets429() {
        UserEntity existing = UserEntity.create("solver", null, encoder.encode("right-password"), "USER");
        when(users.findByUsernameKey("solver")).thenReturn(Optional.of(existing));
        when(throttle.isLocked("solver")).thenReturn(true);

        assertThatThrownBy(() -> auth.login(new AuthDtos.LoginRequest("solver", "wrong-password")))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(error -> ((ResponseStatusException) error).getStatusCode())
                .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    }

    @Test
    void aMissingSecretRefusesRatherThanIssuingAForgedToken() {
        AuthService unconfigured = new AuthService(users, encoder, throttle, "",
                Duration.ofHours(1), "", "", "", "");

        assertThatThrownBy(() -> unconfigured.register(
                new AuthDtos.RegisterRequest("solver", "a-long-enough-password", null)))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("not configured");
    }

    @Test
    void aProfileUpdateValidatesAndStores() {
        UserEntity user = UserEntity.create("solver", null, encoder.encode("right-password"), "USER");
        when(users.findByUsernameKey("solver")).thenReturn(Optional.of(user));

        auth.updateProfile("solver", new AuthDtos.UpdateProfileRequest("I design systems",
                java.util.List.of(new AuthDtos.LinkView("site", "https://example.com"))));

        assertThat(user.getBio()).isEqualTo("I design systems");
        assertThat(user.getLinks()).contains("https://example.com");
        assertThatThrownBy(() -> auth.updateProfile("solver",
                new AuthDtos.UpdateProfileRequest("x".repeat(5001), java.util.List.of())))
                .isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> auth.updateProfile("solver", new AuthDtos.UpdateProfileRequest(
                null, java.util.List.of(new AuthDtos.LinkView("bad", "javascript:alert(1)")))))
                .isInstanceOf(ResponseStatusException.class);
    }
}
