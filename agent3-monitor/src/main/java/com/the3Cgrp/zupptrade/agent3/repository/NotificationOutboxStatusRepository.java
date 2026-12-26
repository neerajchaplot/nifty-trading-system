package com.the3Cgrp.zupptrade.agent3.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Read-only view of recent email deliveries (notification_outbox joined to notifications) for the
 * operator test endpoint — lets a shell on the VM see SENT / FAILED + the SMTP error without psql.
 */
@Repository
public class NotificationOutboxStatusRepository {

    static final String RECENT_SQL =
            "SELECT n.created_at, n.type, n.event, o.status, o.attempts, o.recipient, o.last_error, " +
            "       o.sent_at, o.claimed_by " +
            "FROM notification_outbox o JOIN notifications n ON n.id = o.notification_id " +
            "WHERE n.created_at >= ? " +
            "ORDER BY n.created_at DESC LIMIT ?";

    private final JdbcTemplate jdbc;

    public NotificationOutboxStatusRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Newest first; {@code since} bounds the window, {@code limit} the row count. */
    public List<Map<String, Object>> recent(Instant since, int limit) {
        return jdbc.query(RECENT_SQL, (rs, i) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("createdAt", toInstant(rs.getTimestamp("created_at")));
            row.put("type", rs.getString("type"));
            row.put("event", rs.getString("event"));
            row.put("status", rs.getString("status"));
            row.put("attempts", rs.getInt("attempts"));
            row.put("recipient", rs.getString("recipient"));
            row.put("lastError", rs.getString("last_error"));
            row.put("sentAt", toInstant(rs.getTimestamp("sent_at")));
            row.put("claimedBy", rs.getString("claimed_by"));
            return row;
        }, Timestamp.from(since), limit);
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }
}
