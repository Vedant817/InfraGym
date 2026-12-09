package com.archforge.design.config;

import com.archforge.contracts.auth.JwtCodec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** The servlet-side token filter: it authenticates a good token and never a bad one. */
class JwtAuthenticationFilterTest {

    private static final String SECRET = "a-test-secret-that-is-long-enough-for-hs256";

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private void run(JwtAuthenticationFilter filter, String header) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/problems");
        if (header != null) {
            request.addHeader("Authorization", header);
        }
        filter.doFilter(request, new MockHttpServletResponse(), new MockFilterChain());
    }

    @Test
    void aValidBearerTokenBecomesAnAuthenticationWithItsRole() throws Exception {
        String token = JwtCodec.issue(new JwtCodec.Claims("solver", "ADMIN", null,
                Instant.now(), Instant.now().plusSeconds(600)), SECRET);

        run(new JwtAuthenticationFilter(SECRET), "Bearer " + token);

        var authentication = SecurityContextHolder.getContext().getAuthentication();
        assertThat(authentication).isNotNull();
        assertThat(authentication.getName()).isEqualTo("solver");
        assertThat(authentication.getAuthorities())
                .extracting(Object::toString).containsExactly("ROLE_ADMIN");
    }

    @Test
    void theSchemeIsCaseInsensitive() throws Exception {
        String token = JwtCodec.issue(new JwtCodec.Claims("solver", "USER", null,
                Instant.now(), Instant.now().plusSeconds(600)), SECRET);

        run(new JwtAuthenticationFilter(SECRET), "bearer " + token);

        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNotNull();
    }

    @Test
    void anInvalidOrForeignTokenLeavesTheRequestUnauthenticated() throws Exception {
        String token = JwtCodec.issue(new JwtCodec.Claims("solver", "USER", null,
                Instant.now(), Instant.now().plusSeconds(600)), SECRET);

        run(new JwtAuthenticationFilter(SECRET), "Bearer " + token + "tampered");
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();

        run(new JwtAuthenticationFilter(SECRET), "Bearer nonsense");
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    @Test
    void withoutAConfiguredSecretNothingIsAuthenticated() throws Exception {
        String token = JwtCodec.issue(new JwtCodec.Claims("solver", "USER", null,
                Instant.now(), Instant.now().plusSeconds(600)), SECRET);

        run(new JwtAuthenticationFilter(""), "Bearer " + token);

        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }
}
