package com.the3Cgrp.zupptrade.core.alert;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for AlertService — CRITICAL fans out to the notifications feed (+ outbox) AND the
 * critical_alerts card; warning/info only to the feed. Every write is the single outbox statement
 * with the owner resolved in SQL and the dedupe key passed through.
 */
@ExtendWith(MockitoExtension.class)
class AlertServiceTest {

    @Mock private JdbcTemplate         jdbc;
    @Mock private CriticalAlertService criticalAlertService;

    @Test
    void critical_writesNotificationWithOutbox_andRecordsCriticalAlert() {
        AlertService svc = new AlertService(jdbc, criticalAlertService);
        UUID tradeId = UUID.randomUUID();

        svc.critical(tradeId, "exit_failed", "position may be open — manual intervention required");

        // one statement: notification (owner resolved from trades / futures ledger by tradeId) + EMAIL outbox row
        verify(jdbc).update(eq(AlertService.INSERT_SQL),
                eq(tradeId), isNull(), eq(tradeId), eq(tradeId),
                eq("CRITICAL"), eq("exit_failed"), eq("position may be open — manual intervention required"),
                isNull(), eq("EMAIL"));
        // critical_alerts table (UI card / manual action) — every critical failure lands here
        verify(criticalAlertService).record(eq(tradeId),
                eq("position may be open — manual intervention required"), any());
    }

    @Test
    void warning_writesNotificationOnly_noCriticalAlert() {
        AlertService svc = new AlertService(jdbc, criticalAlertService);

        svc.warning(UUID.randomUUID(), "slippage", "actual net below expected");

        verify(jdbc).update(eq(AlertService.INSERT_SQL), any(), isNull(), any(), any(),
                eq("WARNING"), eq("slippage"), eq("actual net below expected"), isNull(), eq("EMAIL"));
        verifyNoInteractions(criticalAlertService);
    }

    @Test
    void info_writesNotificationOnly_noCriticalAlert() {
        AlertService svc = new AlertService(jdbc, criticalAlertService);

        svc.info(UUID.randomUUID(), "readjust_success", "new trade active");

        verifyNoInteractions(criticalAlertService);
    }

    @Test
    void dedupeKey_isPassedThrough() {
        AlertService svc = new AlertService(jdbc, criticalAlertService);
        UUID tradeId = UUID.randomUUID();

        svc.warning(tradeId, "t1_watch", "entered T1 watch", "t1_watch:" + tradeId);

        verify(jdbc).update(eq(AlertService.INSERT_SQL), eq(tradeId), isNull(), eq(tradeId), eq(tradeId),
                eq("WARNING"), eq("t1_watch"), eq("entered T1 watch"), eq("t1_watch:" + tradeId), eq("EMAIL"));
    }

    @Test
    void criticalWithDedupe_stillRecordsTheCriticalCardEveryTime() {
        AlertService svc = new AlertService(jdbc, criticalAlertService);
        UUID tradeId = UUID.randomUUID();
        // second call hits the dedupe key → 0 rows queued
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1, 0);

        svc.critical(tradeId, "exit_failed", "m", "exit_failed:" + tradeId + ":2026122614");
        svc.critical(tradeId, "exit_failed", "m", "exit_failed:" + tradeId + ":2026122614");

        verify(criticalAlertService, times(2)).record(eq(tradeId), eq("m"), any());
    }

    @Test
    void infoForUser_setsOwnerExplicitly_noTrade() {
        AlertService svc = new AlertService(jdbc, criticalAlertService);
        UUID user = UUID.randomUUID();

        svc.infoForUser(user, "test_email", "hello");

        verify(jdbc).update(eq(AlertService.INSERT_SQL), isNull(), eq(user), isNull(), isNull(),
                eq("INFO"), eq("test_email"), eq("hello"), isNull(), eq("EMAIL"));
    }

    @Test
    void notifyOnly_critical_queuesEmail_butNoCriticalAlertCard() {
        AlertService svc = new AlertService(jdbc, criticalAlertService);

        svc.notifyOnly("CRITICAL", null, "exit_failed", "[SIMULATION] m");

        verify(jdbc).update(eq(AlertService.INSERT_SQL), isNull(), isNull(), isNull(), isNull(),
                eq("CRITICAL"), eq("exit_failed"), eq("[SIMULATION] m"), isNull(), eq("EMAIL"));
        verifyNoInteractions(criticalAlertService);
    }

    @Test
    void notifyOnly_unknownType_rejected() {
        AlertService svc = new AlertService(jdbc, criticalAlertService);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> svc.notifyOnly("DEBUG", null, "e", "m"))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(jdbc);
    }

    @Test
    void dbFailure_isSwallowed() {
        AlertService svc = new AlertService(jdbc, criticalAlertService);
        when(jdbc.update(anyString(), any(Object[].class))).thenThrow(new RuntimeException("db down"));

        assertThatCode(() -> svc.info(UUID.randomUUID(), "x", "y")).doesNotThrowAnyException();
    }

    @Test
    void insertSql_resolvesOwnerFromBothTradeTables_andQueuesOnlyWhatWasInserted() {
        assertThat(AlertService.INSERT_SQL)
                .contains("FROM trades WHERE id")
                .contains("FROM trade_future_ledger WHERE id")
                .contains("ON CONFLICT (dedupe_key) WHERE dedupe_key IS NOT NULL DO NOTHING")
                .contains("INSERT INTO notification_outbox (notification_id, channel) SELECT id, ? FROM n");
    }
}
