package com.gatar.recipedealer.auth;

import java.util.Locale;
import java.util.regex.Pattern;

import com.gatar.recipedealer.web.ApiException;

/**
 * E-mail addresses of logins (§1): stored as given, compared by a key: lower case, and for Gmail without dots and
 * without the part after {@code +} (aliases of one mailbox), {@code googlemail.com} as {@code gmail.com}.
 */
public final class EmailAddresses {

    private static final Pattern SHAPE = Pattern.compile("[^@\\s]+@[^@\\s.]+(\\.[^@\\s.]+)+");

    private EmailAddresses() {
    }

    /** Stripped; 400 unless it looks like {@code name@domain.tld} and has at most 254 characters. */
    public static String checked(String email) {
        String address = email == null ? "" : email.strip();
        if (address.isEmpty() || address.length() > 254 || !SHAPE.matcher(address).matches()) {
            throw ApiException.badRequest("email must look like name@example.org");
        }
        return address;
    }

    /** The comparison key of an address (see the class comment). */
    public static String key(String email) {
        String address = email.strip().toLowerCase(Locale.ROOT);
        int at = address.lastIndexOf('@');
        String local = address.substring(0, at);
        String domain = address.substring(at + 1);
        if (domain.equals("gmail.com") || domain.equals("googlemail.com")) {
            int plus = local.indexOf('+');
            if (plus >= 0) {
                local = local.substring(0, plus);
            }
            return local.replace(".", "") + "@gmail.com";
        }
        return local + "@" + domain;
    }

    public static String domain(String email) {
        return email.substring(email.lastIndexOf('@') + 1).toLowerCase(Locale.ROOT);
    }

    /**
     * Whether a Google account's address can be trusted to belong to its account holder (§1): a Gmail address, or any
     * address of a Google Workspace account (managed domain, {@code hd}).
     */
    public static boolean trustedGoogleAddress(String emailKey, String hostedDomain) {
        return emailKey.endsWith("@gmail.com") || (hostedDomain != null && !hostedDomain.isBlank());
    }
}
