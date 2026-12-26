package com.the3Cgrp.zupptrade.core.notify;

import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * SQL for the {@code notification_outbox} relay (V130). JdbcTemplate, no JPA — every statement is a
 * single autocommit statement, so no transaction is ever held while a message is being sent.
 *
 * <p>Concurrency: {@link #claimBatch} uses {@code FOR UPDATE SKIP LOCKED}, so the relays in Agent 3
 * and Agent 5 can poll at the same time and each row is claimed by exactly one of them. Every state
 * change after the claim is guarded on {@code claimed_by = me AND status = 'SENDING'}: if this relay's
 * lease expired and another relay re-claimed the row, our late update is a no-op.
 */
public class OutboxRepository {

    /** A row this relay now owns until its lease expires. */
    public record ClaimedRow(UUID id, UUID notificationId, ChannelType channel, int attempts) {}

    static final String CLAIM_SQL =
            "UPDATE notification_outbox " +
            "   SET status = 'SENDING', claimed_by = ?, " +
            "       claimed_until = NOW() + (? * INTERVAL '1 second'), attempts = attempts + 1 " +
            " WHERE id IN (SELECT id FROM notification_outbox " +
            "               WHERE channel = ? " +
            "                 AND ((status = 'PENDING' AND next_attempt_at <= NOW()) " +
            "                   OR (status = 'SENDING' AND claimed_until < NOW())) " +
            "               ORDER BY created_at " +
            "               LIMIT ? " +
            "               FOR UPDATE SKIP LOCKED) " +
            "RETURNING id, notification_id, channel, attempts";

    static final String LOAD_SQL =
            "SELECT n.id, n.trade_id, n.user_profile_id, n.type, n.event, n.message, n.created_at, " +
            "       COALESCE(t.trade_code, f.plan_code) AS trade_code, " +
            "       up.email, up.notify_email, COALESCE(up.notify_email_enabled, FALSE) AS notify_email_enabled " +
            "  FROM notifications n " +
            "  LEFT JOIN trades t               ON t.id = n.trade_id " +
            "  LEFT JOIN trade_future_ledger f  ON f.id = n.trade_id " +
            "  LEFT JOIN user_profiles up       ON up.id = n.user_profile_id " +
            " WHERE n.id = ?";

    private static final String OWNED = " WHERE id = ? AND claimed_by = ? AND status = 'SENDING'";

    private final JdbcTemplate jdbc;

    public OutboxRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Claims up to {@code batchSize} due rows of one channel for {@code owner}. */
    public List<ClaimedRow> claimBatch(String owner, ChannelType channel, Duration lease, int batchSize) {
        return jdbc.query(CLAIM_SQL,
                (rs, i) -> new ClaimedRow(
                        rs.getObject("id", UUID.class),
                        rs.getObject("notification_id", UUID.class),
                        ChannelType.valueOf(rs.getString("channel")),
                        rs.getInt("attempts")),
                owner, lease.toSeconds(), channel.name(), batchSize);
    }

    /** The notification behind an outbox row, with its trade code and owner's email settings. */
    public Optional<NotificationView> loadNotification(UUID notificationId) {
        List<NotificationView> rows = jdbc.query(LOAD_SQL,
                (rs, i) -> new NotificationView(
                        rs.getObject("id", UUID.class),
                        rs.getObject("trade_id", UUID.class),
                        rs.getObject("user_profile_id", UUID.class),
                        rs.getString("type"),
                        rs.getString("event"),
                        rs.getString("message"),
                        rs.getObject("created_at", OffsetDateTime.class),
                        rs.getString("trade_code"),
                        rs.getString("email"),
                        rs.getString("notify_email"),
                        rs.getBoolean("notify_email_enabled")),
                notificationId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    public void markSent(UUID id, String owner, String recipient) {
        jdbc.update("UPDATE notification_outbox SET status = 'SENT', sent_at = NOW(), recipient = ?, " +
                    "last_error = NULL, claimed_until = NULL" + OWNED,
                recipient, id, owner);
    }

    /** Back to PENDING, due again after {@code delay}. */
    public void scheduleRetry(UUID id, String owner, String error, Duration delay) {
        jdbc.update("UPDATE notification_outbox SET status = 'PENDING', last_error = ?, claimed_by = NULL, " +
                    "claimed_until = NULL, next_attempt_at = NOW() + (? * INTERVAL '1 second')" + OWNED,
                truncate(error), delay.toSeconds(), id, owner);
    }

    public void markFailed(UUID id, String owner, String error) {
        jdbc.update("UPDATE notification_outbox SET status = 'FAILED', last_error = ?, claimed_until = NULL" + OWNED,
                truncate(error), id, owner);
    }

    /** Not sent on purpose (stale, opted out, no address) — recorded with the reason. */
    public void markSkipped(UUID id, String owner, String reason) {
        jdbc.update("UPDATE notification_outbox SET status = 'SKIPPED', last_error = ?, claimed_until = NULL" + OWNED,
                truncate(reason), id, owner);
    }

    private static String truncate(String s) {
        if (s == null) return null;
        return s.length() <= 2000 ? s : s.substring(0, 2000);
    }
}
