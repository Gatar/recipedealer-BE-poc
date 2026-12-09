package com.gatar.recipedealer.auth;

import java.util.UUID;

/** The authenticated caller of the device API: one device of one person of one household. */
public record DevicePrincipal(UUID personId, String personName, UUID deviceId, String deviceName, UUID householdId) {
}
