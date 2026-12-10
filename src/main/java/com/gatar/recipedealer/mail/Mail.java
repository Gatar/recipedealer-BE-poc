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

    /**
     * Only for an address of the stage test domain ({@code AuthProperties.testAddress}): the address and the whole
     * subject with the login code, so an emulator test can type the code of an address without a mailbox. Test
     * addresses never belong to a real person; production has no test domain.
     */
    public String forStageTestLog() {
        return "to " + to + ", subject " + subject;
    }
}
