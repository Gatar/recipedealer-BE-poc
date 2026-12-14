package com.gatar.recipedealer;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;

/** Full application context against a real PostgreSQL container (shared across test classes). */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
// The worker is disabled (bean conditions are evaluated before DynamicPropertyRegistrar runs, so it must be set here);
// tests run jobs explicitly with JobWorker.drain(). Tagging and translation of new recipes are off (the Claude stub
// fails on unexpected calls); AutoTagTest and AutoTranslationTest turn them on with @TestPropertySource, which wins
// over these properties. Tests share one database and create many households, so its limits are high here;
// HouseholdAccountsTest checks the limits with its own service. The Google Play reviewers' login: LoginTest.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"recipedealer.worker.enabled=false", "recipedealer.tagging.enabled=false",
                "recipedealer.translation.enabled=false", "recipedealer.households.max-households=100000",
                "recipedealer.households.max-new-per-hour=100000",
                "recipedealer.auth.review-email=Play.Review@example.org", "recipedealer.auth.review-code=246810"})
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
public @interface IntegrationTest {
}
