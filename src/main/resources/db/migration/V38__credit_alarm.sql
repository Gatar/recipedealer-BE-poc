-- The alarm "Claude calls fail because the credit is used up" (llm/CreditAlarm): one open row per incident, whatever
-- number of calls fail at once; mailed_at = the last mail about it (the first one or a daily reminder).
ALTER TABLE admin_alarm ADD COLUMN mailed_at timestamptz;
CREATE UNIQUE INDEX admin_alarm_credit_open_key ON admin_alarm (kind)
    WHERE resolved_at IS NULL AND kind = 'anthropic_credit';
