package com.gatar.recipedealer.auth;

import java.time.Clock;
import java.util.Map;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.authentication.www.BasicAuthenticationFilter;

import com.gatar.recipedealer.web.ApiError;

@Configuration
@EnableConfigurationProperties({AdminProperties.class, AuthProperties.class})
public class SecurityConfig {

    /**
     * Public pages that read a code or token from the URL fragment ({@code /j}, {@code /revert}): no login, a CSP
     * without inline scripts and no framing (docs/accounts-simplification.md §5).
     */
    @Bean
    @Order(0)
    SecurityFilterChain pageChain(HttpSecurity http) throws Exception {
        return http
                .securityMatcher("/j", "/revert", "/delete", "/pages/**")
                .authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
                .headers(headers -> headers.frameOptions(frame -> frame.deny())
                        .referrerPolicy(referrer -> referrer.policy(
                                org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter
                                        .ReferrerPolicy.NO_REFERRER))
                        .contentSecurityPolicy(csp -> csp.policyDirectives(
                                "default-src 'self'; script-src 'self'; style-src 'self'; frame-ancestors 'none'")))
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .build();
    }

    /**
     * {@code /v1/admin/**} and the dashboard {@code /admin/**}: HTTP Basic with the admin credentials from the
     * environment, rate limited, changing requests only from this server's own pages.
     */
    @Bean
    @Order(1)
    SecurityFilterChain adminChain(HttpSecurity http, AdminAuthRateLimiter rateLimiter,
                                   UserDetailsService adminUserDetailsService, PasswordEncoder passwordEncoder)
            throws Exception {
        // its own provider: a verified admin password is not checked with bcrypt again for a while
        var provider = new DaoAuthenticationProvider(adminUserDetailsService);
        provider.setPasswordEncoder(new VerifiedPasswordCache(passwordEncoder, Clock.systemUTC()));
        return http
                .securityMatcher("/v1/admin/**", "/admin", "/admin/**")
                .authenticationManager(new ProviderManager(provider))
                .authorizeHttpRequests(auth -> auth.anyRequest().hasRole("ADMIN"))
                .httpBasic(basic -> basic.authenticationEntryPoint(rateLimiter.countingEntryPoint()))
                .addFilterBefore(rateLimiter.blockingFilter(), BasicAuthenticationFilter.class)
                .addFilterBefore(new SameOriginFilter(), BasicAuthenticationFilter.class)
                // the dashboard must never be framed by another site
                .headers(headers -> headers.frameOptions(frame -> frame.deny())
                        .contentSecurityPolicy(csp -> csp.policyDirectives(
                                "default-src 'self'; img-src 'self' data:; frame-ancestors 'none'")))
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .build();
    }

    /** Everything else: device bearer tokens, except logins, pairing and the restore-key exchange. */
    @Bean
    @Order(2)
    SecurityFilterChain deviceChain(HttpSecurity http, DeviceTokenService tokens) throws Exception {
        AuthenticationEntryPoint unauthorized = (request, response, e) -> {
            if (request.getAttribute(BearerTokenFilter.PAUSED) instanceof DeviceTokenService.Paused paused) {
                var extra = new java.util.LinkedHashMap<String, String>();
                extra.put("householdName", paused.householdName());
                extra.put("restorableUntil", paused.restorableUntil().toString());
                AdminAuthRateLimiter.write(response, HttpStatus.FORBIDDEN,
                        ApiError.of("household_deleted", "the household was deleted; its owner can restore it"), extra);
            } else if (request.getAttribute(BearerTokenFilter.REVOKED) instanceof String reason) {
                AdminAuthRateLimiter.write(response, HttpStatus.UNAUTHORIZED,
                        ApiError.of("device_revoked", "this device was removed from its household"), Map.of("reason", reason));
            } else {
                AdminAuthRateLimiter.write(response, HttpStatus.UNAUTHORIZED,
                        ApiError.of("unauthorized", "valid bearer token required"));
            }
        };
        return http
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/error", "/v1/auth/**", "/v1/devices/rotate", "/v1/devices/disconnect",
                                "/v1/client-config", "/v1/diagnostics/crash-reports")
                        .permitAll()
                        .anyRequest().authenticated())
                .addFilterBefore(new BearerTokenFilter(tokens), UsernamePasswordAuthenticationFilter.class)
                .exceptionHandling(ex -> ex.authenticationEntryPoint(unauthorized))
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .build();
    }

    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    /** The single admin account; empty (admin disabled) when no credentials are configured. */
    @Bean
    UserDetailsService adminUserDetailsService(AdminProperties admin) {
        if (!admin.configured()) {
            return new InMemoryUserDetailsManager();
        }
        return new InMemoryUserDetailsManager(User.withUsername(admin.username())
                .password(admin.passwordHash())
                .roles("ADMIN")
                .build());
    }
}
