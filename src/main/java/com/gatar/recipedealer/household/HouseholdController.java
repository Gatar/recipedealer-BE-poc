package com.gatar.recipedealer.household;

import java.util.List;
import java.util.UUID;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.gatar.recipedealer.auth.DevicePrincipal;
import com.gatar.recipedealer.auth.RestoreKeys;
import com.gatar.recipedealer.auth.LoginIdentities;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/** The calling device, its person and household (device token). Rights: {@link HouseholdService}. */
@RestController
@EnableConfigurationProperties(HouseholdProperties.class)
public class HouseholdController {

    private final HouseholdService households;
    private final SessionService sessions;
    private final RestoreKeys restoreKeys;

    public HouseholdController(HouseholdService households, SessionService sessions, RestoreKeys restoreKeys) {
        this.restoreKeys = restoreKeys;
        this.households = households;
        this.sessions = sessions;
    }

    public record DeviceUpdate(@Size(max = 100) String deviceName, @Size(max = 100) String deviceModel) {
    }

    public record NameRequest(@NotBlank @Size(max = 100) String name) {
    }

    public record TicketRequest(@NotBlank String ticket) {
    }

    public record LoginRequest(@NotBlank String ticket, @NotBlank String role) {
    }

    public record TransferRequest(@NotNull UUID personId) {
    }

    public record RestoreSecret(String restoreSecret) {
    }

    /** {@code credential}: Credential Manager's registration response JSON of the device's restore key. */
    public record RestoreKeyRequest(@NotBlank @Size(max = 8000) String credential) {
    }

    @GetMapping("/v1/me")
    public HouseholdService.MeView me(@AuthenticationPrincipal DevicePrincipal caller) {
        return households.me(caller);
    }

    @PatchMapping("/v1/me/device")
    public HouseholdService.MeView updateDevice(@Valid @RequestBody DeviceUpdate request,
                                                @AuthenticationPrincipal DevicePrincipal caller) {
        return households.updateDevice(caller, request.deviceName(), request.deviceModel());
    }

    @DeleteMapping("/v1/me/device")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void leaveDevice(@AuthenticationPrincipal DevicePrincipal caller) {
        households.leaveDevice(caller);
    }

    @DeleteMapping("/v1/me/person")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void leave(@AuthenticationPrincipal DevicePrincipal caller) {
        households.leave(caller);
    }

    @PostMapping("/v1/me/restore-secret")
    public RestoreSecret restoreSecret(@AuthenticationPrincipal DevicePrincipal caller) {
        return new RestoreSecret(sessions.newRestoreSecret(caller));
    }

    @PostMapping("/v1/me/restore-key/options")
    public RestoreKeys.Options restoreKeyOptions(@AuthenticationPrincipal DevicePrincipal caller) {
        return restoreKeys.createOptions(caller.deviceId());
    }

    @PutMapping("/v1/me/restore-key")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void restoreKey(@Valid @RequestBody RestoreKeyRequest request,
                           @AuthenticationPrincipal DevicePrincipal caller) {
        restoreKeys.register(caller.deviceId(), request.credential());
    }

    @PatchMapping("/v1/household")
    public HouseholdService.HouseholdView rename(@Valid @RequestBody NameRequest request,
                                                 @AuthenticationPrincipal DevicePrincipal caller) {
        return households.rename(caller, request.name());
    }

    @DeleteMapping("/v1/household")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@AuthenticationPrincipal DevicePrincipal caller) {
        households.deleteHousehold(caller);
    }

    @GetMapping("/v1/household/persons")
    public List<HouseholdService.PersonView> persons(@AuthenticationPrincipal DevicePrincipal caller) {
        return households.persons(caller);
    }

    @PatchMapping("/v1/household/persons/{personId}")
    public List<HouseholdService.PersonView> renamePerson(@PathVariable UUID personId,
                                                          @Valid @RequestBody NameRequest request,
                                                          @AuthenticationPrincipal DevicePrincipal caller) {
        return households.renamePerson(caller, personId, request.name());
    }

    @DeleteMapping("/v1/household/persons/{personId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void removePerson(@PathVariable UUID personId, @AuthenticationPrincipal DevicePrincipal caller) {
        households.removePerson(caller, personId);
    }

    @PatchMapping("/v1/household/devices/{deviceId}")
    public List<HouseholdService.PersonView> renameDevice(@PathVariable UUID deviceId,
                                                          @Valid @RequestBody NameRequest request,
                                                          @AuthenticationPrincipal DevicePrincipal caller) {
        return households.renameDevice(caller, deviceId, request.name());
    }

    @DeleteMapping("/v1/household/devices/{deviceId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revokeDevice(@PathVariable UUID deviceId, @AuthenticationPrincipal DevicePrincipal caller) {
        households.revokeDevice(caller, deviceId);
    }

    @PostMapping("/v1/household/pairing-codes")
    @ResponseStatus(HttpStatus.CREATED)
    public HouseholdService.PairingCodeView pairingCode(@AuthenticationPrincipal DevicePrincipal caller) {
        return households.pairingCode(caller);
    }

    @PostMapping("/v1/household/owner-confirmation")
    public HouseholdService.ConfirmationView confirmOwner(@Valid @RequestBody TicketRequest request,
                                                          @AuthenticationPrincipal DevicePrincipal caller) {
        return households.confirmOwner(caller, request.ticket());
    }

    @GetMapping("/v1/household/logins")
    public List<LoginIdentities.LoginView> logins(@AuthenticationPrincipal DevicePrincipal caller) {
        return households.logins(caller);
    }

    @PostMapping("/v1/household/logins")
    public List<LoginIdentities.LoginView> addLogin(@Valid @RequestBody LoginRequest request,
                                                    @AuthenticationPrincipal DevicePrincipal caller) {
        return households.addLogin(caller, request.ticket(), request.role());
    }

    @PostMapping("/v1/household/logins/{loginId}/promote")
    public List<LoginIdentities.LoginView> promoteLogin(@PathVariable UUID loginId,
                                                        @AuthenticationPrincipal DevicePrincipal caller) {
        return households.promoteLogin(caller, loginId);
    }

    @DeleteMapping("/v1/household/logins/{loginId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void removeLogin(@PathVariable UUID loginId, @AuthenticationPrincipal DevicePrincipal caller) {
        households.removeLogin(caller, loginId);
    }

    @PostMapping("/v1/household/owner-transfer")
    public HouseholdService.HouseholdView proposeTransfer(@Valid @RequestBody TransferRequest request,
                                                          @AuthenticationPrincipal DevicePrincipal caller) {
        return households.proposeTransfer(caller, request.personId());
    }

    @DeleteMapping("/v1/household/owner-transfer")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void cancelTransfer(@AuthenticationPrincipal DevicePrincipal caller) {
        households.cancelTransfer(caller);
    }

    @PostMapping("/v1/household/owner-transfer/accept")
    public HouseholdService.MeView acceptTransfer(@Valid @RequestBody TicketRequest request,
                                                  @AuthenticationPrincipal DevicePrincipal caller) {
        return households.acceptTransfer(caller, request.ticket());
    }

    @PostMapping("/v1/household/claim-owner")
    public HouseholdService.MeView claimOwner(@Valid @RequestBody TicketRequest request,
                                              @AuthenticationPrincipal DevicePrincipal caller) {
        return households.claimOwner(caller, request.ticket());
    }
}
