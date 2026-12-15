-- Crash reports from the app, sent only with the user's consent (docs/crash-reporting.md in the meta-repo).
-- A report sent with a valid device token belongs to that device and its household; without one (preview mode,
-- before a login) both are NULL. Removing the device, its person or its household deletes the reports at once
-- (explicit deletes: devices and persons are only marked revoked); kept 90 days otherwise.
CREATE TABLE crash_report (
    id                  uuid PRIMARY KEY,
    received_at         timestamptz NOT NULL DEFAULT now(),
    device_id           uuid REFERENCES device_token (id) ON DELETE CASCADE,
    household_id        uuid REFERENCES household (id),
    kind                text        NOT NULL,
    occurred_at         timestamptz NOT NULL,
    app_version         text        NOT NULL,
    version_code        integer     NOT NULL,
    build_type          text        NOT NULL,
    android_sdk         integer     NOT NULL,
    device_manufacturer text        NOT NULL,
    device_model        text        NOT NULL,
    app_language        text,
    foreground          boolean,
    thread              text,
    exception_class     text,
    top_frame           text,
    stack_trace         text,
    anr_trace           text,
    native_tombstone    text,
    exit_description    text,
    context             jsonb,
    fingerprint         text        NOT NULL,
    CHECK ((device_id IS NULL) = (household_id IS NULL))
);
CREATE INDEX crash_report_received_idx ON crash_report (received_at);
CREATE INDEX crash_report_group_idx ON crash_report (fingerprint, version_code, build_type);
CREATE INDEX crash_report_device_idx ON crash_report (device_id) WHERE device_id IS NOT NULL;
CREATE INDEX crash_report_household_idx ON crash_report (household_id) WHERE household_id IS NOT NULL;
