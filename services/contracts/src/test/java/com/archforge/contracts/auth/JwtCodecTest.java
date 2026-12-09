package com.archforge.contracts.auth;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The token format's contract: signed, expiring, and nothing else is trusted. */
class JwtCodecTest {

    private static final String SECRET = "a-test-secret-that-is-long-enough-for-hs256";

    private static JwtCodec.Claims claims(Instant issued, Instant expires) {
        return new JwtCodec.Claims("solver", "USER", "Solver", issued, expires);
    }

    @Test
    void aTokenRoundTripsItsClaims() {
        Instant now = Instant.now();
        String token = JwtCodec.issue(claims(now, now.plusSeconds(600)), SECRET);

        JwtCodec.Claims verified = JwtCodec.verify(token, SECRET);

        assertThat(verified.subject()).isEqualTo("solver");
        assertThat(verified.role()).isEqualTo("USER");
        assertThat(verified.displayName()).isEqualTo("Solver");
        assertThat(verified.expiresAt()).isEqualTo(now.plusSeconds(600).truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
    }

    @Test
    void anExpiredTokenIsRejected() {
        Instant past = Instant.now().minusSeconds(3600);
        String token = JwtCodec.issue(claims(past, past.plusSeconds(60)), SECRET);

        assertThatThrownBy(() -> JwtCodec.verify(token, SECRET))
                .isInstanceOf(JwtCodec.InvalidTokenException.class)
                .hasMessageContaining("expired");
    }

    @Test
    void aTamperedPayloadIsRejected() {
        String token = JwtCodec.issue(claims(Instant.now(), Instant.now().plusSeconds(600)), SECRET);
        String[] parts = token.split("\\.");
        String forgedPayload = Base64.getUrlEncoder().withoutPadding().encodeToString(
                "{\"sub\":\"admin\",\"role\":\"ADMIN\",\"exp\":9999999999}".getBytes());

        assertThatThrownBy(() -> JwtCodec.verify(parts[0] + "." + forgedPayload + "." + parts[2], SECRET))
                .isInstanceOf(JwtCodec.InvalidTokenException.class)
                .hasMessageContaining("signature");
    }

    @Test
    void aTokenSignedWithAnotherSecretIsRejected() {
        String token = JwtCodec.issue(claims(Instant.now(), Instant.now().plusSeconds(600)), SECRET);

        assertThatThrownBy(() -> JwtCodec.verify(token, "another-secret-that-is-also-long-enough"))
                .isInstanceOf(JwtCodec.InvalidTokenException.class);
    }

    @Test
    void unsignedAndMalformedTokensAreRejected() {
        for (String token : new String[]{"", "abc", "a.b", "a.b.c",
                "eyJhbGciOiJub25lIn0.eyJzdWIiOiJhZG1pbiJ9."}) {
            assertThatThrownBy(() -> JwtCodec.verify(token, SECRET))
                    .isInstanceOf(JwtCodec.InvalidTokenException.class);
        }
    }

    @Test
    void aShortSecretIsRefusedRatherThanUsed() {
        assertThatThrownBy(() -> JwtCodec.issue(claims(Instant.now(), Instant.now().plusSeconds(60)), "short"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at least");
        assertThatThrownBy(() -> JwtCodec.verify("a.b.c", "short"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aTokenMustExpireAfterItIsIssued() {
        Instant now = Instant.now();
        assertThatThrownBy(() -> JwtCodec.issue(claims(now, now.minusSeconds(1)), SECRET))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
