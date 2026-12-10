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

    /**
     * Property: whatever claims go in, the same claims come out of a verified token.
     *
     * This is the invariant every downstream ownership decision rests on -- the subject
     * is the username -- so it is checked over generated values rather than one example.
     */
    @Test
    void everyGeneratedClaimSetRoundTrips() {
        java.util.Random random = new java.util.Random(42);
        for (int i = 0; i < 50; i++) {
            String subject = "user-" + random.nextInt(10_000);
            String role = random.nextBoolean() ? "USER" : "ADMIN";
            Instant issued = Instant.ofEpochSecond(1_800_000_000L + random.nextInt(100_000));
            Instant expires = issued.plusSeconds(60 + random.nextInt(3_600));
            String token = JwtCodec.issue(new JwtCodec.Claims(subject, role, null, issued, expires), SECRET);

            JwtCodec.Claims verified = JwtCodec.verify(token, SECRET);

            assertThat(verified.subject()).isEqualTo(subject);
            assertThat(verified.role()).isEqualTo(role);
            assertThat(verified.expiresAt()).isEqualTo(
                    expires.truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
        }
    }

    /**
     * Property: flipping any single bit of the signature is rejected.
     *
     * This is the invariant that makes the signature mean something. Testing one
     * tampered token would pass even if the comparison stopped after the first byte,
     * so every byte position is exercised.
     */
    @Test
    void everySingleByteTamperOfTheSignatureIsRejected() {
        String token = JwtCodec.issue(claims(Instant.now(), Instant.now().plusSeconds(600)), SECRET);
        String[] parts = token.split("\\.");
        byte[] signature = Base64.getUrlDecoder().decode(parts[2]);

        for (int index = 0; index < signature.length; index++) {
            byte[] tampered = signature.clone();
            tampered[index] ^= 0x01;
            String forged = parts[0] + "." + parts[1] + "."
                    + Base64.getUrlEncoder().withoutPadding().encodeToString(tampered);
            assertThatThrownBy(() -> JwtCodec.verify(forged, SECRET))
                    .as("byte %d", index)
                    .isInstanceOf(JwtCodec.InvalidTokenException.class);
        }
    }

    /**
     * Property: a token is accepted exactly while it is unexpired.
     *
     * The boundary is the invariant, not one example: an expiry check that is
     * off by a unit, or that compares the wrong instant, still passes "an expired
     * token is rejected". The 30 s clock skew is deliberately avoided here.
     */
    @Test
    void aTokenIsAcceptedExactlyWhileItIsUnexpired() {
        Instant now = Instant.now();
        for (int offset : new int[]{-90, -60, 0, 60, 300, 600}) {
            String token = JwtCodec.issue(new JwtCodec.Claims("solver", "USER", null,
                    now.minusSeconds(1000), now.plusSeconds(offset)), SECRET);
            boolean accepted;
            try {
                JwtCodec.verify(token, SECRET);
                accepted = true;
            } catch (JwtCodec.InvalidTokenException e) {
                accepted = false;
            }
            assertThat(accepted).as("expiry offset %d s", offset).isEqualTo(offset >= 0);
        }
    }
}
