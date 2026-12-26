package com.the3Cgrp.zupptrade.core.notify.email;

import com.the3Cgrp.zupptrade.core.notify.NotificationDeliveryException;
import com.the3Cgrp.zupptrade.core.notify.OutboundMessage;
import jakarta.mail.Message;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSenderImpl;

import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** EmailChannel against a mocked JavaMailSender — builds a real MimeMessage, never touches SMTP. */
class EmailChannelTest {

    private static final OutboundMessage MSG = new OutboundMessage(
            List.of("trader@example.com"), List.of("admin@example.com"),
            "[EXIT] T-20261229-0002 · Exit completed", "plain body", "<p>html body</p>");

    private JavaMailSenderImpl sender(String username) {
        JavaMailSenderImpl s = mock(JavaMailSenderImpl.class);
        when(s.createMimeMessage()).thenReturn(new MimeMessage(Session.getInstance(new Properties())));
        when(s.getUsername()).thenReturn(username);
        return s;
    }

    @Test
    void send_buildsMultipartMessageWithHeaders() throws Exception {
        JavaMailSenderImpl s = sender("alerts@example.com");
        EmailChannel channel = new EmailChannel(s, "ZuppTrade Alerts <alerts@example.com>");

        channel.send(MSG);

        ArgumentCaptor<MimeMessage> captor = ArgumentCaptor.forClass(MimeMessage.class);
        verify(s).send(captor.capture());
        MimeMessage m = captor.getValue();
        assertThat(m.getSubject()).isEqualTo("[EXIT] T-20261229-0002 · Exit completed");
        assertThat(m.getFrom()[0].toString()).contains("alerts@example.com").contains("ZuppTrade Alerts");
        assertThat(m.getRecipients(Message.RecipientType.TO)[0].toString()).isEqualTo("trader@example.com");
        assertThat(m.getRecipients(Message.RecipientType.CC)[0].toString()).isEqualTo("admin@example.com");
        m.saveChanges();
        assertThat(m.getContentType()).startsWith("multipart/mixed");
    }

    @Test
    void blankFrom_fallsBackToSmtpUsername() throws Exception {
        JavaMailSenderImpl s = sender("alerts@example.com");

        new EmailChannel(s, " ").send(MSG);

        ArgumentCaptor<MimeMessage> captor = ArgumentCaptor.forClass(MimeMessage.class);
        verify(s).send(captor.capture());
        assertThat(captor.getValue().getFrom()[0].toString()).isEqualTo("alerts@example.com");
    }

    @Test
    void isReady_onlyWithARealHost() {
        JavaMailSenderImpl withHost = sender("alerts@example.com");
        when(withHost.getHost()).thenReturn("smtp.gmail.com");
        JavaMailSenderImpl blankHost = sender("alerts@example.com");
        when(blankHost.getHost()).thenReturn("");

        assertThat(new EmailChannel(withHost, null).isReady()).isTrue();
        assertThat(new EmailChannel(blankHost, null).isReady()).isFalse();
    }

    @Test
    void smtpFailure_isWrappedForRetry() {
        JavaMailSenderImpl s = sender("alerts@example.com");
        doThrow(new MailSendException("535 Username and Password not accepted"))
                .when(s).send(any(MimeMessage.class));

        assertThatThrownBy(() -> new EmailChannel(s, null).send(MSG))
                .isInstanceOf(NotificationDeliveryException.class)
                .hasMessageContaining("535");
    }
}
