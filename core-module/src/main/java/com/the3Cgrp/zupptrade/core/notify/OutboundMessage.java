package com.the3Cgrp.zupptrade.core.notify;

import java.util.List;

/**
 * A rendered, addressed message ready for a channel.
 *
 * @param to       primary recipients (never empty when handed to a channel)
 * @param cc       copy recipients (may be empty)
 * @param subject  one-line summary
 * @param textBody plain-text body
 * @param htmlBody HTML body (values already escaped)
 */
public record OutboundMessage(List<String> to, List<String> cc, String subject,
                              String textBody, String htmlBody) {

    public OutboundMessage {
        to = List.copyOf(to);
        cc = cc == null ? List.of() : List.copyOf(cc);
    }

    /** Comma-joined recipients for the outbox audit column. */
    public String recipientsForAudit() {
        String all = String.join(",", to);
        return cc.isEmpty() ? all : all + " cc:" + String.join(",", cc);
    }
}
