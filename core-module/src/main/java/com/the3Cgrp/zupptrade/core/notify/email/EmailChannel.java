package com.the3Cgrp.zupptrade.core.notify.email;

import com.the3Cgrp.zupptrade.core.notify.ChannelType;
import com.the3Cgrp.zupptrade.core.notify.NotificationChannel;
import com.the3Cgrp.zupptrade.core.notify.NotificationDeliveryException;
import com.the3Cgrp.zupptrade.core.notify.OutboundMessage;
import jakarta.mail.internet.MimeMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.javamail.MimeMessageHelper;

/**
 * Email over SMTP via Spring's {@link JavaMailSender} (host, port, credentials and the 10 s
 * connect/read/write timeouts come from {@code spring.mail.*}). Sends a multipart message with a
 * plain-text and an HTML part.
 *
 * <p>From: {@code zupptrade.notify.email.from}; when blank, the SMTP username (Gmail rejects a From
 * address that is not the account or one of its aliases).
 */
public class EmailChannel implements NotificationChannel {

    private final JavaMailSender mailSender;
    private final String from;

    public EmailChannel(JavaMailSender mailSender, String configuredFrom) {
        this.mailSender = mailSender;
        this.from = resolveFrom(mailSender, configuredFrom);
    }

    @Override
    public ChannelType type() {
        return ChannelType.EMAIL;
    }

    /** Ready only when Spring Boot's sender has a real host (a blank SPRING_MAIL_HOST still creates one). */
    @Override
    public boolean isReady() {
        return !(mailSender instanceof JavaMailSenderImpl impl) || (impl.getHost() != null && !impl.getHost().isBlank());
    }

    @Override
    public void send(OutboundMessage message) {
        try {
            MimeMessage mime = mailSender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(mime, true, "UTF-8");
            if (from != null) helper.setFrom(from);
            helper.setTo(message.to().toArray(String[]::new));
            if (!message.cc().isEmpty()) helper.setCc(message.cc().toArray(String[]::new));
            helper.setSubject(message.subject());
            helper.setText(message.textBody(), message.htmlBody());
            mailSender.send(mime);
        } catch (Exception e) {
            // MailException (connect/auth/timeout) or MessagingException (bad address) — the relay retries.
            throw new NotificationDeliveryException("Email send failed: " + e.getMessage(), e);
        }
    }

    private static String resolveFrom(JavaMailSender sender, String configured) {
        if (configured != null && !configured.isBlank()) return configured.trim();
        if (sender instanceof JavaMailSenderImpl impl && impl.getUsername() != null && !impl.getUsername().isBlank()) {
            return impl.getUsername();
        }
        return null;
    }
}
