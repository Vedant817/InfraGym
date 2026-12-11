package com.archforge.contracts.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * HS256 JSON Web Tokens, shared by the gateway and the services behind it.
 *
 * <p>A token carries who the caller is and what they may do, signed with a secret both
 * sides already hold. That is what lets the gateway authenticate a request once and each
 * service trust the result without a round trip or a shared session store.
 *
 * <p>Hand-rolled rather than pulling a JWT library, deliberately: this is one algorithm
 * with one job, the failure that matters is a signature check that can be skipped, and
 * the implementation below is small enough to read in full. The parser never trusts
 * {@code alg} from the header -- it always verifies HS256 with the configured secret,
 * so the classic "alg: none" and algorithm-confusion attacks have nowhere to land.
 *
 * <p>What this is not: a way to revoke a token before it expires. Tokens are short-lived
 * by configuration, and a credential change is a new sign-in.
 */
public final class JwtCodec {

    /** Minimum secret length, in bytes. Anything shorter is a guessable HMAC key. */
    public static final int MIN_SECRET_LENGTH = 32;

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();
    private static final String ALGORITHM = "HmacSHA256";

    /**
     * The token header, already Base64url-encoded.
     *
     * <p>Every token this class issues carries the same header, so encoding it on each
     * call only repeated work: the benchmark in {@code JwtCodecBenchmarkTest} showed
     * the re-encoding as one of the two allocations that kept issue below the plain
     * reference codec ({@code docs/BENCHMARKS.md} 10). Kept as bytes because the
     * signing input is assembled as bytes -- the MAC hashes bytes, not a String.
     */
    private static final byte[] HEADER =
            ENCODER.encode("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));

    private static final byte DOT = '.';

    private JwtCodec() {
    }

    /**
     * The verified content of a token.
     *
     * <p>{@code subject} is the username, which is what every ownership check in the
     * product is keyed on. {@code role} is {@code USER} or {@code ADMIN}.
     */
    public record Claims(String subject, String role, String displayName,
                         Instant issuedAt, Instant expiresAt) {
    }

    /** A token that is malformed, unsigned, signed with another key, or expired. */
    public static final class InvalidTokenException extends RuntimeException {
        public InvalidTokenException(String message) {
            super(message);
        }
    }

    public static String issue(Claims claims, String secret) {
        requireSecret(secret);
        if (claims == null || claims.subject() == null || claims.subject().isBlank()) {
            throw new IllegalArgumentException("A token needs a subject");
        }
        Instant issuedAt = claims.issuedAt() == null ? Instant.now() : claims.issuedAt();
        Instant expiresAt = claims.expiresAt() == null
                ? issuedAt.plusSeconds(3600) : claims.expiresAt();
        if (!expiresAt.isAfter(issuedAt)) {
            throw new IllegalArgumentException("A token must expire after it is issued");
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("sub", claims.subject());
        payload.put("role", claims.role() == null ? "USER" : claims.role());
        if (claims.displayName() != null) {
            payload.put("name", claims.displayName());
        }
        payload.put("iat", issuedAt.getEpochSecond());
        payload.put("exp", expiresAt.getEpochSecond());

        // The token is assembled as bytes end to end: Jackson writes the payload as
        // bytes, Base64url consumes and produces bytes, and the MAC hashes bytes. A
        // String in between only forced a decode/re-encode of the same data, which is
        // the second allocation the benchmark attributed to issue.
        byte[] body = ENCODER.encode(writeBytes(payload));
        byte[] signingInput = concat(HEADER, DOT, body);
        byte[] signature = ENCODER.encode(sign(signingInput, secret));
        // signingInput already is header "." body, so appending "." signature
        // completes the token without rebuilding the prefix.
        byte[] token = Arrays.copyOf(signingInput, signingInput.length + 1 + signature.length);
        token[signingInput.length] = DOT;
        System.arraycopy(signature, 0, token, signingInput.length + 1, signature.length);
        return new String(token, StandardCharsets.US_ASCII);
    }

    /**
     * Checks the signature and the expiry, and returns the claims.
     *
     * @throws InvalidTokenException for anything that is not a live, correctly signed token
     */
    public static Claims verify(String token, String secret) {
        requireSecret(secret);
        if (token == null || token.isBlank()) {
            throw new InvalidTokenException("No token");
        }
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3) {
            throw new InvalidTokenException("A token has three dot-separated parts");
        }
        byte[] expected = sign(parts[0], parts[1], secret);
        byte[] actual;
        try {
            actual = DECODER.decode(parts[2]);
        } catch (IllegalArgumentException e) {
            throw new InvalidTokenException("The signature is not base64url");
        }
        // Constant-time: a comparison that stops at the first wrong byte leaks enough
        // of a valid signature to forge one.
        if (!MessageDigest.isEqual(expected, actual)) {
            throw new InvalidTokenException("The signature does not match");
        }
        JsonNode payload;
        try {
            payload = MAPPER.readTree(DECODER.decode(parts[1]));
        } catch (Exception e) {
            throw new InvalidTokenException("The payload is not JSON");
        }
        String subject = text(payload, "sub");
        if (subject == null || subject.isBlank()) {
            throw new InvalidTokenException("The token has no subject");
        }
        long expires = payload.path("exp").asLong(0);
        if (expires <= 0) {
            throw new InvalidTokenException("The token has no expiry");
        }
        Instant expiresAt = Instant.ofEpochSecond(expires);
        // A few seconds of skew: two hosts' clocks disagree, and a token that just
        // expired is not the interesting failure.
        if (expiresAt.isBefore(Instant.now().minusSeconds(30))) {
            throw new InvalidTokenException("The token has expired");
        }
        return new Claims(subject, text(payload, "role"), text(payload, "name"),
                Instant.ofEpochSecond(payload.path("iat").asLong(0)), expiresAt);
    }

    private static byte[] sign(byte[] input, String secret) {
        try {
            Mac mac = mac(secret);
            return mac.doFinal(input);
        } catch (Exception e) {
            throw new IllegalStateException("HS256 is not available in this JVM", e);
        }
    }

    /**
     * Verifies over the two received segments without joining them first.
     *
     * <p>HMAC hashes the concatenation of what is fed to it, so header, dot and payload
     * in order are byte-identical to hashing {@code header + "." + payload} -- but this
     * skips building that joined String (and its byte array) on every verify.
     */
    private static byte[] sign(String first, String second, String secret) {
        try {
            Mac mac = mac(secret);
            mac.update(first.getBytes(StandardCharsets.UTF_8));
            mac.update(DOT);
            mac.update(second.getBytes(StandardCharsets.UTF_8));
            return mac.doFinal();
        } catch (Exception e) {
            throw new IllegalStateException("HS256 is not available in this JVM", e);
        }
    }

    private static Mac mac(String secret) throws Exception {
        Mac mac = Mac.getInstance(ALGORITHM);
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), ALGORITHM));
        return mac;
    }

    private static void requireSecret(String secret) {
        if (secret == null || secret.length() < MIN_SECRET_LENGTH) {
            throw new IllegalArgumentException("archforge.auth.secret must be at least "
                    + MIN_SECRET_LENGTH + " characters; it is the whole security of every token");
        }
    }

    /** Joins {@code prefix}, one separator byte and {@code suffix} into one array. */
    private static byte[] concat(byte[] prefix, byte separator, byte[] suffix) {
        byte[] joined = Arrays.copyOf(prefix, prefix.length + 1 + suffix.length);
        joined[prefix.length] = separator;
        System.arraycopy(suffix, 0, joined, prefix.length + 1, suffix.length);
        return joined;
    }

    private static byte[] writeBytes(Object value) {
        try {
            return MAPPER.writeValueAsBytes(value);
        } catch (Exception e) {
            throw new IllegalStateException("Claims could not be serialized", e);
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }
}
