package com.the3Cgrp.zupptrade.core.notify;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Decides who receives an alert email.
 *
 * <ul>
 *   <li><b>Owner known and opted in</b> → their {@code notify_email}, else their login email.</li>
 *   <li><b>No owner</b> (system alert, or a trade we cannot attribute) → the admin recipients.</li>
 *   <li><b>CRITICAL</b> with {@code cc-admin-on-critical} → admins are copied, whoever owns it. If the
 *       owner opted out or has no address, the admins become the primary recipients instead.</li>
 *   <li>Nobody left → empty result; the relay records the row as SKIPPED.</li>
 * </ul>
 */
public class RecipientResolver {

    /** Resolved addresses. {@code to} empty means "do not send". */
    public record Recipients(List<String> to, List<String> cc) {
        public boolean isEmpty() { return to.isEmpty(); }
    }

    private final NotificationProperties.Email props;

    public RecipientResolver(NotificationProperties.Email props) {
        this.props = props;
    }

    public Recipients resolve(NotificationView n) {
        Set<String> admins = new LinkedHashSet<>();
        for (String a : props.getAdminRecipients()) {
            if (!isBlank(a)) admins.add(a.trim());
        }

        Set<String> to = new LinkedHashSet<>();
        if (n.userProfileId() == null) {
            to.addAll(admins);
        } else if (n.ownerEmailEnabled()) {
            String addr = !isBlank(n.ownerNotifyEmail()) ? n.ownerNotifyEmail() : n.ownerEmail();
            if (!isBlank(addr)) to.add(addr.trim());
        }

        Set<String> cc = new LinkedHashSet<>();
        if ("CRITICAL".equals(n.type()) && props.isCcAdminOnCritical()) {
            for (String a : admins) {
                if (!containsIgnoreCase(to, a)) cc.add(a);
            }
        }
        if (to.isEmpty() && !cc.isEmpty()) {   // owner opted out / no address: admins still get criticals
            to.addAll(cc);
            cc.clear();
        }
        return new Recipients(new ArrayList<>(to), new ArrayList<>(cc));
    }

    private static boolean containsIgnoreCase(Set<String> set, String value) {
        return set.stream().anyMatch(s -> s.equalsIgnoreCase(value));
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
