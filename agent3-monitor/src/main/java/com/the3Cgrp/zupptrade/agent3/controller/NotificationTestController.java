package com.the3Cgrp.zupptrade.agent3.controller;

import com.the3Cgrp.zupptrade.agent3.repository.NotificationOutboxStatusRepository;
import com.the3Cgrp.zupptrade.core.alert.AlertService;
import com.the3Cgrp.zupptrade.core.security.OwnershipGuard;
import com.the3Cgrp.zupptrade.core.security.UserIdentityFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Operator endpoints to verify email alerts end to end without waiting for a real trade event.
 * Nothing here touches a trade, an order or the critical_alerts cards — it only queues notifications.
 *
 * <ul>
 *   <li>{@code POST /api/v1/agent3/notifications/test} — one INFO test email.</li>
 *   <li>{@code POST /api/v1/agent3/notifications/simulate} — one email per trade-trigger alert type
 *       (entry, slippage, T1 watch, readjust, exit, exit completed, exit failed, futures), each body
 *       marked [SIMULATION]. Uses the real event names so the subjects and tags look like real ones.</li>
 *   <li>{@code GET /api/v1/agent3/notifications/outbox?since=&limit=} — recent delivery status
 *       (SENT / FAILED + SMTP error).</li>
 * </ul>
 *
 * <p>Who may call: an <b>admin</b> logged in through the UI (emails go to that admin), or an
 * <b>internal caller</b> with a valid {@code X-API-Key} — e.g. scripts/test-email-alerts.sh on the VM,
 * which the public edge cannot impersonate because nginx strips the header. An internal call goes to
 * the {@code X-User-Id} profile if one is sent, else to ZUPPTRADE_NOTIFY_ADMIN_RECIPIENTS.
 * Anonymous → 401, non-admin user → 403.
 */
@RestController
@RequestMapping("/api/v1/agent3/notifications")
public class NotificationTestController {

    private static final Logger log = LoggerFactory.getLogger(NotificationTestController.class);

    static final String SIM = "[SIMULATION — not a real trade] ";
    private static final int MAX_LIMIT = 50;

    /** One sample per trade-trigger alert: type, event, body. */
    record Sample(String type, String event, String message) {}

    static final List<Sample> SCENARIO = List.of(
            new Sample("INFO", "entry_filled",
                    "Trade SIM-0001 entry filled — BULL_PUT_SPREAD, 2 lots, net premium ₹23.20/unit "
                            + "(expected ₹23.50). Trade is ACTIVE and being monitored."),
            new Sample("WARNING", "slippage_alert",
                    "Trade SIM-0001 slippage — net premium ₹20.80/unit is more than 10% below the "
                            + "expected ₹23.50. The trade is still live."),
            new Sample("WARNING", "t1_watch",
                    "Trade SIM-0001 entered T1 WATCH — Nifty 23,900 is within 150 pts of the short strike "
                            + "23,750 (P&L ₹-1,250.00). Holding; the position is being watched closely."),
            new Sample("WARNING", "readjust_triggered",
                    "Trade SIM-0001 hit T2 READJUST — Nifty 23,825 is within 75 pts of the short strike "
                            + "(P&L ₹-3,400.00). Exiting and looking for a re-entry."),
            new Sample("WARNING", "exit_triggered",
                    "Trade SIM-0001 EXIT triggered — Nifty breached the short strike 23,750 "
                            + "(P&L ₹-6,100.00). Closing all legs at market."),
            new Sample("INFO", "exit_completed",
                    "Trade SIM-0001 closed — reason T3_EXIT. Realised P&L ₹-6,050.00."),
            new Sample("CRITICAL", "exit_failed",
                    "Trade SIM-0001 EXIT FAILED — the exit order was rejected by the broker. "
                            + "MANUAL INTERVENTION REQUIRED. (Simulated: no card is created in the UI.)"),
            new Sample("INFO", "futures_entry_confirmed",
                    "Futures plan SIM-F001 entry confirmed — LONG at 23,912.50 (planned 23,905.00), "
                            + "stop 23,860.00."),
            new Sample("INFO", "futures_invalidated",
                    "Futures plan SIM-F001 invalidated — price never touched the entry zone before the "
                            + "14:45 cutoff. No order was placed."));

    private final AlertService alertService;
    private final OwnershipGuard guard;
    private final NotificationOutboxStatusRepository statusRepository;
    private final boolean deliveryEnabled;

    public NotificationTestController(AlertService alertService, OwnershipGuard guard,
                                      NotificationOutboxStatusRepository statusRepository,
                                      @Value("${zupptrade.notify.enabled:false}") String deliveryEnabled) {
        this.alertService = alertService;
        this.guard = guard;
        this.statusRepository = statusRepository;
        // String, not boolean: a blank env var (docker-compose passes unset ones as "") must not fail startup.
        this.deliveryEnabled = Boolean.parseBoolean(deliveryEnabled == null ? null : deliveryEnabled.trim());
    }

    @PostMapping("/test")
    public ResponseEntity<Map<String, Object>> sendTest(HttpServletRequest request) {
        UUID recipient = authorize(request);
        Instant queuedAt = Instant.now();
        alertService.notifyOnly("INFO", recipient, "test_email",
                "This is a test alert from ZuppTrade. If you can read this, email alerts are working: "
                        + "trade events (entry, T1 watch, readjust, exit, failures) will arrive like this.");
        log.info("agent3.notifications.test_queued recipientProfileId={} deliveryEnabled={}", recipient, deliveryEnabled);
        return accepted(1, recipient, queuedAt);
    }

    @PostMapping("/simulate")
    public ResponseEntity<Map<String, Object>> simulate(HttpServletRequest request) {
        UUID recipient = authorize(request);
        Instant queuedAt = Instant.now();
        for (Sample s : SCENARIO) {
            alertService.notifyOnly(s.type(), recipient, s.event(), SIM + s.message());
        }
        log.info("agent3.notifications.simulation_queued count={} recipientProfileId={} deliveryEnabled={}",
                SCENARIO.size(), recipient, deliveryEnabled);
        return accepted(SCENARIO.size(), recipient, queuedAt);
    }

    @GetMapping("/outbox")
    public Map<String, Object> outbox(HttpServletRequest request,
                                      @RequestParam(required = false) String since,
                                      @RequestParam(defaultValue = "20") int limit) {
        authorize(request);
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "limit must be 1.." + MAX_LIMIT);
        }
        Instant from;
        try {
            from = since == null || since.isBlank() ? Instant.now().minus(Duration.ofDays(1)) : Instant.parse(since.trim());
        } catch (DateTimeParseException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "since must be an ISO-8601 instant, e.g. 2026-12-26T10:00:00Z");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("deliveryEnabled", deliveryEnabled);
        body.put("rows", statusRepository.recent(from, limit));
        return body;
    }

    /**
     * Returns the profile to address (null = admin recipients). Internal key → the forwarded
     * X-User-Id or null; otherwise the caller must be a logged-in admin and receives it themselves.
     */
    private UUID authorize(HttpServletRequest request) {
        if (UserIdentityFilter.isInternalCaller(request)) {
            return guard.currentProfileIdOrNull();
        }
        UUID caller = guard.requireProfileId();          // 401 when anonymous
        if (!guard.isAdmin()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Admin only");
        }
        return caller;
    }

    private ResponseEntity<Map<String, Object>> accepted(int count, UUID recipient, Instant queuedAt) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("queued", count);
        body.put("recipient", recipient == null ? "admin recipients (ZUPPTRADE_NOTIFY_ADMIN_RECIPIENTS)"
                                                : "profile " + recipient + " (notify_email, else login email)");
        body.put("queuedAt", queuedAt.toString());
        body.put("deliveryEnabled", deliveryEnabled);
        body.put("note", deliveryEnabled
                ? "Queued; the relay in Agent 3 or Agent 5 sends within ~10-30 seconds. Check GET /outbox?since=" + queuedAt
                : "Queued, but ZUPPTRADE_NOTIFY_ENABLED is not true in this agent — Agent 5 may still send if it is on there.");
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(body);
    }
}
