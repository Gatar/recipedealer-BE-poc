package com.gatar.recipedealer.auth;

import java.util.UUID;

/**
 * A new device: its token (shown only here) and its restore secret for Block Store (shown only here and by
 * {@code POST /v1/me/restore-secret}).
 */
public record Session(String token, UUID deviceId, UUID personId, String personName, UUID householdId,
                      String restoreSecret) {
}
