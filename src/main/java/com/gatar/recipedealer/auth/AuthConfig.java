package com.gatar.recipedealer.auth;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class AuthConfig {

    /** Google's keys are fetched on the first sign-in, not at startup. */
    @Bean
    GoogleTokenVerifier googleTokenVerifier(AuthProperties properties) {
        return new NimbusGoogleTokenVerifier(properties.googleJwksUri(),
                properties.googleEnabled() ? properties.googleClientId() : "not-configured");
    }
}
