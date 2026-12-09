package com.gatar.recipedealer.mail;

import java.util.Properties;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSenderImpl;

import com.gatar.recipedealer.auth.DomainCheck;

@Configuration
@EnableConfigurationProperties(MailProperties.class)
public class MailConfig {

    private static final Logger log = LoggerFactory.getLogger(MailConfig.class);

    /** SMTP with STARTTLS when a host is configured; otherwise mails are only logged (never their text: codes). */
    @Bean
    MailTransport mailTransport(MailProperties properties) {
        if (!properties.configured()) {
            log.warn("recipedealer.mail.host is not set: e-mails are not sent");
            return mail -> log.info("Mail not sent (no SMTP host): to {}, subject {}", mail.to(), mail.subject());
        }
        var sender = new JavaMailSenderImpl();
        sender.setHost(properties.host());
        sender.setPort(properties.port());
        sender.setUsername(properties.username());
        sender.setPassword(properties.password());
        sender.setDefaultEncoding("UTF-8");
        Properties smtp = sender.getJavaMailProperties();
        smtp.put("mail.smtp.auth", "true");
        smtp.put("mail.smtp.starttls.enable", "true");
        smtp.put("mail.smtp.starttls.required", "true");
        smtp.put("mail.smtp.connectiontimeout", "10000");
        smtp.put("mail.smtp.timeout", "10000");
        smtp.put("mail.smtp.writetimeout", "10000");
        return mail -> {
            var message = new SimpleMailMessage();
            message.setFrom(properties.from());
            message.setTo(mail.to());
            message.setSubject(properties.subjectPrefix() + mail.subject());
            message.setText(mail.text());
            sender.send(message);
        };
    }

    @Bean
    DomainCheck domainCheck() {
        return new DomainCheck();
    }
}
