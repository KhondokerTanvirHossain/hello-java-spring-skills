package com.elioo.flags.api;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Authenticates a service by its static token (§6): {@code Authorization: Bearer <token>}. The
 * token's SHA-256 is compared with every configured token's digest in constant time and with no
 * early exit, so neither the match nor its position shows in the timing. A match authenticates the
 * request with one authority ({@code FLAGS_READ} or {@code FLAGS_REGISTER}); anything else leaves
 * the request anonymous, and the chain's entry point answers 401. The token is never logged.
 */
public final class StaticTokenFilter extends OncePerRequestFilter {

    private static final String BEARER = "Bearer ";
    private static final String PRINCIPAL = "flags-service";

    private final List<byte[]> digests;
    private final SimpleGrantedAuthority authority;

    public StaticTokenFilter(List<String> tokens, String authority) {
        this.digests = tokens.stream().map(StaticTokenFilter::digest).toList();
        this.authority = new SimpleGrantedAuthority(authority);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String header = request.getHeader("Authorization");
        if (header != null && header.startsWith(BEARER) && matches(header.substring(BEARER.length()))) {
            SecurityContextHolder.getContext()
                    .setAuthentication(UsernamePasswordAuthenticationToken.authenticated(PRINCIPAL, null, List.of(authority)));
        }
        chain.doFilter(request, response);
    }

    private boolean matches(String presented) {
        byte[] candidate = digest(presented);
        boolean found = false;
        for (byte[] known : digests) {
            found |= MessageDigest.isEqual(candidate, known);
        }
        return found;
    }

    private static byte[] digest(String token) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is part of every Java runtime", e);
        }
    }
}
