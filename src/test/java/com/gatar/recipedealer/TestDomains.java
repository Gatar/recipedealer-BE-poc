package com.gatar.recipedealer;

import com.gatar.recipedealer.auth.DomainCheck;

/** No DNS in tests: every domain accepts mail except those ending in {@code .invalid}. */
public class TestDomains extends DomainCheck {

    @Override
    public boolean acceptsMail(String domain) {
        return !domain.endsWith(".invalid");
    }
}
