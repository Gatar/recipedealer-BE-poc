package com.gatar.recipedealer.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;

import com.gatar.recipedealer.IntegrationTest;
import com.gatar.recipedealer.TestcontainersConfiguration;
import com.gatar.recipedealer.auth.AdminAuthRateLimiter;
import com.gatar.recipedealer.auth.EmailCodes;
import com.gatar.recipedealer.auth.LoginRateLimiter;
import com.gatar.recipedealer.diagnostics.CrashReportService;
import com.gatar.recipedealer.processing.JobWorker;

/**
 * Runs the stage API suite ({@link E2ERunner}) against the local application over real HTTP, so a change that breaks
 * the suite (or an API behaviour it expects) shows in every build, not first on stage. The worker is off in
 * integration tests: the runner drains the job queue itself while it waits for a capture.
 */
@IntegrationTest
class E2ESelfTest {

    @LocalServerPort
    int port;

    @Autowired
    JobWorker jobWorker;

    @Autowired
    LoginRateLimiter loginRateLimiter;

    @Autowired
    AdminAuthRateLimiter adminAuthRateLimiter;

    @Autowired
    EmailCodes emailCodes;

    @Autowired
    CrashReportService crashReports;

    @Test
    void suitePassesLocally() throws Exception {
        // other test classes share this context and its per-address limits (all requests come from 127.0.0.1)
        loginRateLimiter.reset();
        adminAuthRateLimiter.reset();
        emailCodes.reset();
        crashReports.resetLimits();
        E2ERunner runner = new E2ERunner("http://localhost:" + port, TestcontainersConfiguration.ADMIN_USERNAME,
                TestcontainersConfiguration.ADMIN_PASSWORD, new E2ERunner.Options("selftest", jobWorker::drain, true,
                        "Play.Review@example.org", "246810", Duration.ofSeconds(30)));
        List<E2ERunner.Result> results = runner.run();
        StageE2ETest.write(results, "local self-test");
        // P2 / P3 failures are findings about the API, reported on stage too; the suite itself must run cleanly
        assertThat(results.stream().filter(r -> r.status().equals("SKIP")
                        || r.status().equals("FAIL") && List.of("P0", "P1").contains(r.priority()))
                .map(r -> r.id() + " " + r.status() + ": " + r.detail()).toList())
                .as("P0 / P1 checks pass against the local app (target/e2e/report.md)").isEmpty();
    }
}
