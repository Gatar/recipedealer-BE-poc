package com.gatar.recipedealer.web;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.gatar.recipedealer.auth.ServerSettings;

/**
 * Switches the app reads before a capture, without a login (preview mode has no token): {@code socialVideoMedia}
 * false = the phone keeps only a social post's caption and reads no audio or subtitles of the video;
 * {@code crashReports} false = the app sends no crash reports and does not ask for consent;
 * {@code feedback} true = the app offers "Send feedback" ({@code POST /v1/feedback}).
 */
@RestController
public class ClientConfigController {

    private final ServerSettings settings;

    public ClientConfigController(ServerSettings settings) {
        this.settings = settings;
    }

    public record ClientConfig(boolean socialVideoMedia, boolean crashReports, boolean feedback) {
    }

    @GetMapping("/v1/client-config")
    public ClientConfig clientConfig() {
        return new ClientConfig(!settings.socialVideoMediaDisabled(), !settings.crashReportsDisabled(), settings.feedbackEnabled());
    }
}
