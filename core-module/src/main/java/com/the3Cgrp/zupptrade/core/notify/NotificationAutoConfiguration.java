package com.the3Cgrp.zupptrade.core.notify;

import com.the3Cgrp.zupptrade.core.notify.email.EmailChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.javamail.JavaMailSender;

import java.net.InetAddress;
import java.time.Clock;
import java.util.List;

/**
 * Wires the alert-delivery relay. Active only with {@code zupptrade.notify.enabled=true} (env
 * {@code ZUPPTRADE_NOTIFY_ENABLED}) and a JdbcTemplate; the email channel additionally needs
 * {@code spring-boot-starter-mail} on the classpath and a configured {@code spring.mail.host}
 * (which makes Spring Boot create the {@link JavaMailSender}).
 *
 * <p>Queueing is not gated here: {@code AlertService} always writes the outbox row, so alerts raised
 * while delivery is off are simply never sent (the relay later skips them as stale).
 */
@AutoConfiguration(afterName = {
        "org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration",
        "org.springframework.boot.autoconfigure.jdbc.JdbcTemplateAutoConfiguration",
        "org.springframework.boot.mail.autoconfigure.MailSenderAutoConfiguration",
        "org.springframework.boot.autoconfigure.mail.MailSenderAutoConfiguration"})
@ConditionalOnClass(JdbcTemplate.class)
@ConditionalOnBean(JdbcTemplate.class)
@ConditionalOnProperty(prefix = "zupptrade.notify", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(NotificationProperties.class)
public class NotificationAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(NotificationAutoConfiguration.class);

    @Bean
    @ConditionalOnMissingBean
    public OutboxRepository outboxRepository(JdbcTemplate jdbc) {
        return new OutboxRepository(jdbc);
    }

    @Bean
    @ConditionalOnMissingBean
    public RecipientResolver recipientResolver(NotificationProperties props) {
        return new RecipientResolver(props.getEmail());
    }

    @Bean
    @ConditionalOnMissingBean
    public NotificationRenderer notificationRenderer(NotificationProperties props) {
        return new NotificationRenderer(props);
    }

    /**
     * The relay. With no channel available (e.g. {@code spring.mail.host} unset) it still starts but
     * claims nothing, so queued rows wait — and are later skipped as stale.
     */
    @Bean
    @ConditionalOnMissingBean
    public OutboxRelay outboxRelay(OutboxRepository repository, ObjectProvider<NotificationChannel> channels,
                                   RecipientResolver recipients, NotificationRenderer renderer,
                                   NotificationProperties props,
                                   @Value("${zupptrade.notify.instance-name:${spring.application.name:agent}}") String appName) {
        List<NotificationChannel> available = channels.orderedStream()
                .filter(c -> {
                    if (!c.isReady()) log.warn("notify.channel.not_ready channel={} — left out (check its settings)", c.type());
                    return c.isReady();
                })
                .toList();
        if (available.isEmpty()) {
            log.warn("notify.relay.no_channels — zupptrade.notify.enabled=true but no channel is configured "
                    + "(set SPRING_MAIL_HOST / SPRING_MAIL_USERNAME / SPRING_MAIL_PASSWORD). Nothing will be sent.");
        }
        return new OutboxRelay(repository, available, recipients, renderer, props.getRelay(),
                instanceId(appName), Clock.systemUTC());
    }

    /** Email channel — only when Jakarta Mail is on the classpath and Boot built a JavaMailSender. */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "org.springframework.mail.javamail.JavaMailSender")
    static class EmailChannelConfiguration {

        @Bean
        @ConditionalOnMissingBean(EmailChannel.class)
        @ConditionalOnBean(JavaMailSender.class)
        public EmailChannel emailChannel(JavaMailSender mailSender, NotificationProperties props) {
            return new EmailChannel(mailSender, props.getEmail().getFrom());
        }
    }

    /** {@code agent3-monitor@vm-host} — written to notification_outbox.claimed_by. */
    static String instanceId(String appName) {
        String host;
        try {
            host = InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            host = "unknown";
        }
        String id = appName + "@" + host;
        return id.length() <= 100 ? id : id.substring(0, 100);
    }
}
