package com.the3Cgrp.zupptrade.core.notify;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

/** Builders for notify tests. */
final class NotifyTestData {

    static final OffsetDateTime NOW = OffsetDateTime.of(2026, 12, 29, 9, 17, 0, 0, ZoneOffset.UTC); // 14:47 IST

    private NotifyTestData() {}

    static NotificationView view(String type, String event, UUID owner, String email,
                                 String notifyEmail, boolean enabled) {
        return new NotificationView(UUID.randomUUID(), UUID.randomUUID(), owner, type, event,
                "Trade T-20261229-0002 exit FAILED — position may still be open.", NOW,
                "T-20261229-0002", email, notifyEmail, enabled);
    }

    static NotificationView ownedBy(String type, String event) {
        return view(type, event, UUID.randomUUID(), "trader@example.com", null, true);
    }

    static NotificationProperties props(String... admins) {
        NotificationProperties p = new NotificationProperties();
        p.getEmail().setAdminRecipients(new java.util.ArrayList<>(java.util.List.of(admins)));
        return p;
    }
}
