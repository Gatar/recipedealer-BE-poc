package com.gatar.recipedealer.mail;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.gatar.recipedealer.auth.AuthProperties;
import com.gatar.recipedealer.auth.EmailAddresses;

import jakarta.annotation.PreDestroy;

/**
 * Sends mails in the background (§4: the response time must not tell whether an address has a household), after the
 * current transaction commits. Addresses of the test domain on stage are never sent to (§10: no bounces on the
 * sending subdomain shared with production), only logged with the subject (the login code), for emulator tests.
 */
@Component
public class Mailer {

    private static final Logger log = LoggerFactory.getLogger(Mailer.class);

    private final MailTransport transport;
    private final AuthProperties auth;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    public Mailer(MailTransport transport, AuthProperties auth) {
        this.transport = transport;
        this.auth = auth;
    }

    public void send(Mail mail) {
        if (auth.testAddress(EmailAddresses.key(mail.to()))) {
            // stage only (test tickets on): the whole subject, so an emulator test can type the login code of a test
            // address that has no mailbox; test addresses never belong to a real person
            log.info("Mail to the test domain not sent: {}", mail.forStageTestLog());
            return;
        }
        Runnable task = () -> executor.execute(() -> {
            try {
                transport.deliver(mail);
            } catch (RuntimeException e) {
                log.error("Mail failed ({}): {}", mail.forLog(), e.toString());
            }
        });
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    task.run();
                }
            });
        } else {
            task.run();
        }
    }

    @PreDestroy
    void close() {
        executor.close();
    }
}
