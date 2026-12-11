-- The Block Store restore secret of stage 4 is gone: the app uses restore keys (V30, Restore Credentials).
ALTER TABLE device_token DROP COLUMN restore_secret_hash;
