package com.gatar.recipedealer.web;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

import com.gatar.recipedealer.IntegrationTest;
import com.gatar.recipedealer.TestAuth;
import com.gatar.recipedealer.auth.ServerSettings;

/** The social video switch: read by the app without a login, flipped only by the admin. */
@IntegrationTest
class ClientConfigTest {

    @Autowired
    MockMvcTester mvc;

    @Autowired
    ServerSettings settings;

    @AfterEach
    void switchBack() {
        settings.setSocialVideoMediaDisabled(false, "test");
    }

    @Test
    void theAppReadsTheSwitchWithoutALoginAndTheAdminFlipsIt() {
        assertThat(mvc.get().uri("/v1/client-config")).hasStatusOk()
                .bodyJson().extractingPath("$.socialVideoMedia").isEqualTo(true);

        assertThat(mvc.patch().uri("/v1/admin/client-settings").header(HttpHeaders.AUTHORIZATION, TestAuth.adminBasic())
                .contentType(MediaType.APPLICATION_JSON).content("{\"socialVideoMediaDisabled\": true}")).hasStatusOk()
                .bodyJson().extractingPath("$.socialVideoMediaDisabled").isEqualTo(true);
        assertThat(mvc.get().uri("/v1/client-config")).hasStatusOk()
                .bodyJson().extractingPath("$.socialVideoMedia").isEqualTo(false);
        assertThat(mvc.get().uri("/v1/client-config")).hasStatusOk()
                .bodyJson().extractingPath("$.crashReports").isEqualTo(true);
        assertThat(mvc.get().uri("/v1/admin/client-settings").header(HttpHeaders.AUTHORIZATION, TestAuth.adminBasic()))
                .hasStatusOk().bodyJson().extractingPath("$.socialVideoMediaDisabled").isEqualTo(true);
        assertThat(mvc.get().uri("/v1/admin/client-settings").header(HttpHeaders.AUTHORIZATION, TestAuth.adminBasic()))
                .hasStatusOk().bodyJson().extractingPath("$.crashReportsDisabled").isEqualTo(false);

        assertThat(mvc.patch().uri("/v1/admin/client-settings").header(HttpHeaders.AUTHORIZATION, TestAuth.adminBasic())
                .contentType(MediaType.APPLICATION_JSON).content("{}")).hasStatus(400);
        assertThat(mvc.patch().uri("/v1/admin/client-settings")
                .contentType(MediaType.APPLICATION_JSON).content("{\"socialVideoMediaDisabled\": false}")).hasStatus(401);
        assertThat(mvc.get().uri("/v1/client-config")).hasStatusOk()
                .bodyJson().extractingPath("$.socialVideoMedia").isEqualTo(false);
    }

    @Test
    void anInvalidTokenDoesNotHideTheSwitch() {
        assertThat(mvc.get().uri("/v1/client-config").header(HttpHeaders.AUTHORIZATION, "Bearer rd_not-a-token"))
                .hasStatusOk().bodyJson().extractingPath("$.socialVideoMedia").isEqualTo(true);
    }
}
