package com.the3Cgrp.zupptrade.core.notify;

/**
 * One way of delivering an alert to a person.
 *
 * <p>Pattern: <b>Strategy</b>. The {@link OutboxRelay} picks the implementation by
 * {@link ChannelType}; email is the first. WhatsApp, Telegram or push would each be one more
 * implementation — the relay, outbox and AlertService stay unchanged.
 */
public interface NotificationChannel {

    ChannelType type();

    /**
     * False when the channel exists but cannot work (e.g. the SMTP host env var is present but blank,
     * as docker-compose passes unset variables). The relay leaves such a channel out and logs why.
     */
    default boolean isReady() {
        return true;
    }

    /**
     * Delivers the message. Must honour its own timeouts (the relay thread waits on it).
     *
     * @throws NotificationDeliveryException when delivery failed and should be retried
     */
    void send(OutboundMessage message);
}
