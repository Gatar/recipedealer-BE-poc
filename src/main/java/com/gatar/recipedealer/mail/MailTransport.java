package com.gatar.recipedealer.mail;

/** Delivers a message; throws when it could not be handed over. */
public interface MailTransport {

    void deliver(Mail mail);
}
