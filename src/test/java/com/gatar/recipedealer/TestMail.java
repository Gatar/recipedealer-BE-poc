package com.gatar.recipedealer;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.gatar.recipedealer.mail.Mail;
import com.gatar.recipedealer.mail.MailTransport;

/** Records mails instead of sending them; mails go out after commit on another thread, so readers wait a little. */
public class TestMail implements MailTransport {

    private static final Pattern CODE = Pattern.compile("\\b(\\d{6})\\b");
    private static final Pattern REVERT = Pattern.compile("/revert#([A-Za-z0-9_-]+)");

    private final List<Mail> sent = new CopyOnWriteArrayList<>();

    @Override
    public void deliver(Mail mail) {
        sent.add(mail);
    }

    public List<Mail> to(String address) {
        return sent.stream().filter(m -> m.to().equalsIgnoreCase(address)).toList();
    }

    /** Waits up to 5 s for the {@code n}-th mail (1-based) to the address. */
    public Mail await(String address, int n) {
        Instant until = Instant.now().plus(Duration.ofSeconds(5));
        while (Instant.now().isBefore(until)) {
            List<Mail> mails = to(address);
            if (mails.size() >= n) {
                return mails.get(n - 1);
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        throw new AssertionError("no mail #" + n + " to " + address + " (got " + to(address).size() + ")");
    }

    /** The code of the latest mail to the address after {@code n} mails arrived. */
    public String code(String address, int n) {
        Matcher m = CODE.matcher(await(address, n).text());
        if (!m.find()) {
            throw new AssertionError("no code in the mail to " + address);
        }
        return m.group(1);
    }

    /** The "To nie ja" token of the {@code n}-th mail to the address; null when the mail has no link. */
    public String revertToken(String address, int n) {
        Matcher m = REVERT.matcher(await(address, n).text());
        return m.find() ? m.group(1) : null;
    }
}
