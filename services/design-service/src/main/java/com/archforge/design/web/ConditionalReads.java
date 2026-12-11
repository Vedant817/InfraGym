package com.archforge.design.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Conditional GET for the polled reads.
 *
 * <p>The run page asks for the same representation every two seconds while a run is in
 * progress, and for most of those asks nothing has changed. Without a validator every
 * poll transfers the whole body again; with one, an unchanged poll is a 304 with no body
 * at all.
 *
 * <p>The validator is a <b>strong</b> ETag: the SHA-256 of the representation's own JSON
 * bytes, quoted. It is derived from the exact body this caller is about to receive rather
 * than from a hand-picked set of columns, so it cannot go stale when a field is added to
 * a DTO -- a version list is a second description of the representation and drifts from
 * the first the moment somebody forgets to extend it. Hashing costs one extra
 * serialisation, which is small next to the database reads that produced the body and
 * zero next to the bytes it saves.
 *
 * <p><b>It is never a cross-user validator.</b> The body is built after the ownership
 * check has already resolved the caller's own row, and the comparison happens against
 * that body; a 304 only ever says "the representation <em>you</em> are authorised to read
 * has not changed". Two users whose bodies happen to be identical may share a tag, which
 * is harmless -- neither can reach the other's 304 path without first passing the same
 * authorisation the 200 path requires.
 */
final class ConditionalReads {

    /**
     * Revalidate every time, but let a private client keep the representation.
     *
     * <p>{@code no-cache} rather than {@code no-store}: the body may be kept, it just may
     * not be reused without asking. A shared cache must not keep an owner-scoped body, so
     * it is {@code private}.
     */
    private static final CacheControl REVALIDATE =
            CacheControl.noCache().cachePrivate();

    private ConditionalReads() {
    }

    /**
     * The response for a read, with its validator and a 304 when the caller already has it.
     *
     * @param body         the fully built representation, after authorisation
     * @param ifNoneMatch  the caller's {@code If-None-Match}, or null when it sent none
     * @param objectMapper the same mapper that will serialise the response, so the tag is
     *                     computed over exactly the bytes the client would have received
     */
    static <T> ResponseEntity<T> ok(T body, String ifNoneMatch, ObjectMapper objectMapper) {
        String etag = etag(body, objectMapper);
        if (matches(ifNoneMatch, etag)) {
            // No body, by definition: the client's copy is the current representation.
            return ResponseEntity.status(HttpStatus.NOT_MODIFIED)
                    .eTag(etag).cacheControl(REVALIDATE).build();
        }
        return ResponseEntity.ok().eTag(etag).cacheControl(REVALIDATE).body(body);
    }

    private static String etag(Object body, ObjectMapper objectMapper) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(objectMapper.writeValueAsBytes(body));
            return "\"" + HexFormat.of().formatHex(digest) + "\"";
        } catch (NoSuchAlgorithmException | com.fasterxml.jackson.core.JsonProcessingException e) {
            // SHA-256 is mandatory on every JVM and the mapper just serialised this DTO
            // for the response; either failure means the process is broken, not the request.
            throw new IllegalStateException(
                    "A response body could not be fingerprinted for its ETag", e);
        }
    }

    /**
     * Whether an {@code If-None-Match} header matches, using the weak comparison RFC 9110
     * requires for this header.
     *
     * <p>So {@code W/"x"} matches {@code "x"}: the client is asking whether its copy is
     * still current, and a weak tag answers that question as well as a strong one. The
     * tags this class produces are always strong; only the client's side may be weak.
     * {@code *} matches any existing representation, and a comma-separated list matches
     * if any member does.
     */
    static boolean matches(String ifNoneMatch, String etag) {
        if (ifNoneMatch == null || ifNoneMatch.isBlank()) {
            return false;
        }
        for (String candidate : ifNoneMatch.split(",")) {
            String tag = candidate.trim();
            if (tag.equals("*")) {
                return true;
            }
            if (tag.startsWith("W/")) {
                tag = tag.substring(2);
            }
            if (tag.equals(etag)) {
                return true;
            }
        }
        return false;
    }
}
