-- Feedback from the app (docs/feedback.md in the meta-repo): typed, or spoken and turned into text on the phone
-- through POST /v1/transcriptions; only the text is stored, never audio. Tied to its household, person and device so
-- the admin knows whom to ask. Deleting the person or the household deletes it at once (explicit deletes: persons are
-- only marked deleted); kept 180 days otherwise.
CREATE TABLE feedback (
    id            uuid PRIMARY KEY,
    created_at    timestamptz NOT NULL DEFAULT now(),
    household_id  uuid        NOT NULL REFERENCES household (id) ON DELETE CASCADE,
    person_id     uuid        NOT NULL REFERENCES person (id) ON DELETE CASCADE,
    device_id     uuid        REFERENCES device_token (id) ON DELETE SET NULL,
    source        text        NOT NULL CHECK (source IN ('text', 'voice')),
    text          text        NOT NULL,
    audio_seconds numeric(8, 2),
    app_version   text,
    version_code  integer,
    build_type    text,
    language      text,
    origin        text,
    status        text        NOT NULL DEFAULT 'new' CHECK (status IN ('new', 'read', 'done')),
    admin_note    text
);
CREATE INDEX feedback_created_idx ON feedback (created_at);
CREATE INDEX feedback_household_idx ON feedback (household_id);
CREATE INDEX feedback_person_idx ON feedback (person_id);
