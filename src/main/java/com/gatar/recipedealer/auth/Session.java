package com.gatar.recipedealer.auth;

import java.util.UUID;

/** A new device: its token (shown only here). */
public record Session(String token, UUID deviceId, UUID personId, String personName, UUID householdId) {
}
