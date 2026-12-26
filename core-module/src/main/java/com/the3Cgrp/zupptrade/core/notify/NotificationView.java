package com.the3Cgrp.zupptrade.core.notify;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * A notification as the relay needs it: the alert itself, the trade code it concerns and the
 * owner's email preferences — loaded in one query by {@link OutboxRepository#loadNotification}.
 *
 * @param tradeCode           options {@code trades.trade_code} or futures {@code plan_code}; null for trade-less alerts
 * @param ownerEmail          owner's login email ({@code user_profiles.email})
 * @param ownerNotifyEmail    owner's override address ({@code user_profiles.notify_email}), may be null
 * @param ownerEmailEnabled   owner's switch; false when the owner is unknown
 */
public record NotificationView(UUID id, UUID tradeId, UUID userProfileId,
                               String type, String event, String message, OffsetDateTime createdAt,
                               String tradeCode,
                               String ownerEmail, String ownerNotifyEmail, boolean ownerEmailEnabled) {
}
