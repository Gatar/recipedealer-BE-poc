package com.gatar.recipedealer.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

import com.gatar.recipedealer.IntegrationTest;
import com.gatar.recipedealer.TestAuth;

/**
 * The pages for a scanned pairing QR and the "To nie ja" link: public, a CSP without inline scripts, and scripts that
 * put the fragment into the page with textContent only (docs/accounts-simplification.md §5).
 */
@IntegrationTest
class PageTest {

    @Autowired
    MockMvcTester mvc;

    @Test
    void pagesArePublicWithAStrictPolicy() throws Exception {
        assertThat(mvc.get().uri("/j")).hasStatusOk().hasForwardedUrl("/pages/j.html");
        assertThat(mvc.get().uri("/revert")).hasStatusOk().hasForwardedUrl("/pages/revert.html");
        for (String page : new String[] {"/pages/j.html", "/pages/revert.html"}) {
            var result = mvc.get().uri(page).exchange();
            assertThat(result).hasStatusOk();
            assertThat(result.getResponse().getHeader("Content-Security-Policy"))
                    .contains("script-src 'self'").doesNotContain("unsafe-inline");
            assertThat(TestAuth.body(result)).doesNotContain("<script>").contains("<script src=\"/pages/");
        }
        for (String script : new String[] {"j.js", "revert.js"}) {
            String code = Files.readString(Path.of("src/main/resources/static/pages", script));
            assertThat(code).doesNotContain("innerHTML").doesNotContain("document.write");
        }
        assertThat(TestAuth.body(mvc.get().uri("/pages/j.js").exchange())).contains("textContent");
    }
}
