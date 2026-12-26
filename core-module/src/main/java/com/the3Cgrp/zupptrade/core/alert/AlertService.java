package com.the3Cgrp.zupptrade.core.alert;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Map;
import java.util.UUID;

/**
 * Writes user-facing alerts to the notifications table — and, in the same SQL statement, the
 * matching {@code notification_outbox} row that the email relay delivers (transactional outbox,
 * see {@code core.notify.OutboxRelay}).
 *
 * <p>All agents share this service — each has its own Spring context but all write to the same
 * PostgreSQL tables. Because the write is one statement executed through the caller's JdbcTemplate,
 * it joins the caller's transaction when there is one: a business change that rolls back never
 * produces an email, and an alert is never half-written (notification without outbox row).
 *
 * <p>Owner: the alert's {@code user_profile_id} is resolved in SQL from the trade it concerns — an
 * options trade ({@code trades}) or a futures plan ({@code trade_future_ledger}) — so callers do not
 * have to pass it. {@link #infoForUser} sets it explicitly for alerts with no trade.
 *
 * <p>Dedupe: alerts that a 5-minute loop would otherwise raise every cycle (first T1 WATCH, exit
 * retries) pass a {@code dedupeKey}; a repeat insert with the same key is silently ignored.
 *
 * <p>Never throws. Alert failures are logged and swallowed so a notifications DB issue never
 * cascades into a trading failure.
 */
public class AlertService {

    private static final Logger log = LoggerFactory.getLogger(AlertService.class);

    /** Outbox channel every alert is queued for. */
    static final String CHANNEL_EMAIL = "EMAIL";

    /**
     * Data-modifying CTE: insert the notification (owner resolved, dedupe honoured), then the outbox
     * row for whatever was actually inserted — nothing is queued when the dedupe key already exists.
     */
    static final String INSERT_SQL =
            "WITH n AS ( " +
            "  INSERT INTO notifications (trade_id, user_profile_id, type, event, message, dedupe_key) " +
            "  VALUES (?, COALESCE(CAST(? AS UUID), " +
            "                      (SELECT user_profile_id FROM trades WHERE id = CAST(? AS UUID)), " +
            "                      (SELECT user_profile_id FROM trade_future_ledger WHERE id = CAST(? AS UUID))), " +
            "          ?, ?, ?, ?) " +
            "  ON CONFLICT (dedupe_key) WHERE dedupe_key IS NOT NULL DO NOTHING " +
            "  RETURNING id ) " +
            "INSERT INTO notification_outbox (notification_id, channel) SELECT id, ? FROM n";

    private final JdbcTemplate         jdbc;
    private final CriticalAlertService criticalAlertService;

    public AlertService(JdbcTemplate jdbc, CriticalAlertService criticalAlertService) {
        this.jdbc                 = jdbc;
        this.criticalAlertService = criticalAlertService;
    }

    /**
     * Write a CRITICAL alert — requires immediate user attention (exit failed, rollback failed,
     * manual intervention). Goes to BOTH the notifications feed AND the critical_alerts table
     * (the user-actionable card): every critical failure, from any agent, lands in critical_alerts.
     */
    public void critical(UUID tradeId, String event, String message) {
        critical(tradeId, event, message, null);
    }

    /**
     * CRITICAL with a dedupe key: the notification/email is sent once per key, but the critical_alerts
     * card is still recorded on every call (unchanged behaviour — the card is the audit of each failure).
     */
    public void critical(UUID tradeId, String event, String message, String dedupeKey) {
        write(tradeId, null, "CRITICAL", event, message, dedupeKey);
        criticalAlertService.record(tradeId, message != null ? message : event,
                Map.of("event", event, "message", message != null ? message : ""));
    }

    /** Write a WARNING alert — elevated risk, user should review (slippage, T2 threshold hit). */
    public void warning(UUID tradeId, String event, String message) {
        warning(tradeId, event, message, null);
    }

    /** WARNING, sent at most once per {@code dedupeKey}. */
    public void warning(UUID tradeId, String event, String message, String dedupeKey) {
        write(tradeId, null, "WARNING", event, message, dedupeKey);
    }

    /** Write an INFO alert — informational (position externally closed, VIX normalised). */
    public void info(UUID tradeId, String event, String message) {
        info(tradeId, event, message, null);
    }

    /** INFO, sent at most once per {@code dedupeKey}. */
    public void info(UUID tradeId, String event, String message, String dedupeKey) {
        write(tradeId, null, "INFO", event, message, dedupeKey);
    }

    /** INFO addressed to a user directly (no trade) — e.g. the "send test email" endpoint. */
    public void infoForUser(UUID userProfileId, String event, String message) {
        write(null, userProfileId, "INFO", event, message, null);
    }

    /**
     * Queue a notification (and its email) of any level WITHOUT the critical_alerts card — for test and
     * simulation traffic only, so a simulated CRITICAL never shows up as an actionable card in the UI.
     * {@code userProfileId} null → delivered to the configured admin recipients.
     *
     * @throws IllegalArgumentException when {@code type} is not INFO, WARNING or CRITICAL (caller bug)
     */
    public void notifyOnly(String type, UUID userProfileId, String event, String message) {
        if (!"INFO".equals(type) && !"WARNING".equals(type) && !"CRITICAL".equals(type)) {
            throw new IllegalArgumentException("Unknown alert type: " + type);
        }
        write(null, userProfileId, type, event, message, null);
    }

    private void write(UUID tradeId, UUID ownerProfileId, String type, String event, String message,
                       String dedupeKey) {
        try {
            int queued = jdbc.update(INSERT_SQL,
                    tradeId, ownerProfileId, tradeId, tradeId,
                    type, event, message, dedupeKey,
                    CHANNEL_EMAIL);
            if (queued == 0 && dedupeKey != null) {
                log.debug("alert.deduped type={} event={} tradeId={} dedupeKey={}", type, event, tradeId, dedupeKey);
                return;
            }
            log.info("alert.written type={} event={} tradeId={}", type, event, tradeId);
        } catch (Exception e) {
            log.error("alert.write.failed type={} event={} tradeId={} error={}",
                    type, event, tradeId, e.getMessage());
        }
    }
}
