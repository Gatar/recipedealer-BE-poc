-- Stage 2 of the accounts simplification (docs/accounts-simplification.md §14): protection and storage.

-- A device's "try again" of a capture whose AI reading failed (POST /v1/captures/{captureId}/llm-extraction); at most
-- two per capture. Admin reprocessing and automatic resumes are not recorded here.
CREATE TABLE capture_retry (
    id         uuid PRIMARY KEY,
    capture_id uuid        NOT NULL REFERENCES capture (id),
    user_id    uuid REFERENCES app_user (id),
    device_id  uuid REFERENCES device_token (id),
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX capture_retry_capture_idx ON capture_retry (capture_id);

-- Original files from the phone (PDFs, photos, screenshots) are removed 7 days after the decision. The photo found in
-- a PDF stays (it may be the recipe's thumbnail), so it no longer needs the attachment row.
ALTER TABLE pdf_image DROP CONSTRAINT pdf_image_capture_id_attachment_name_fkey;
ALTER TABLE pdf_image ADD FOREIGN KEY (capture_id) REFERENCES capture (id);

-- What was removed: the attachment rows themselves are deleted (with the rd.delete_capture switch, V15).
CREATE TABLE attachment_removal (
    capture_id      uuid        NOT NULL REFERENCES capture (id),
    attachment_name text        NOT NULL,
    role            text        NOT NULL,
    media_type      text        NOT NULL,
    size_bytes      bigint      NOT NULL,
    removed_at      timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (capture_id, attachment_name)
);
