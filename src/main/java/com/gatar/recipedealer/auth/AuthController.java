package com.gatar.recipedealer.auth;

import com.gatar.recipedealer.web.ApiException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.gatar.recipedealer.household.IdentityChanges;
import com.gatar.recipedealer.household.SessionService;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Endpoints without a device token (docs/accounts-simplification.md §4–§8): logins give a ticket, a ticket, pairing
 * code or restore ticket gives a device session; the owner restores a deleted household with a ticket; the website's
 * deletion link; a paused device disconnects itself.
 */
@RestController
public class AuthController {

    private final GoogleSignIn google;
    private final EmailCodes codes;
    private final SessionService sessions;
    private final IdentityChanges changes;
    private final RestoreKeys restoreKeys;
    private final DeletionLinks deletionLinks;
    private final DeviceTokenService tokens;

    public AuthController(GoogleSignIn google, EmailCodes codes, SessionService sessions, IdentityChanges changes,
                          RestoreKeys restoreKeys, DeletionLinks deletionLinks, DeviceTokenService tokens) {
        this.restoreKeys = restoreKeys;
        this.deletionLinks = deletionLinks;
        this.tokens = tokens;
        this.google = google;
        this.codes = codes;
        this.sessions = sessions;
        this.changes = changes;
    }

    public record Nonce(String nonce) {
    }

    public record GoogleRequest(@NotBlank String idToken) {
    }

    /** {@code purpose}: only the mail's text (login, owner_confirmation, new_address); default login. */
    public record EmailStart(@NotBlank @Size(max = 254) String email, String purpose) {
    }

    public record EmailVerify(@NotBlank @Size(max = 254) String email, @NotBlank @Size(max = 20) String code) {
    }

    public record SessionRequest(@NotBlank String ticket, UUID personId, @Size(max = 50) String personName,
                                 @Size(max = 100) String householdName, @Size(max = 35) String language,
                                 @NotBlank @Size(max = 100) String deviceName, @Size(max = 100) String deviceModel,
                                 UUID replaceDeviceId) {
    }

    public record PreviewRequest(@NotBlank @Size(max = 30) String code) {
    }

    public record PairRequest(@NotBlank @Size(max = 30) String code, UUID personId, @Size(max = 50) String personName,
                              @NotBlank @Size(max = 100) String deviceName, @Size(max = 100) String deviceModel,
                              UUID replaceDeviceId) {
    }

    public record RotateRequest(@NotBlank @Size(max = 200) String restoreTicket,
                                UUID personId, @Size(max = 100) String deviceName, @Size(max = 100) String deviceModel,
                                UUID replaceDeviceId) {
    }

    /** {@code credential}: Credential Manager's assertion JSON of the restore key. */
    public record RestoreRequest(@NotBlank @Size(max = 8000) String credential) {
    }

    public record RevertRequest(@NotBlank @Size(max = 200) String token) {
    }

    public record HouseholdRestoreRequest(@NotBlank String ticket, Boolean freshStart,
                                          @Size(max = 100) String deviceName, @Size(max = 100) String deviceModel,
                                          UUID replaceDeviceId) {
    }

    public record DeletionStart(@NotBlank @Size(max = 254) String email) {
    }

    public record DeletionToken(@NotBlank @Size(max = 200) String token) {
    }

    @PostMapping("/v1/auth/google/nonce")
    public Nonce nonce() {
        return new Nonce(google.nonce());
    }

    @PostMapping("/v1/auth/google")
    public Tickets.TicketView google(@Valid @RequestBody GoogleRequest request) {
        return google.signIn(request.idToken());
    }

    @PostMapping("/v1/auth/email/start")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public void startEmail(@Valid @RequestBody EmailStart request) {
        codes.start(request.email(), request.purpose());
    }

    @PostMapping("/v1/auth/email/verify")
    public Tickets.TicketView verifyEmail(@Valid @RequestBody EmailVerify request) {
        return codes.verify(request.email(), request.code());
    }

    @PostMapping("/v1/auth/sessions")
    @ResponseStatus(HttpStatus.CREATED)
    public SessionService.SessionView session(@Valid @RequestBody SessionRequest request) {
        return sessions.logIn(request.ticket(), request.personId(), request.personName(), request.householdName(),
                request.language(), request.deviceName(), request.deviceModel(), request.replaceDeviceId());
    }

    @PostMapping("/v1/auth/pair/preview")
    public SessionService.PairPreview preview(@Valid @RequestBody PreviewRequest request) {
        return sessions.preview(request.code());
    }

    @PostMapping("/v1/auth/pair")
    @ResponseStatus(HttpStatus.CREATED)
    public SessionService.SessionView pair(@Valid @RequestBody PairRequest request) {
        return sessions.pair(request.code(), request.personId(), request.personName(), request.deviceName(),
                request.deviceModel(), request.replaceDeviceId());
    }

    @PostMapping("/v1/devices/rotate")
    @ResponseStatus(HttpStatus.CREATED)
    public SessionService.SessionView rotate(@Valid @RequestBody RotateRequest request) {
        return sessions.rotate(request.restoreTicket(), request.personId(),
                request.deviceName(), request.deviceModel(), request.replaceDeviceId());
    }

    @PostMapping("/v1/auth/restore/options")
    public RestoreKeys.Options restoreOptions() {
        return restoreKeys.requestOptions();
    }

    @PostMapping("/v1/auth/restore")
    public RestoreKeys.RestorePreview restore(@Valid @RequestBody RestoreRequest request) {
        return restoreKeys.begin(request.credential());
    }

    @PostMapping("/v1/auth/household/restore")
    public SessionService.RestoreView restoreHousehold(@Valid @RequestBody HouseholdRestoreRequest request,
                                                      HttpServletRequest http) {
        return sessions.restoreHousehold(request.ticket(), Boolean.TRUE.equals(request.freshStart()), request.deviceName(),
                request.deviceModel(), request.replaceDeviceId(), paused(http));
    }

    /** A device leaves: a paused one (its household deleted) or a working one; 401 without a token of either. */
    @PostMapping("/v1/devices/disconnect")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void disconnect(@AuthenticationPrincipal DevicePrincipal caller, HttpServletRequest http) {
        DeviceTokenService.Paused paused = paused(http);
        UUID device = paused != null ? paused.principal().deviceId() : caller != null ? caller.deviceId() : null;
        if (device == null) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "unauthorized", "valid bearer token required");
        }
        tokens.revoke(device);
    }

    @PostMapping("/v1/auth/deletion/start")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public void startDeletion(@Valid @RequestBody DeletionStart request) {
        deletionLinks.start(request.email());
    }

    @PostMapping("/v1/auth/deletion/preview")
    public DeletionLinks.Preview previewDeletion(@Valid @RequestBody DeletionToken request) {
        return deletionLinks.preview(request.token());
    }

    @PostMapping("/v1/auth/deletion/confirm")
    public DeletionLinks.Deleted confirmDeletion(@Valid @RequestBody DeletionToken request) {
        return deletionLinks.confirm(request.token());
    }

    private static DeviceTokenService.Paused paused(HttpServletRequest http) {
        return http.getAttribute(BearerTokenFilter.PAUSED) instanceof DeviceTokenService.Paused paused ? paused : null;
    }

    @PostMapping("/v1/auth/identity-change/revert")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revert(@Valid @RequestBody RevertRequest request) {
        changes.revert(request.token());
    }
}
