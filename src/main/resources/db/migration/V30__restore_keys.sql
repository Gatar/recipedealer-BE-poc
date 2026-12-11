-- Restore Credentials (docs/accounts-simplification.md §6, stage 7): the public half of each device's restore key
-- (Credential Manager keeps the private half on the phone and copies it to a new phone with the user's backup). A key
-- opens one exchange: a restore ticket, then POST /v1/devices/rotate; the exchange deletes the key.
CREATE TABLE restore_key (
    credential_id bytea PRIMARY KEY,
    device_id     uuid        NOT NULL UNIQUE REFERENCES device_token (id) ON DELETE CASCADE,
    public_key    bytea       NOT NULL, -- X.509 SubjectPublicKeyInfo, EC P-256
    created_at    timestamptz NOT NULL DEFAULT now()
);

-- A verified restore key waiting for "Kim jesteś?" (single use, 15 minutes, SHA-256 of the ticket).
CREATE TABLE restore_ticket (
    ticket_hash   bytea PRIMARY KEY,
    credential_id bytea       NOT NULL REFERENCES restore_key (credential_id) ON DELETE CASCADE,
    expires_at    timestamptz NOT NULL
);
