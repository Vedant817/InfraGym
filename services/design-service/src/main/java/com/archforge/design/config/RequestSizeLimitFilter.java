package com.archforge.design.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Refuses a request body above a configured size, before it is read.
 *
 * <p>Field-level validation happens after Jackson has parsed the body, which is
 * already too late to protect memory: a 200 MB topology would be allocated before a
 * single length check runs. This checks the declared length first and answers 413.
 *
 * <p>Only a declared Content-Length is checked. A chunked body has no length to
 * check up front and is bounded by the container's connection limits and the
 * gateway in front of this service; reading and counting it here would mean
 * buffering the very thing the limit exists to avoid.
 */
@Component
public class RequestSizeLimitFilter extends OncePerRequestFilter {

    private final long maxBytes;

    public RequestSizeLimitFilter(
            @Value("${archforge.http.max-request-bytes:8388608}") long maxBytes) {
        this.maxBytes = maxBytes;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        if (request.getContentLengthLong() > maxBytes) {
            response.setStatus(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
            response.setContentType("application/problem+json");
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.getWriter().write("{\"type\":\"about:blank\",\"title\":\"Request body too large\","
                    + "\"status\":413,\"detail\":\"The request body is larger than " + maxBytes
                    + " bytes.\"}");
            return;
        }
        chain.doFilter(request, response);
    }
}
