package com.the3Cgrp.zupptrade.agent3.service;

import com.the3Cgrp.zupptrade.core.alert.AlertService;
import com.the3Cgrp.zupptrade.core.notify.ChannelType;
import com.the3Cgrp.zupptrade.core.notify.NotificationView;
import com.the3Cgrp.zupptrade.core.notify.OutboxRepository;
import com.the3Cgrp.zupptrade.core.notify.OutboxRepository.ClaimedRow;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Integration — the outbox SQL against real Postgres (V130 applied): the AlertService CTE (owner
 * resolution, dedupe, outbox row in the same statement), the relay claim with SKIP LOCKED under two
 * concurrent claimers, and the owner-guarded status updates. Unit tests mock JdbcTemplate, so this is
 * the only place the SQL itself is proven.
 *
 * <p>Delivery stays OFF (zupptrade.notify.enabled is not set), so no relay thread runs and no email is
 * sent; the test drives {@link OutboxRepository} directly. All rows it creates are deleted afterwards.
 *
 * <p>HOW TO RUN (needs a DB the local profile points at; Flyway applies V130 there on startup):
 * <pre>
 *   mvn test -pl agent3-monitor "-Dexcluded.test.groups=" -Dgroups=integration "-Dtest=NotificationOutboxIT"
 * </pre>
 */
@Tag("integration")
@SpringBootTest(properties = "zupptrade.notify.enabled=false")
@ActiveProfiles("local")
class NotificationOutboxIT {

    @Autowired private AlertService alertService;
    @Autowired private JdbcTemplate jdbc;

    private final List<String> events = new ArrayList<>();

    @AfterEach
    void cleanup() {
        for (String event : events) {
            jdbc.update("DELETE FROM notification_outbox WHERE notification_id IN "
                    + "(SELECT id FROM notifications WHERE event = ?)", event);
            jdbc.update("DELETE FROM notifications WHERE event = ?", event);
        }
        events.clear();
    }

    private String event(String base) {
        String e = "it_" + base + "_" + UUID.randomUUID().toString().substring(0, 8);
        events.add(e);
        return e;
    }

    private UUID anyProfileId() {
        return jdbc.queryForObject("SELECT id FROM user_profiles ORDER BY id LIMIT 1", UUID.class);
    }

    @Test
    void alert_writesNotificationAndOutboxRow_withExplicitOwner() {
        UUID owner = anyProfileId();
        String ev = event("owner");

        alertService.infoForUser(owner, ev, "integration test");

        UUID storedOwner = jdbc.queryForObject("SELECT user_profile_id FROM notifications WHERE event = ?", UUID.class, ev);
        assertThat(storedOwner).isEqualTo(owner);
        Integer outbox = jdbc.queryForObject("SELECT COUNT(*) FROM notification_outbox o JOIN notifications n "
                + "ON n.id = o.notification_id WHERE n.event = ? AND o.status = 'PENDING' AND o.channel = 'EMAIL'",
                Integer.class, ev);
        assertThat(outbox).isEqualTo(1);
    }

    @Test
    void alert_resolvesOwnerFromAFuturesPlan() {
        Optional<UUID[]> plan = jdbc.query("SELECT id, user_profile_id FROM trade_future_ledger LIMIT 1",
                rs -> rs.next() ? Optional.of(new UUID[]{rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)})
                                : Optional.empty());
        if (plan.isEmpty()) return;   // no futures plans in this DB — nothing to resolve against
        String ev = event("futures_owner");

        alertService.info(plan.get()[0], ev, "integration test");

        UUID storedOwner = jdbc.queryForObject("SELECT user_profile_id FROM notifications WHERE event = ?", UUID.class, ev);
        assertThat(storedOwner).isEqualTo(plan.get()[1]);
    }

    @Test
    void dedupeKey_secondAlertIgnored_noSecondOutboxRow() {
        String ev = event("dedupe");
        String key = ev + ":key";

        alertService.warning(null, ev, "first", key);
        alertService.warning(null, ev, "second", key);

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM notifications WHERE event = ?", Integer.class, ev)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM notification_outbox o JOIN notifications n "
                + "ON n.id = o.notification_id WHERE n.event = ?", Integer.class, ev)).isEqualTo(1);
    }

    @Test
    void twoConcurrentRelays_neverClaimTheSameRow_andOwnerGuardHolds() throws Exception {
        UUID owner = anyProfileId();
        String ev = event("claim");
        for (int i = 0; i < 10; i++) alertService.infoForUser(owner, ev, "row " + i);
        OutboxRepository repo = new OutboxRepository(jdbc);

        // Leave unrelated real rows alone: only count claims on this test's notifications.
        Set<UUID> mine = new HashSet<>(jdbc.queryForList("SELECT o.id FROM notification_outbox o JOIN notifications n "
                + "ON n.id = o.notification_id WHERE n.event = ?", UUID.class, ev));

        ExecutorService pool = Executors.newFixedThreadPool(2);
        Callable<List<ClaimedRow>> claimA = () -> repo.claimBatch("it-relay-A", ChannelType.EMAIL, Duration.ofMinutes(2), 500);
        Callable<List<ClaimedRow>> claimB = () -> repo.claimBatch("it-relay-B", ChannelType.EMAIL, Duration.ofMinutes(2), 500);
        Future<List<ClaimedRow>> a = pool.submit(claimA);
        Future<List<ClaimedRow>> b = pool.submit(claimB);
        List<UUID> aIds = a.get().stream().map(ClaimedRow::id).filter(mine::contains).toList();
        List<UUID> bIds = b.get().stream().map(ClaimedRow::id).filter(mine::contains).toList();
        pool.shutdown();

        assertThat(aIds).doesNotContainAnyElementsOf(bIds);
        assertThat(aIds.size() + bIds.size()).isEqualTo(10);

        // Owner guard: B cannot finish a row A holds.
        if (!aIds.isEmpty()) {
            UUID heldByA = aIds.get(0);
            repo.markSent(heldByA, "it-relay-B", "x@example.com");
            assertThat(jdbc.queryForObject("SELECT status FROM notification_outbox WHERE id = ?", String.class, heldByA))
                    .isEqualTo("SENDING");
            repo.markSent(heldByA, "it-relay-A", "x@example.com");
            assertThat(jdbc.queryForObject("SELECT status FROM notification_outbox WHERE id = ?", String.class, heldByA))
                    .isEqualTo("SENT");
        }

        // Release everything else this test claimed so no real relay emails test rows later.
        jdbc.update("UPDATE notification_outbox SET status = 'SKIPPED', last_error = 'integration test' "
                + "WHERE status = 'SENDING' AND claimed_by IN ('it-relay-A','it-relay-B')");
    }

    @Test
    void loadNotification_joinsOwnerEmailSettings() {
        UUID owner = anyProfileId();
        String ev = event("load");
        alertService.infoForUser(owner, ev, "integration test");
        UUID notificationId = jdbc.queryForObject("SELECT id FROM notifications WHERE event = ?", UUID.class, ev);

        Optional<NotificationView> view = new OutboxRepository(jdbc).loadNotification(notificationId);

        assertThat(view).isPresent();
        assertThat(view.get().userProfileId()).isEqualTo(owner);
        assertThat(view.get().type()).isEqualTo("INFO");
        assertThat(view.get().createdAt()).isNotNull();
    }
}
