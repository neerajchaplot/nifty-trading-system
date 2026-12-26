package com.the3Cgrp.zupptrade.core.notify;

/** A channel could not deliver a message. The relay retries (with backoff) and then marks FAILED. */
public class NotificationDeliveryException extends RuntimeException {

    public NotificationDeliveryException(String message, Throwable cause) {
        super(message, cause);
    }
}
