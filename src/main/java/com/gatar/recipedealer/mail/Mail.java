package com.gatar.recipedealer.mail;

/** One plain-text message to one address. */
public record Mail(String to, String subject, String text) {
}
