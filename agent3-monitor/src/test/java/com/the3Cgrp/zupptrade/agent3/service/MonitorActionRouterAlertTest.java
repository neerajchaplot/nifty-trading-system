package com.the3Cgrp.zupptrade.agent3.service;

import com.the3Cgrp.zupptrade.agent3.client.Agent5ExitClient;
import com.the3Cgrp.zupptrade.agent3.dto.EvaluationResponse;
import com.the3Cgrp.zupptrade.agent3.model.TradeMonitorData;
import com.the3Cgrp.zupptrade.agent3.util.JsonUtil;
import com.the3Cgrp.zupptrade.core.alert.AlertService;
import com.the3Cgrp.zupptrade.core.security.UserContext;
import com.the3Cgrp.zupptrade.ledger.TradeLedgerService;
import com.the3Cgrp.zupptrade.shared.dto.MonitorConfigDto;
import com.the3Cgrp.zupptrade.shared.dto.MonitorThresholdsDto;
import com.the3Cgrp.zupptrade.shared.dto.TradeLegDto;
import com.the3Cgrp.zupptrade.shared.enums.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * The trade-trigger alerts the router raises (emailed via the core outbox): first T1 WATCH,
 * READJUST / EXIT triggered, and dedupe keys on the alerts a 5-minute loop would otherwise repeat.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class MonitorActionRouterAlertTest {

    private static final UUID TRADE_ID = UUID.fromString("11111111-2222-3333-4444-555555555555");

    @Mock private ReadjustmentService readjustmentService;
    @Mock private Agent5ExitClient agent5ExitClient;
    @Mock private AlertService alertService;
    @Mock private JdbcTemplate jdbc;
    @Mock private TradeLedgerService ledger;
    @Mock private TradeMonitorReader tradeReader;
    @Mock private JsonUtil jsonUtil;

    private MonitorActionRouter router;
    private final TradeMonitorData trade = new TradeMonitorData(TRADE_ID, UUID.randomUUID(), TradeStatus.ACTIVE,
            "{}", "{}", "T-20261229-0002", LocalDate.now().plusDays(5), null, null);

    @BeforeEach
    void setUp() {
        router = new MonitorActionRouter(readjustmentService, agent5ExitClient, alertService, jdbc, ledger,
                tradeReader, jsonUtil, new UserContext());
    }

    @Test
    void watch_raisesT1WatchOncePerTrade() {
        router.apply(trade, config(), response(MonitorAction.WATCH, false));

        verify(alertService).warning(eq(TRADE_ID), eq("t1_watch"),
                argThat((String m) -> m.contains("T-20261229-0002") && m.contains("T1 WATCH")
                        && m.contains("₹-4875.00")),
                eq("t1_watch:" + TRADE_ID));
    }

    @Test
    void hold_raisesNothing() {
        router.apply(trade, config(), response(MonitorAction.HOLD, false));

        verifyNoInteractions(alertService);
    }

    @Test
    void readjust_raisesTriggeredOncePerDay_thenHandsOff() {
        EvaluationResponse r = response(MonitorAction.READJUST, false);

        router.apply(trade, config(), r);

        verify(alertService).warning(eq(TRADE_ID), eq("readjust_triggered"), contains("T2 READJUST"),
                eq("readjust_triggered:" + TRADE_ID + ":" + LocalDate.now(java.time.ZoneId.of("Asia/Kolkata"))));
        verify(readjustmentService).handle(trade, config(), r);
    }

    @Test
    void exit_raisesTriggeredOnce_andSuccessRaisesNoFailure() {
        when(jdbc.update(anyString(), any(UUID.class))).thenReturn(1);
        when(agent5ExitClient.exitTrade(any(), any(), any(), any(), any(), any(), anyInt())).thenReturn(true);

        router.apply(trade, config(), response(MonitorAction.EXIT, false));

        verify(alertService).warning(eq(TRADE_ID), eq("exit_triggered"), contains("EXIT triggered"),
                eq("exit_triggered:" + TRADE_ID));
        verify(alertService, never()).critical(any(), anyString(), anyString(), anyString());
    }

    @Test
    void exitFailure_criticalIsDedupedPerHour() {
        when(jdbc.update(anyString(), any(UUID.class))).thenReturn(1);
        when(agent5ExitClient.exitTrade(any(), any(), any(), any(), any(), any(), anyInt())).thenReturn(false);

        router.apply(trade, config(), response(MonitorAction.EXIT, false));

        verify(alertService).critical(eq(TRADE_ID), eq("exit_failed"), contains("EXIT FAILED"),
                startsWith("exit_failed:" + TRADE_ID + ":"));
    }

    @Test
    void regimeDeviation_isDedupedPerDay() {
        router.apply(trade, config(), response(MonitorAction.HOLD, true));

        verify(alertService).warning(eq(TRADE_ID), eq("regime_deviation"), anyString(),
                startsWith("regime_deviation:" + TRADE_ID + ":"));
    }

    @Test
    void pause_vixAlertIsDedupedPerDay() {
        router.apply(trade, config(), response(MonitorAction.PAUSE, false));

        verify(alertService).warning(eq(TRADE_ID), eq("vix_extreme_pause"), anyString(),
                startsWith("vix_extreme_pause:" + TRADE_ID + ":"));
    }

    @Test
    void dedupeKeys_haveExpectedShape() {
        assertThat(MonitorActionRouter.dailyKey("x", TRADE_ID)).matches("x:" + TRADE_ID + ":\\d{4}-\\d{2}-\\d{2}");
        assertThat(MonitorActionRouter.hourlyKey("x", TRADE_ID)).matches("x:" + TRADE_ID + ":\\d{10}");
    }

    // ── fixtures ────────────────────────────────────────────────────────────

    private static EvaluationResponse response(MonitorAction action, boolean deviation) {
        return new EvaluationResponse(UUID.randomUUID(), TRADE_ID, action, ThresholdHit.NONE,
                "Spot near short strike", new BigDecimal("23575"), new BigDecimal("17.5"),
                new BigDecimal("0.70"), new BigDecimal("-4875"), new BigDecimal("17.30"),
                new BigDecimal("61.20"), new BigDecimal("40.80"), Instant.now(), deviation);
    }

    private static MonitorConfigDto config() {
        TradeLegDto shortLeg = new TradeLegDto(OptionType.PE, 23500, new BigDecimal("45.50"), LegAction.SELL,
                new BigDecimal("-0.18"), new BigDecimal("0.82"), "NFO_OPT|NIFTY|2026-06-17|23500|PE");
        TradeLegDto longLeg = new TradeLegDto(OptionType.PE, 23400, new BigDecimal("28.20"), LegAction.BUY,
                new BigDecimal("-0.14"), new BigDecimal("0.88"), "NFO_OPT|NIFTY|2026-06-17|23400|PE");
        MonitorThresholdsDto thresholds = MonitorThresholdsDto.twoLeg(new BigDecimal("23650"),
                new BigDecimal("23575"), new BigDecimal("23500"), new BigDecimal("-9750"), new BigDecimal("-19500"));
        return MonitorConfigDto.twoLeg(TRADE_ID, Strategy.BULL_PUT_SPREAD, SpreadDirection.CREDIT,
                shortLeg, longLeg, new BigDecimal("17.30"), 6, 65,
                new BigDecimal("6747.00"), new BigDecimal("39000.00"), false, null,
                thresholds, LocalDate.now().plusDays(5), 5);
    }
}
