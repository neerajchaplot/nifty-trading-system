package com.the3Cgrp.zupptrade.core.notify;

import com.the3Cgrp.zupptrade.core.notify.OutboxRepository.ClaimedRow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static net.logstash.logback.argument.StructuredArguments.kv;

/**
 * Delivers queued alerts: the relay half of the transactional outbox.
 *
 * <p>Each poll: claim due rows ({@link OutboxRepository#claimBatch}, SKIP LOCKED) → for each row load
 * the notification → skip if stale or nobody to send to → render → send through the channel → mark
 * SENT, or retry with backoff, or FAILED after {@code max-attempts}. Every row is handled on its own;
 * one bad row never blocks the rest.
 *
 * <p>Runs on its <b>own single daemon thread</b> rather than {@code @Scheduled}: Spring's default
 * scheduler has one thread shared with the agents' trading jobs (monitoring cycle, futures entry),
 * and an SMTP call that waits on its 10 s timeout must never delay them.
 *
 * <p>The relay never raises an alert about its own failures (that would queue another email that
 * fails the same way). Failures are logged at ERROR and kept in {@code notification_outbox.last_error}.
 */
public class OutboxRelay implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private final OutboxRepository repository;
    private final Map<ChannelType, NotificationChannel> channels = new EnumMap<>(ChannelType.class);
    private final RecipientResolver recipients;
    private final NotificationRenderer renderer;
    private final NotificationProperties.Relay props;
    private final String instanceId;
    private final Clock clock;

    private volatile ScheduledExecutorService executor;

    public OutboxRelay(OutboxRepository repository, List<NotificationChannel> channels,
                       RecipientResolver recipients, NotificationRenderer renderer,
                       NotificationProperties.Relay props, String instanceId, Clock clock) {
        this.repository = repository;
        channels.forEach(c -> this.channels.put(c.type(), c));
        this.recipients = recipients;
        this.renderer = renderer;
        this.props = props;
        this.instanceId = instanceId;
        this.clock = clock;
    }

    /**
     * One relay pass over every available channel. Public so tests (and a future admin "flush"
     * endpoint) can drive it directly. Never throws.
     *
     * @return rows handled this pass
     */
    public int runOnce() {
        int handled = 0;
        for (NotificationChannel channel : channels.values()) {
            List<ClaimedRow> batch;
            try {
                batch = repository.claimBatch(instanceId, channel.type(), props.getLease(), props.getBatchSize());
            } catch (Exception e) {
                log.error("notify.relay.claim_failed", kv("channel", channel.type()), kv("error", e.getMessage()));
                continue;
            }
            for (ClaimedRow row : batch) {
                deliver(row, channel);
                handled++;
            }
        }
        return handled;
    }

    private void deliver(ClaimedRow row, NotificationChannel channel) {
        try {
            Optional<NotificationView> loaded = repository.loadNotification(row.notificationId());
            if (loaded.isEmpty()) {
                repository.markSkipped(row.id(), instanceId, "notification row not found");
                return;
            }
            NotificationView n = loaded.get();

            if (n.createdAt() != null
                    && n.createdAt().toInstant().isBefore(Instant.now(clock).minus(props.getMaxAge()))) {
                repository.markSkipped(row.id(), instanceId, "stale: older than " + props.getMaxAge());
                log.info("notify.relay.skipped_stale", kv("outboxId", row.id()), kv("event", n.event()));
                return;
            }

            RecipientResolver.Recipients to = recipients.resolve(n);
            if (to.isEmpty()) {
                repository.markSkipped(row.id(), instanceId, "no recipient (owner opted out or has no email)");
                log.info("notify.relay.skipped_no_recipient", kv("outboxId", row.id()), kv("event", n.event()),
                        kv("userProfileId", n.userProfileId()));
                return;
            }

            OutboundMessage message = renderer.render(n, to);
            channel.send(message);
            repository.markSent(row.id(), instanceId, message.recipientsForAudit());
            log.info("notify.relay.sent", kv("outboxId", row.id()), kv("channel", channel.type()),
                    kv("event", n.event()), kv("type", n.type()), kv("attempt", row.attempts()));
        } catch (Exception e) {
            onFailure(row, channel, e);
        }
    }

    private void onFailure(ClaimedRow row, NotificationChannel channel, Exception e) {
        String error = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
        try {
            if (row.attempts() >= props.getMaxAttempts()) {
                repository.markFailed(row.id(), instanceId, error);
                log.error("notify.relay.failed", kv("outboxId", row.id()), kv("channel", channel.type()),
                        kv("attempts", row.attempts()), kv("error", error));
            } else {
                Duration delay = backoffFor(row.attempts());
                repository.scheduleRetry(row.id(), instanceId, error, delay);
                log.warn("notify.relay.retry", kv("outboxId", row.id()), kv("channel", channel.type()),
                        kv("attempt", row.attempts()), kv("retryInSeconds", delay.toSeconds()), kv("error", error));
            }
        } catch (Exception dbError) {
            // The lease will expire and the row will be re-claimed — log and move on.
            log.error("notify.relay.status_update_failed", kv("outboxId", row.id()),
                    kv("error", dbError.getMessage()), kv("sendError", error));
        }
    }

    /** Backoff after attempt N (1-based); the last configured value repeats. */
    Duration backoffFor(int attemptsMade) {
        List<Duration> backoff = props.getBackoff();
        if (backoff == null || backoff.isEmpty()) return Duration.ofMinutes(1);
        int idx = Math.min(Math.max(attemptsMade - 1, 0), backoff.size() - 1);
        return backoff.get(idx);
    }

    // ── Lifecycle: a dedicated single thread, started with the context, stopped on shutdown ──────

    @Override
    public void start() {
        if (executor != null) return;
        executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "notify-relay");
            t.setDaemon(true);
            return t;
        });
        executor.scheduleWithFixedDelay(this::safeRun,
                props.getInitialDelay().toMillis(), props.getPollInterval().toMillis(), TimeUnit.MILLISECONDS);
        log.info("notify.relay.started", kv("instance", instanceId), kv("channels", channels.keySet()),
                kv("pollInterval", props.getPollInterval()));
    }

    private void safeRun() {
        try {
            runOnce();
        } catch (Throwable t) {   // a thrown exception would silently cancel the schedule
            log.error("notify.relay.poll_failed", kv("error", t.getMessage()));
        }
    }

    @Override
    public void stop() {
        ScheduledExecutorService ex = executor;
        executor = null;
        if (ex != null) {
            ex.shutdown();
            try {
                ex.awaitTermination(15, TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            log.info("notify.relay.stopped", kv("instance", instanceId));
        }
    }

    @Override
    public boolean isRunning() {
        return executor != null;
    }
}
