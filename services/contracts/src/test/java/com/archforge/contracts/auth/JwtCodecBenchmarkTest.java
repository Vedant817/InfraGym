package com.archforge.contracts.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * HS256 issue/verify throughput of {@link JwtCodec} against a plain Mac + Base64 codec.
 *
 * <h2>Why this exists</h2>
 * The research matrix ({@code docs/FEATURE_RESEARCH.md} 7.1) kept the JWT codec at
 * EVALUATE: the hand-rolled implementation is small and algorithm-pinned, but a vetted
 * library (Nimbus JOSE + JWT, the one Spring Security uses) would bring key rotation,
 * claim validation and future algorithms. Its criterion is a throughput one -- prefer the
 * library if it is within ~10% -- so the question is decided by numbers, not by taste.
 *
 * <h2>The Nimbus comparison is pending</h2>
 * {@code com.nimbusds:nimbus-jose-jwt} is not on any module's classpath in this repository
 * (no pom declares an OAuth2/JOSE starter, and the dependency tree for
 * {@code services/contracts} and {@code services/api-gateway} contains no
 * {@code com.nimbusds} artifact) and it is not in the local Maven repository, so it cannot
 * be resolved offline here. This test therefore benchmarks the closest local stand-in: a
 * straightforward reference implementation of the same HS256 contract written below with
 * {@link Mac} and {@link Base64}. It is not Nimbus -- it has no JWK set, no claim registry,
 * no header parsing -- but it is a fair floor for "what a plain implementation costs" and
 * it is enough to decide whether JwtCodec's own code is leaving throughput on the table.
 * The Nimbus row stays open until the dependency is available.
 *
 * <h2>What is measured</h2>
 * {@link #WARMUP} unmeasured calls per implementation, then {@link #ROUNDS} paired rounds
 * of {@link #ITERATIONS} measured calls each. A round times one implementation and then
 * the other, alternating which goes first, and the ratio is computed from the summed time
 * of every round: this is a shared machine where an unpaired wall-clock run of the same
 * code swung 217k-416k verify ops/s between invocations, and pairing cancels the drift
 * that causes it. Time is this thread's CPU time, not wall time (see
 * {@link #timedNanos}) -- with wall time even eleven paired rounds still swung the verify
 * ratio 0.89-1.03, wider than the 10% the decision turns on; with CPU time repeated runs
 * agree to a couple of percent. Summing every round, not taking the best, so one GC pause
 * cannot flatter the result. The same claims and the same token are used on both sides:
 * the reference is checked to produce a byte-identical token and to verify JwtCodec's,
 * so the two loops do the same work on the same input rather than measuring different
 * jobs.
 *
 * <h2>What the reference does</h2>
 * Exactly the contract JwtCodec implements -- Jackson payload write/read, Base64url
 * without padding, HmacSHA256, constant-time signature compare, the 30-second expiry
 * skew -- with none of JwtCodec's defensive layers (secret-length gate, claim validation,
 * named exceptions). It was written with the two obvious wins already applied (constant
 * header encoded once, Jackson's bytes handed straight to the encoder), which is what
 * made it the yardstick that exposed them; after the codec adopted both, the remaining
 * difference is the safety checks, branches on a two-microsecond operation.
 *
 * <h2>What the benchmark found</h2>
 * Before the optimization, four runs gave issue ratios 0.82 / 0.86 / 0.87 / 0.98 and
 * verify ratios 0.96 / 0.89 / 0.94 / 0.91 -- within roughly +/-10% of the reference,
 * never clearly faster, so the strict rule (keep when JwtCodec is at least 0.9x the
 * reference on both operations) was not reliably met on issue (median ~0.87); verify
 * sat at the boundary (~0.92). The gap matched two avoidable allocations in
 * {@code issue}: the constant header re-encoded every call, and Jackson's payload
 * bytes turned into a String only to be re-encoded. Both are now gone. Six runs after
 * the change gave issue ratios 0.89 / 0.91 / 0.92 / 0.92 / 0.98 / 1.01 (median 0.92)
 * and verify ratios 0.88 / 0.90 / 0.93 / 0.96 / 0.98 / 0.99 (median 0.95): individual
 * runs still straddle the line, but both medians clear it. {@code docs/BENCHMARKS.md}
 * 10 records the tables and the KEEP decision.
 */
class JwtCodecBenchmarkTest {

    private static final String SECRET = "a-test-secret-that-is-long-enough-for-hs256";

    /** Long enough for C2 to have compiled the hot path before anything is timed. */
    private static final int WARMUP = 20_000;

    /** Per implementation per round: 11 rounds is 1.1 million timed calls per operation. */
    private static final int ITERATIONS = 100_000;

    /**
     * Paired rounds, summed before the ratio is taken.
     *
     * <p>Eleven because the CPU clock ticks in ~15.6 ms steps: one 100 000-call round
     * spans only about ten ticks, so its own ratio snaps to values like 0.833 or 1.000,
     * while the sum over eleven rounds has sub-percent resolution. The first rounds also
     * cover the JIT's remaining compilation, which the sum dilutes rather than lets a
     * lucky median pick.
     */
    private static final int ROUNDS = 11;

    /**
     * One claim set, anchored to now so the token stays unexpired however long the suite
     * runs, shared by both implementations so they serialize identical payload bytes.
     */
    private static final JwtCodec.Claims CLAIMS = new JwtCodec.Claims(
            "solver", "USER", "Solver", Instant.now(), Instant.now().plusSeconds(3600));

    /**
     * Consumes every result so the JIT cannot delete the loop bodies as dead code.
     * Written from the measured loop only; never read for a decision.
     */
    private static long sink;

    /** CPU-time source for {@link #timedNanos}; the JVM has supported it on every platform since Java 10. */
    private static final ThreadMXBean THREADS = ManagementFactory.getThreadMXBean();

    @Test
    @DisplayName("issue/verify ops of JwtCodec against a plain HS256 Mac + Base64 reference")
    void codecThroughputAgainstTheReference() {
        String token = JwtCodec.issue(CLAIMS, SECRET);

        // --- the two implementations agree before anything is timed --------------
        assertThat(ReferenceHs256.issue(CLAIMS, SECRET))
                .as("the reference must produce exactly the token JwtCodec produces")
                .isEqualTo(token);
        assertThat(ReferenceHs256.verify(token, SECRET))
                .as("and read back exactly the claims JwtCodec reads")
                .isEqualTo(JwtCodec.verify(token, SECRET));
        // Flip a signature bit in the decoded bytes, not the last base64 character:
        // the final character only carries four significant bits, so A -> B can decode
        // to the same signature and the "tampered" token would still be valid.
        String[] parts = token.split("\\.");
        byte[] signature = Base64.getUrlDecoder().decode(parts[2]);
        signature[0] ^= 0x01;
        String tampered = parts[0] + "." + parts[1] + "."
                + Base64.getUrlEncoder().withoutPadding().encodeToString(signature);
        for (String bad : new String[]{tampered, expiredToken()}) {
            assertThatThrownBy(() -> JwtCodec.verify(bad, SECRET))
                    .isInstanceOf(JwtCodec.InvalidTokenException.class);
            assertThatThrownBy(() -> ReferenceHs256.verify(bad, SECRET))
                    .isInstanceOf(JwtCodec.InvalidTokenException.class);
        }

        // --- timing ---------------------------------------------------------------
        Comparison issue = paired(
                () -> sink += JwtCodec.issue(CLAIMS, SECRET).length(),
                () -> sink += ReferenceHs256.issue(CLAIMS, SECRET).length());
        Comparison verify = paired(
                () -> sink += JwtCodec.verify(token, SECRET).subject().length(),
                () -> sink += ReferenceHs256.verify(token, SECRET).subject().length());

        printTable(issue, verify);

        // The matrix's rule, stated as arithmetic: the codec is kept when it is not more
        // than 10% behind the plain implementation on either operation (or faster).
        boolean keep = issue.ratio() >= 0.9 && verify.ratio() >= 0.9;
        System.out.printf(Locale.ROOT, " decision: %s%n",
                keep ? "KEEP (within 10% of the reference, or faster)"
                     : "REPLACE PROPOSAL (reference is >10% faster) -- see docs/BENCHMARKS.md");
        System.out.printf(Locale.ROOT, " (result sink %d; Nimbus comparison pending)%n", sink);

        // A regression floor, not the 10% decision: absolute ops/s move with the machine,
        // so asserting the exact ratio here would fail for reasons unrelated to the code.
        // Half the reference is a real collapse (an accidental O(n^2), a lost JIT warmup),
        // and the printed decision above is what the research matrix records.
        assertThat(issue.codecOps()).isGreaterThan(issue.referenceOps() * 0.5);
        assertThat(verify.codecOps()).isGreaterThan(verify.referenceOps() * 0.5);
    }

    private static String expiredToken() {
        Instant past = Instant.now().minusSeconds(3600);
        return JwtCodec.issue(new JwtCodec.Claims("solver", "USER", null, past, past.plusSeconds(60)), SECRET);
    }

    /**
     * One operation's paired outcome: aggregate ops/s each, and their ratio.
     *
     * <p>Aggregated over all rounds rather than the median of per-round ratios: CPU
     * time on this platform advances in ~15.6 ms ticks, so a single 100 000-call round
     * (about 160 ms) has only ~5% resolution and its ratio snaps to values like 0.833
     * or 1.000. Summing eleven rounds puts the quantization error below 1%.
     */
    private record Comparison(double codecOps, double referenceOps, double ratio) {
    }

    /**
     * Times {@code codec} and {@code reference} in the same round, alternating order,
     * then sums each implementation's time across every round.
     *
     * <p>Pairing is the point: the two measurements of a round see the same machine
     * state, so their ratio is stable even when the absolute rate is not. Each timed
     * loop is wrapped by one clock read pair rather than per call, so the clock is
     * 1/100 000 of the measurement instead of inside it -- and that clock is CPU time,
     * not wall time, because competing processes on this box cost more than the 10%
     * the decision turns on.
     */
    private static Comparison paired(Runnable codec, Runnable reference) {
        for (int i = 0; i < WARMUP; i++) {
            codec.run();
            reference.run();
        }
        long codecNanos = 0;
        long referenceNanos = 0;
        for (int round = 0; round < ROUNDS; round++) {
            if (round % 2 == 0) {
                codecNanos += timedNanos(codec);
                referenceNanos += timedNanos(reference);
            } else {
                referenceNanos += timedNanos(reference);
                codecNanos += timedNanos(codec);
            }
        }
        long measured = (long) ROUNDS * ITERATIONS;
        return new Comparison(measured / (codecNanos / 1_000_000_000.0),
                measured / (referenceNanos / 1_000_000_000.0),
                (double) referenceNanos / codecNanos);
    }

    /**
     * This thread's CPU time for one measured loop, in nanoseconds.
     *
     * <p>On this shared development box wall time moved 20-30% between identical runs
     * (the same verify loop measured 217k and 416k ops/s), which is wider than the 10%
     * the decision turns on -- the machine, not the code, was the variable. CPU time
     * charges only cycles this thread spent running the codec, so a competing build or
     * browser cannot decide the research entry. It still includes cache misses and
     * frequency scaling, which is honest: those are the codec's cost.
     */
    private static long timedNanos(Runnable operation) {
        long start = THREADS.getCurrentThreadCpuTime();
        for (int i = 0; i < ITERATIONS; i++) {
            operation.run();
        }
        return THREADS.getCurrentThreadCpuTime() - start;
    }

    private static void printTable(Comparison issue, Comparison verify) {
        System.out.printf(Locale.ROOT,
                "%n HS256 token codec: %d warmup + %d paired rounds x %d measured per operation%n",
                WARMUP, ROUNDS, ITERATIONS);
        System.out.printf(Locale.ROOT, " %-22s %12s %10s %12s %10s%n",
                "implementation", "issue ops/s", "us/op", "verify ops/s", "us/op");
        printRow("JwtCodec (hand-rolled)", issue.codecOps(), verify.codecOps());
        printRow("Mac + Base64 reference", issue.referenceOps(), verify.referenceOps());
        System.out.printf(Locale.ROOT, " %-22s %12.3f %10s %12.3f %10s%n",
                "ratio codec/reference", issue.ratio(), "x", verify.ratio(), "x");
    }

    private static void printRow(String name, double issueOps, double verifyOps) {
        System.out.printf(Locale.ROOT, " %-22s %12.0f %10.3f %12.0f %10.3f%n",
                name, issueOps, 1_000_000 / issueOps, verifyOps, 1_000_000 / verifyOps);
    }

    // ------------------------------------------------------------- the reference

    /**
     * The same HS256 token contract written the obvious way: Jackson for the payload,
     * Base64url, one {@link Mac} per call.
     *
     * <p>Deliberately not a copy of JwtCodec's structure -- it is a yardstick, so it keeps
     * only what the format requires and drops the defensive checks whose cost is the
     * thing being measured. It throws the same exception type so the equivalence checks
     * above can compare rejection behaviour as well as accepted claims.
     */
    private static final class ReferenceHs256 {

        private static final ObjectMapper MAPPER = new ObjectMapper();
        private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
        private static final Base64.Decoder DECODER = Base64.getUrlDecoder();
        private static final String ALGORITHM = "HmacSHA256";
        private static final String HEADER =
                ENCODER.encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));

        static String issue(JwtCodec.Claims claims, String secret) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("sub", claims.subject());
            payload.put("role", claims.role() == null ? "USER" : claims.role());
            if (claims.displayName() != null) {
                payload.put("name", claims.displayName());
            }
            payload.put("iat", claims.issuedAt().getEpochSecond());
            payload.put("exp", claims.expiresAt().getEpochSecond());
            try {
                String body = ENCODER.encodeToString(MAPPER.writeValueAsBytes(payload));
                String signingInput = HEADER + "." + body;
                return signingInput + "." + ENCODER.encodeToString(hmac(signingInput, secret));
            } catch (Exception e) {
                throw new IllegalStateException("Claims could not be serialized", e);
            }
        }

        static JwtCodec.Claims verify(String token, String secret) {
            String[] parts = token.split("\\.", -1);
            if (parts.length != 3) {
                throw new JwtCodec.InvalidTokenException("A token has three dot-separated parts");
            }
            if (!MessageDigest.isEqual(hmac(parts[0] + "." + parts[1], secret), DECODER.decode(parts[2]))) {
                throw new JwtCodec.InvalidTokenException("The signature does not match");
            }
            JsonNode payload;
            try {
                payload = MAPPER.readTree(DECODER.decode(parts[1]));
            } catch (Exception e) {
                throw new JwtCodec.InvalidTokenException("The payload is not JSON");
            }
            long expires = payload.path("exp").asLong(0);
            if (expires <= 0 || Instant.ofEpochSecond(expires).isBefore(Instant.now().minusSeconds(30))) {
                throw new JwtCodec.InvalidTokenException("The token has expired");
            }
            return new JwtCodec.Claims(text(payload, "sub"), text(payload, "role"),
                    text(payload, "name"), Instant.ofEpochSecond(payload.path("iat").asLong(0)),
                    Instant.ofEpochSecond(expires));
        }

        private static byte[] hmac(String input, String secret) {
            try {
                Mac mac = Mac.getInstance(ALGORITHM);
                mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), ALGORITHM));
                return mac.doFinal(input.getBytes(StandardCharsets.UTF_8));
            } catch (Exception e) {
                throw new IllegalStateException("HS256 is not available in this JVM", e);
            }
        }

        private static String text(JsonNode node, String field) {
            JsonNode value = node.get(field);
            return value == null || value.isNull() ? null : value.asText();
        }
    }
}
