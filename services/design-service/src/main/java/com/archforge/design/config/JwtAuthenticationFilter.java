package com.archforge.design.config;

import com.archforge.contracts.auth.JwtCodec;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;

/**
 * Authenticates a {@code Bearer} token before Basic auth gets a chance to run.
 *
 * <p>This is the same token the gateway just verified. Checking it again here is not
 * redundant: a service that trusts a header the edge stripped is one route
 * misconfiguration away from being reachable directly, and the signature check is a
 * few microseconds against BCrypt's hundred milliseconds.
 *
 * <p>An invalid token leaves the request unauthenticated rather than failing here, so
 * the ordinary entry point produces the ordinary 401 with its challenge. Nothing is
 * logged for a bad token beyond a debug line: a rejected credential is not an error the
 * operator can act on, and logging the token would put a credential in the log.
 */
@Slf4j
@Component
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private static final String PREFIX = "Bearer ";

    private final String secret;

    public JwtAuthenticationFilter(@Value("${archforge.auth.secret:}") String secret) {
        this.secret = secret;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String header = request.getHeader("Authorization");
        if (header != null && header.regionMatches(true, 0, PREFIX, 0, PREFIX.length())
                && secret != null && secret.length() >= JwtCodec.MIN_SECRET_LENGTH
                && SecurityContextHolder.getContext().getAuthentication() == null) {
            String token = header.substring(PREFIX.length()).trim();
            try {
                JwtCodec.Claims claims = JwtCodec.verify(token, secret);
                String role = claims.role() == null ? "USER" : claims.role();
                var authentication = new UsernamePasswordAuthenticationToken(
                        claims.subject(), token,
                        List.of(new SimpleGrantedAuthority("ROLE_" + role)));
                authentication.setDetails(
                        new WebAuthenticationDetailsSource().buildDetails(request));
                SecurityContextHolder.getContext().setAuthentication(authentication);
            } catch (JwtCodec.InvalidTokenException e) {
                log.debug("Rejected bearer token: {}", e.getMessage());
            }
        }
        chain.doFilter(request, response);
    }
}
