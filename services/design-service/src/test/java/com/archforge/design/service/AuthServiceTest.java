package com.archforge.design.service;

import com.archforge.contracts.auth.JwtCodec;
import com.archforge.design.domain.UserEntity;
import com.archforge.design.repository.UserRepository;
import com.archforge.design.web.AuthDtos;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What registration and sign-in must never do: store the password, reveal which half of
 * a credential was wrong, or issue a token the gateway would not verify.
 */
class AuthServiceTest {

    private static final String SECRET = "a-test-secret-that-is-long-enough-for-hs256";

    private UserRepository users;
    private PasswordEncoder encoder;
    private AuthService auth;

    @BeforeEach
    void setup() {
        users = mock(UserRepository.class);
        // Real BCrypt at the cheapest legal strength: the tests check the hash, not its cost.
        encoder = new BCryptPasswordEncoder(4);
        auth = new AuthService(users, encoder, SECRET, Duration.ofHours(12), "reviewer");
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
        org.mockito.Mockito.verify(users).saveAndFlush(captor.capture());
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

        assertThatThrownBy(() -> auth.login(new AuthDtos.LoginRequest("ghost", "whatever-password")))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("Invalid username or password");
        assertThatThrownBy(() -> auth.login(new AuthDtos.LoginRequest("solver", "wrong-password")))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("Invalid username or password");
    }

    @Test
    void aCorrectLoginRecordsTheLoginAndIssuesTheRole() {
        UserEntity existing = UserEntity.create("Reviewer", "Reviewer", encoder.encode("right-password"), "USER");
        when(users.findByUsernameKey("reviewer")).thenReturn(Optional.of(existing));

        AuthDtos.SessionResponse session = auth.login(
                new AuthDtos.LoginRequest("Reviewer", "right-password"));

        assertThat(existing.getLastLoginAt()).isNotNull();
        assertThat(JwtCodec.verify(session.token(), SECRET).role()).isEqualTo("ADMIN");
    }

    @Test
    void aMissingSecretRefusesRatherThanIssuingAForgedToken() {
        AuthService unconfigured = new AuthService(users, encoder, "", Duration.ofHours(1), "");

        assertThatThrownBy(() -> unconfigured.register(
                new AuthDtos.RegisterRequest("solver", "a-long-enough-password", null)))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("not configured");
    }
}
