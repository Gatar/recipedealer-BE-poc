package com.gatar.recipedealer.auth;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Switches the admin flips in the dashboard without a deployment ({@code server_setting}). */
@Component
public class ServerSettings {

    /** "true": logins by e-mail code are off (§4: emergency switch against an attack on sending). */
    public static final String EMAIL_LOGIN_DISABLED = "email_login_disabled";

    /**
     * "true": the app stops reading the audio and subtitles of social videos on the phone and keeps only the post's
     * caption ({@code GET /v1/client-config}; the switch for a Google Play objection, docs/play-store-app.md §2).
     */
    public static final String SOCIAL_VIDEO_MEDIA_DISABLED = "social_video_media_disabled";

    private final JdbcClient jdbc;

    public ServerSettings(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public boolean emailLoginDisabled() {
        return flag(EMAIL_LOGIN_DISABLED);
    }

    public void setEmailLoginDisabled(boolean disabled, String changedBy) {
        setFlag(EMAIL_LOGIN_DISABLED, disabled, changedBy);
    }

    public boolean socialVideoMediaDisabled() {
        return flag(SOCIAL_VIDEO_MEDIA_DISABLED);
    }

    public void setSocialVideoMediaDisabled(boolean disabled, String changedBy) {
        setFlag(SOCIAL_VIDEO_MEDIA_DISABLED, disabled, changedBy);
    }

    private boolean flag(String name) {
        return jdbc.sql("SELECT value FROM server_setting WHERE name = :name").param("name", name)
                .query(String.class).optional().map("true"::equals).orElse(false);
    }

    /** One upsert statement: atomic without a transaction of its own. */
    private void setFlag(String name, boolean value, String changedBy) {
        jdbc.sql("""
                        INSERT INTO server_setting (name, value, changed_by) VALUES (:name, :value, :by)
                        ON CONFLICT (name) DO UPDATE SET value = EXCLUDED.value, changed_at = now(),
                                                         changed_by = EXCLUDED.changed_by""")
                .param("name", name).param("value", Boolean.toString(value)).param("by", changedBy)
                .update();
    }
}
