package com.gatar.recipedealer.dishimage;

import java.net.http.HttpClient;
import java.time.Duration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import tools.jackson.databind.json.JsonMapper;

@Configuration
@EnableConfigurationProperties(DishImageProperties.class)
public class DishImageConfig {

    private static final Logger log = LoggerFactory.getLogger(DishImageConfig.class);

    /** Without a key there is no client: generation never starts ({@link DishImageProperties#active()}). */
    @Bean
    BflClient bflClient(DishImageProperties properties, JsonMapper json) {
        if (properties.apiKey() == null || properties.apiKey().isBlank()) {
            if (properties.enabled()) {
                log.warn("BFL_API_KEY is not set: default dish images are not named or generated");
            }
            return request -> {
                throw new BflClient.BflException(BflClient.BflException.Kind.UNAVAILABLE, "BFL_API_KEY is not set", null);
            };
        }
        HttpClient http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        return new HttpBflClient(http, json, properties.baseUrl(), properties.apiKey(), properties.generationTimeout(),
                Duration.ofSeconds(1));
    }
}
