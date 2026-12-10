package com.gatar.recipedealer.mail;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

/** Login codes travel in the subject: log lines must not carry them (or the full address). */
class MailTest {

    @Test
    void theLogLineHasNoCodeAndNoFullAddress() {
        var mail = new Mail("ania.kowalska@example.org", "390867 – kod logowania do RecipeDealer", "Kod: 390867");
        assertThat(mail.forLog())
                .isEqualTo("to a…@example.org, subject •••••• – kod logowania do RecipeDealer")
                .doesNotContain("390867").doesNotContain("kowalska");
    }

    @Test
    void mailCodeNeverLogsSubjectOrText() throws Exception {
        var raw = Pattern.compile("log\\.[a-z]+\\([^;]*mail\\.(subject|text|to)\\(\\)");
        for (String file : new String[] {"Mailer.java", "MailConfig.java"}) {
            String code = Files.readString(Path.of("src/main/java/com/gatar/recipedealer/mail", file));
            assertThat(raw.matcher(code).find()).as(file).isFalse();
        }
    }

    @Test
    void theFullSubjectIsLoggedOnlyForStageTestAddresses() throws Exception {
        String mailer = Files.readString(Path.of("src/main/java/com/gatar/recipedealer/mail/Mailer.java"));
        assertThat(Pattern.compile("forStageTestLog").matcher(mailer).results().count()).isEqualTo(1);
        assertThat(mailer).containsPattern(
                "if \\(auth\\.testAddress\\([^\\n]*\\n(\\s*//[^\\n]*\\n)*\\s*log\\.info\\([^\\n]*mail\\.forStageTestLog\\(\\)");
    }
}
