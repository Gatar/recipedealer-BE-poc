package com.gatar.recipedealer.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * The API part of the release test campaign (meta-repo {@code docs/release-tests.md}) against a deployed stage
 * server, never production. Opt-in: runs only with {@code E2E_URL} set (CI job {@code e2e} after the regression).
 *
 * <p>Environment: {@code E2E_URL}, {@code E2E_ADMIN_USER}, {@code E2E_ADMIN_PASSWORD}; optional
 * {@code E2E_REVIEW_EMAIL} / {@code E2E_REVIEW_CODE} (the Google Play reviewers' login; check B0-04 is skipped
 * without them), {@code E2E_LABEL} (commit, in the household names), {@code E2E_CAPTURE_TIMEOUT_MINUTES}
 * (default 5). Writes {@code target/e2e/report.md} and {@code results.json}, and the report to
 * {@code GITHUB_STEP_SUMMARY} when set. Fails when a P0 or P1 check fails; P2 / P3 failures are only reported.
 */
@EnabledIfEnvironmentVariable(named = "E2E_URL", matches = ".+")
class StageE2ETest {

    @Test
    void apiOnStage() throws Exception {
        String url = env("E2E_URL", null);
        assertThat(url).as("E2E_URL must not point to production").doesNotContain("api.recipedealer.com")
                .isNotEqualTo("https://recipedealer.com");
        E2ERunner runner = new E2ERunner(url, env("E2E_ADMIN_USER", null), env("E2E_ADMIN_PASSWORD", null),
                new E2ERunner.Options(env("E2E_LABEL", "local"), null, false, env("E2E_REVIEW_EMAIL", ""),
                        env("E2E_REVIEW_CODE", ""), Duration.ofMinutes(Long.parseLong(
                                env("E2E_CAPTURE_TIMEOUT_MINUTES", "5")))));
        List<E2ERunner.Result> results = runner.run();
        write(results, url);
        assertThat(results.stream()
                .filter(r -> r.status().equals("FAIL") && List.of("P0", "P1").contains(r.priority()))
                .map(r -> r.id() + " " + r.title() + ": " + r.detail()).toList())
                .as("failed P0 / P1 API checks (target/e2e/report.md)").isEmpty();
    }

    static void write(List<E2ERunner.Result> results, String target) throws Exception {
        Path out = Path.of("target/e2e");
        Files.createDirectories(out);
        String report = E2ERunner.report(results, target);
        Files.writeString(out.resolve("report.md"), report);
        Files.writeString(out.resolve("results.json"), E2ERunner.toJson(results));
        String summary = System.getenv("GITHUB_STEP_SUMMARY");
        if (summary != null && !summary.isBlank()) {
            Files.writeString(Path.of(summary), report, StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND);
        }
    }

    /** Blank optional values become {@code null} (the reviewer secrets may be unset in CI). */
    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            if (fallback == null) {
                throw new IllegalStateException(name + " is not set");
            }
            return fallback.isBlank() ? null : fallback;
        }
        return value;
    }
}
