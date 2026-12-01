-- Speech-to-text calls for the phone (POST /v1/transcriptions): the audio of a social video (Instagram / Facebook
-- reel) whose caption may not hold the whole recipe. Neither the audio nor the text is kept; the row records usage and
-- cost for the household's monthly AI budget (LlmBudget) and is purged with the household.
CREATE TABLE transcription (
    id            uuid PRIMARY KEY,
    household_id  uuid        NOT NULL REFERENCES household (id),
    status        text        NOT NULL CHECK (status IN ('succeeded', 'failed')),
    model         text,
    audio_bytes   bigint      NOT NULL,
    audio_seconds numeric(10, 3),
    error_type    text,
    error         text,
    latency_ms    bigint,
    cost_usd      numeric(12, 6),
    created_at    timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX transcription_household_idx ON transcription (household_id, created_at);
