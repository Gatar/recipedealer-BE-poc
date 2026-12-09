package com.gatar.recipedealer.mail;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Outgoing mail over SMTP ({@code recipedealer.mail}, §4: Scaleway Transactional Email on port 587 with STARTTLS;
 * Brevo would be a change of these values only). Empty {@code host}: nothing is sent, mails are only logged (local
 * runs). Production and stage share the key; stage marks its mails with {@code from} "RecipeDealer (stage)" and
 * {@code subjectPrefix} "[STAGE] ".
 */
@ConfigurationProperties("recipedealer.mail")
public record MailProperties(String host, @DefaultValue("587") int port, String username, String password,
                             @DefaultValue("RecipeDealer <noreply@mail.recipedealer.com>") String from,
                             @DefaultValue("") String subjectPrefix) {

    public boolean configured() {
        return host != null && !host.isBlank();
    }
}
