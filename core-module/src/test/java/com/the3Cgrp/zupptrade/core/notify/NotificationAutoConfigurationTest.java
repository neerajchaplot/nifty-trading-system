package com.the3Cgrp.zupptrade.core.notify;

import com.the3Cgrp.zupptrade.core.notify.email.EmailChannel;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.mail.autoconfigure.MailSenderAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** Wiring: nothing without the switch; relay + email channel when enabled and SMTP is configured. */
class NotificationAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(MailSenderAutoConfiguration.class,
                    NotificationAutoConfiguration.class))
            .withBean(JdbcTemplate.class, () -> mock(JdbcTemplate.class))
            // keep the relay thread from polling the mock during these tests
            .withPropertyValues("zupptrade.notify.relay.initial-delay=PT1H");

    @Test
    void disabledByDefault_noRelay() {
        runner.run(ctx -> {
            assertThat(ctx).doesNotHaveBean(OutboxRelay.class);
            assertThat(ctx).doesNotHaveBean(EmailChannel.class);
        });
    }

    @Test
    void enabledWithSmtpHost_createsRelayAndEmailChannel() {
        runner.withPropertyValues(
                        "zupptrade.notify.enabled=true",
                        "spring.mail.host=smtp.example.com",
                        "spring.mail.username=alerts@example.com",
                        "zupptrade.notify.email.admin-recipients=admin@example.com,ops@example.com",
                        "zupptrade.notify.relay.backoff=PT15S,PT1M")
                .run(ctx -> {
                    assertThat(ctx).hasSingleBean(OutboxRelay.class);
                    assertThat(ctx).hasSingleBean(EmailChannel.class);
                    assertThat(ctx).hasSingleBean(OutboxRepository.class);
                    NotificationProperties p = ctx.getBean(NotificationProperties.class);
                    assertThat(p.getEmail().getAdminRecipients()).containsExactly("admin@example.com", "ops@example.com");
                    assertThat(p.getRelay().getBackoff()).containsExactly(Duration.ofSeconds(15), Duration.ofMinutes(1));
                    assertThat(ctx.getBean(OutboxRelay.class).isRunning()).isTrue();
                });
    }

    @Test
    void enabledWithoutSmtpHost_relayButNoEmailChannel() {
        runner.withPropertyValues("zupptrade.notify.enabled=true")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(OutboxRelay.class);
                    assertThat(ctx).doesNotHaveBean(EmailChannel.class);
                });
    }

    @Test
    void blankSmtpHost_fromDockerCompose_channelLeftOutOfRelay() {
        // docker-compose passes an unset SPRING_MAIL_HOST as "" — Boot still builds a sender for it.
        runner.withPropertyValues("zupptrade.notify.enabled=true", "spring.mail.host=",
                        "zupptrade.notify.email.admin-recipients=")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(OutboxRelay.class);
                    assertThat(ctx.getBean(NotificationProperties.class).getEmail().getAdminRecipients()).isEmpty();
                    if (ctx.containsBean("emailChannel")) {
                        assertThat(ctx.getBean(EmailChannel.class).isReady()).isFalse();
                    }
                });
    }

    @Test
    void instanceId_isAppAtHost_andBounded() {
        assertThat(NotificationAutoConfiguration.instanceId("agent3-monitor")).startsWith("agent3-monitor@");
        assertThat(NotificationAutoConfiguration.instanceId("x".repeat(200))).hasSize(100);
    }
}
