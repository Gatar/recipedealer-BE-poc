package com.gatar.recipedealer.household;

import java.util.Locale;

/** The language of what a new household starts with (sample recipes, starter tag titles). */
public enum StarterLanguage {
    POLISH, ENGLISH;

    /**
     * {@code tag}: the app's language tag such as {@code pl} or {@code en-GB}; none means Polish (apps from before
     * the field), any language other than Polish means English.
     */
    public static StarterLanguage of(String tag) {
        if (tag == null || tag.isBlank()) {
            return POLISH;
        }
        return "pl".equals(tag.strip().split("[-_]", 2)[0].toLowerCase(Locale.ROOT)) ? POLISH : ENGLISH;
    }
}
