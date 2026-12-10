package com.gatar.recipedealer.mail;

/** One plain-text message to one address. */
public record Mail(String to, String subject, String text) {

    /**
     * How the mail appears in logs: the address with its local part shortened and the subject without digits. Login
     * codes are in the subject (shown in the phone's notification), so a log line with them would let anyone who
     * reads the logs log in; the text (codes, revert links) is never logged.
     */
    public String forLog() {
        int at = to.indexOf('@');
        String address = at > 0 ? to.charAt(0) + "…" + to.substring(at) : "…";
        return "to " + address + ", subject " + subject.replaceAll("\\d", "•");
    }
}
