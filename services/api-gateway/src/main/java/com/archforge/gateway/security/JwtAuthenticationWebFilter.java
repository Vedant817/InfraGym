package com.archforge.gateway.security;

import com.archforge.contracts.auth.JwtCodec;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * Turns a {@code Bearer} token into an authenticated exchange before authorization runs.
 *
 * <p>Written as a WebFilter ahead of the security chain rather than as a
 * {@code ServerHttpSecurity} converter because the gateway also accepts Basic credentials
 * for service accounts, and the two schemes have to coexist: this filter only claims the
 * request when the header is a Bearer token, and everything else is left exactly as it was
 * for Basic.
 *
 * <p>The authentication is placed in the Reactor context, which is where Spring Security's
 * reactive context filter reads it. Setting a thread-local here would look correct and
 * authenticate nothing, because a reactive request is not one thread.
 */
@Slf4j
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class JwtAuthenticationWebFilter implements WebFilter {

    private static final String PREFIX = "Bearer ";

    private final String secret;

    public JwtAuthenticationWebFilter(@Value("${archforge.auth.secret:}") String secret) {
        this.secret = secret;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String header = exchange.getRequest().getHeaders().getFirst("Authorization");
        if (header == null || !header.regionMatches(true, 0, PREFIX, 0, PREFIX.length())
                || secret == null || secret.length() < JwtCodec.MIN_SECRET_LENGTH) {
            return chain.filter(exchange);
        }
        try {
            JwtCodec.Claims claims = JwtCodec.verify(header.substring(PREFIX.length()).trim(),
                    secret);
            String role = claims.role() == null ? "USER" : claims.role();
            var authentication = new UsernamePasswordAuthenticationToken(
                    claims.subject(), header, List.of(new SimpleGrantedAuthority("ROLE_" + role)));
            SecurityContext context = new SecurityContextImpl(authentication);
            return chain.filter(exchange)
                    .contextWrite(org.springframework.security.core.context
                            .ReactiveSecurityContextHolder.withSecurityContext(Mono.just(context)));
        } catch (JwtCodec.InvalidTokenException e) {
            // Left unauthenticated: the security chain then answers with its ordinary 401.
            log.debug("Rejected bearer token: {}", e.getMessage());
            return chain.filter(exchange);
        }
    }
}
