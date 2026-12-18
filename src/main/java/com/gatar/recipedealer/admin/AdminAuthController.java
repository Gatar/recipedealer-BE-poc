package com.gatar.recipedealer.admin;

import java.security.Principal;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.gatar.recipedealer.auth.AuthProperties;
import com.gatar.recipedealer.auth.EmailAddresses;
import com.gatar.recipedealer.auth.ServerSettings;
import com.gatar.recipedealer.auth.Tickets;
import com.gatar.recipedealer.auth.VerifiedIdentity;
import com.gatar.recipedealer.web.ApiException;
import com.gatar.recipedealer.web.NotFoundException;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;

/**
 * Login settings for the admin: the emergency switch for e-mail codes, and test tickets on stage
 * (docs/accounts-simplification.md §10: only with {@code AUTH_TEST_TICKETS}, only addresses of the test domain).
 */
@RestController
@RequestMapping("/v1/admin")
public class AdminAuthController {

    private final AuthProperties auth;
    private final ServerSettings settings;
    private final Tickets tickets;

    public AdminAuthController(AuthProperties auth, ServerSettings settings, Tickets tickets) {
        this.auth = auth;
        this.settings = settings;
        this.tickets = tickets;
    }

    public record TestTicketRequest(@NotBlank String email) {
    }

    /** A ticket for a test-domain address without a mail; 404 when test tickets are off (production). */
    @PostMapping("/test-tickets")
    public Tickets.TicketView testTicket(@Valid @RequestBody TestTicketRequest request) {
        if (!auth.testTickets()) {
            throw new NotFoundException("test tickets are disabled");
        }
        String address = EmailAddresses.checked(request.email());
        if (!auth.testAddress(EmailAddresses.key(address))) {
            throw new ApiException(HttpStatus.FORBIDDEN, "not_test_address",
                    "test tickets only for addresses @" + auth.testDomain());
        }
        return tickets.issue(VerifiedIdentity.email(address));
    }

    /**
     * {@code emailLoginDisabled}: the emergency switch (§4); new codes are refused with 503. {@code reviewLoginEnabled}:
     * the Google Play reviewers' fixed code works; {@code reviewLoginConfigured} (read only): the address and code are
     * set in the server's environment.
     */
    public record LoginSettings(Boolean emailLoginDisabled, Boolean reviewLoginEnabled, Boolean reviewLoginConfigured) {
    }

    @GetMapping("/login-settings")
    public LoginSettings loginSettings() {
        return new LoginSettings(settings.emailLoginDisabled(), settings.reviewLoginEnabled(), auth.reviewConfigured());
    }

    /** Changes the switches present in the body; 400 when none is. */
    @PatchMapping("/login-settings")
    public LoginSettings updateLoginSettings(@RequestBody LoginSettings request, Principal admin) {
        if (request.emailLoginDisabled() == null && request.reviewLoginEnabled() == null) {
            throw ApiException.badRequest("emailLoginDisabled or reviewLoginEnabled is required");
        }
        if (request.emailLoginDisabled() != null) {
            settings.setEmailLoginDisabled(request.emailLoginDisabled(), admin.getName());
        }
        if (request.reviewLoginEnabled() != null) {
            settings.setReviewLoginEnabled(request.reviewLoginEnabled(), admin.getName());
        }
        return loginSettings();
    }

    /**
     * {@code socialVideoMediaDisabled}: the switch for a Google Play objection; the app (from {@code GET
     * /v1/client-config}) then keeps only a social post's caption and reads no audio or subtitles of the video.
     * {@code crashReportsDisabled}: crash reports are dropped and the app stops sending them and asking for consent.
     * {@code feedbackEnabled}: the app offers "Send feedback" and {@code POST /v1/feedback} accepts it.
     */
    public record ClientSettings(Boolean socialVideoMediaDisabled, Boolean crashReportsDisabled, Boolean feedbackEnabled) {
    }

    @GetMapping("/client-settings")
    public ClientSettings clientSettings() {
        return new ClientSettings(settings.socialVideoMediaDisabled(), settings.crashReportsDisabled(), settings.feedbackEnabled());
    }

    /** Changes the switches present in the body; 400 when none is. */
    @PatchMapping("/client-settings")
    public ClientSettings updateClientSettings(@RequestBody ClientSettings request, Principal admin) {
        if (request.socialVideoMediaDisabled() == null && request.crashReportsDisabled() == null
                && request.feedbackEnabled() == null) {
            throw ApiException.badRequest("socialVideoMediaDisabled, crashReportsDisabled or feedbackEnabled is required");
        }
        if (request.socialVideoMediaDisabled() != null) {
            settings.setSocialVideoMediaDisabled(request.socialVideoMediaDisabled(), admin.getName());
        }
        if (request.crashReportsDisabled() != null) {
            settings.setCrashReportsDisabled(request.crashReportsDisabled(), admin.getName());
        }
        if (request.feedbackEnabled() != null) {
            settings.setFeedbackEnabled(request.feedbackEnabled(), admin.getName());
        }
        return clientSettings();
    }
}
