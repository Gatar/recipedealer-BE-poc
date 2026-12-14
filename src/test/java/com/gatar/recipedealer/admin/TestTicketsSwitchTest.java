package com.gatar.recipedealer.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

import com.gatar.recipedealer.auth.AuthProperties;
import com.gatar.recipedealer.web.NotFoundException;

/** Test tickets are off unless the configuration turns them on (production never does). */
class TestTicketsSwitchTest {

    @Test
    void offByDefaultEverywhere() throws Exception {
        assertThat(Files.readString(Path.of("src/main/resources/application.yaml")))
                .contains("test-tickets: ${AUTH_TEST_TICKETS:false}");
        assertThat(Files.readString(Path.of("compose.yaml"))).contains("AUTH_TEST_TICKETS: ${AUTH_TEST_TICKETS:-false}");
        assertThat(Files.readString(Path.of("deploy/env.example"))).doesNotContain("AUTH_TEST_TICKETS");
    }

    @Test
    void switchedOffTheEndpointIsNotThere() {
        var off = new AuthProperties("x".repeat(32), "https://recipedealer.com", null, "https://example.org", false,
                "test.recipedealer.com", null, null, null, null, null, null, null, 5, 5, 10, 15, 10, 30, 100, 200, null, null);
        var controller = new AdminAuthController(off, null, null);
        assertThatThrownBy(() -> controller.testTicket(new AdminAuthController.TestTicketRequest(
                "x@test.recipedealer.com"))).isInstanceOf(NotFoundException.class);
        assertThat(off.testAddress("x@test.recipedealer.com")).isFalse();
    }
}
