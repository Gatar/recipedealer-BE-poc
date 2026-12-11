package com.gatar.recipedealer.auth;

import java.io.IOException;
import java.util.List;

import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Authenticates {@code Authorization: Bearer rd_...} by looking up the token hash. Requests without a valid
 * token stay anonymous and are rejected by the authorization rules with 401 ({@code device_revoked} for the token of a
 * revoked device, see {@link SecurityConfig}).
 */
public class BearerTokenFilter extends OncePerRequestFilter {

    private static final String BEARER = "Bearer ";
    /** Request attribute: the token belongs to a revoked device, a removed person or a deleted household (the reason). */
    static final String REVOKED = "rd.deviceRevoked";
    /** Request attribute: the token's device is paused, its household deleted ({@link DeviceTokenService.Paused}). */
    public static final String PAUSED = "rd.devicePaused";
    private static final List<SimpleGrantedAuthority> AUTHORITIES = List.of(new SimpleGrantedAuthority("ROLE_DEVICE"));

    private final DeviceTokenService tokens;

    public BearerTokenFilter(DeviceTokenService tokens) {
        this.tokens = tokens;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (header != null && header.regionMatches(true, 0, BEARER, 0, BEARER.length())) {
            switch (tokens.authenticate(header.substring(BEARER.length()).strip())) {
                case DeviceTokenService.Valid valid -> {
                    var context = SecurityContextHolder.createEmptyContext();
                    context.setAuthentication(
                            UsernamePasswordAuthenticationToken.authenticated(valid.principal(), null, AUTHORITIES));
                    SecurityContextHolder.setContext(context);
                }
                case DeviceTokenService.Revoked revoked -> request.setAttribute(REVOKED, revoked.reason());
                case DeviceTokenService.Paused paused -> request.setAttribute(PAUSED, paused);
                case DeviceTokenService.Unknown unknown -> {
                }
            }
        }
        chain.doFilter(request, response);
    }
}
