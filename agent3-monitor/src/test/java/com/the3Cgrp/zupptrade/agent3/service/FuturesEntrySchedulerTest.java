package com.the3Cgrp.zupptrade.agent3.service;

import com.the3Cgrp.zupptrade.agent3.client.Agent5FuturesClient;
import com.the3Cgrp.zupptrade.agent3.config.FuturesEntryProperties;
import com.the3Cgrp.zupptrade.agent3.engine.FuturesEntryStateMachine;
import com.the3Cgrp.zupptrade.agent3.service.FuturesPlanReader.FuturesPlanRow;
import com.the3Cgrp.zupptrade.core.alert.AlertService;
import com.the3Cgrp.zupptrade.core.upstox.client.UpstoxIntradayCandleClient;
import com.the3Cgrp.zupptrade.core.upstox.client.UpstoxIntradayCandleClient.IntradayCandle;
import com.the3Cgrp.zupptrade.shared.enums.FutureArmType;
import com.the3Cgrp.zupptrade.shared.enums.FuturePlanStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Orchestration test for the futures entry scheduler — real FSM, mocked reader/candles/Agent5.
 * Clock fixed at 09:30 IST so the 09:20 & 09:25 candles are "completed".
 *
 * Breakout plan levels: H3 24,240 · H4 24,290 (gap 50, buffer 5) → trigger 24,295, stop H3 24,240,
 * entry zone 24,295 … 24,320. Plan armed 09:00 so both candles are after the arm time.
 */
class FuturesEntrySchedulerTest {

    private FuturesPlanReader reader;
    private UpstoxIntradayCandleClient intradayClient;
    private Agent5FuturesClient agent5Client;
    private AlertService alertService;
    private FuturesEntryScheduler scheduler;

    private static final ZoneOffset IST = ZoneOffset.ofHoursMinutes(5, 30);
    private final Clock clock = Clock.fixed(Instant.parse("2026-08-03T04:00:00Z"), ZoneOffset.UTC); // 09:30 IST
    private final UUID planId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        reader = mock(FuturesPlanReader.class);
        intradayClient = mock(UpstoxIntradayCandleClient.class);
        agent5Client = mock(Agent5FuturesClient.class);
        alertService = mock(AlertService.class);

        Environment env = mock(Environment.class);
        when(env.acceptsProfiles(any(Profiles.class))).thenReturn(false); // not simulation

        scheduler = new FuturesEntryScheduler(reader, new FuturesEntryStateMachine(),
                intradayClient, agent5Client, alertService, new FuturesEntryProperties(), clock, env);
    }

    private static OffsetDateTime at(int h, int m) {
        return OffsetDateTime.of(2026, 8, 3, h, m, 0, 0, IST);
    }

    /** Flat candle (o=h=l=c) at 09:`minute`. */
    private IntradayCandle candle(int minute, String close) {
        BigDecimal c = new BigDecimal(close);
        return new IntradayCandle(at(9, minute), c, c, c, c, 0L);
    }

    private FuturesPlanRow breakoutPlan(FuturePlanStatus status) {
        return new FuturesPlanRow(planId, "FUT-20260803-001", "LONG_BREAKOUT",
                new BigDecimal("24295.00"), new BigDecimal("24240.00"), status, at(9, 0),
                new BigDecimal("24240.00"), new BigDecimal("24290.00"),
                new BigDecimal("24180.00"), new BigDecimal("24130.00"));
    }

    @Test
    void closeInsideZone_confirmsWithFillAndShiftedStop_thenHandsToAgent5() {
        when(reader.findWatchable()).thenReturn(List.of(breakoutPlan(FuturePlanStatus.ARMED)));
        when(intradayClient.fetchNiftyIntradayCandles(5))
                .thenReturn(List.of(candle(20, "24285"), candle(25, "24305"))); // 24,305 in the zone
        when(agent5Client.placeGtt(planId))
                .thenReturn(Agent5FuturesClient.HandoffResult.ok()); // Agent 5 owns FILLED

        scheduler.runCycleOnce();

        // CONFIRMED (with fill = 09:25 close, fill time = its 09:30 end, stop shifted +10 → 24,250)
        // must be persisted BEFORE the handoff — Agent 5's GTT precondition requires it.
        InOrder order = inOrder(reader, agent5Client);
        order.verify(reader).markConfirmed(eq(planId),
                argThat(p -> p.compareTo(new BigDecimal("24305")) == 0),
                eq(at(9, 30)),
                argThat(s -> s.compareTo(new BigDecimal("24250.00")) == 0));
        order.verify(agent5Client).placeGtt(planId);
        verify(reader, never()).markExecutionFailed(any());
        verify(alertService, never()).critical(any(), any(), any());
        // trade-trigger alert (emailed): fill + shifted stop, once per plan
        verify(alertService).info(eq(planId), eq("futures_entry_confirmed"),
                argThat((String m) -> m.contains("fill 24305") && m.contains("stop 24250.00")),
                eq("fut_confirmed:" + planId));
    }

    @Test
    void handoffUnreachable_marksExecutionFailed_raisesCriticalAlert_noRetry() {
        when(reader.findWatchable()).thenReturn(List.of(breakoutPlan(FuturePlanStatus.ARMED)));
        when(intradayClient.fetchNiftyIntradayCandles(5))
                .thenReturn(List.of(candle(20, "24285"), candle(25, "24305")));
        when(agent5Client.placeGtt(planId))
                .thenReturn(Agent5FuturesClient.HandoffResult.failed("Agent 5 was unreachable (Connection refused)"));

        scheduler.runCycleOnce();

        verify(reader).markConfirmed(eq(planId), any(), any(), any()); // still transitioned before the handoff
        verify(reader).markExecutionFailed(planId);
        ArgumentCaptor<String> msg = ArgumentCaptor.forClass(String.class);
        verify(alertService).critical(eq(planId), eq("futures_gtt_handoff_failed"), msg.capture());
        assertThat(msg.getValue()).contains("Agent 5 was unreachable");
    }

    @Test
    void handoffRejected_marksExecutionFailed_alertCarriesRealReason() {
        when(reader.findWatchable()).thenReturn(List.of(breakoutPlan(FuturePlanStatus.ARMED)));
        when(intradayClient.fetchNiftyIntradayCandles(5))
                .thenReturn(List.of(candle(20, "24285"), candle(25, "24305")));
        when(agent5Client.placeGtt(planId))
                .thenReturn(Agent5FuturesClient.HandoffResult.failed("Agent 5 rejected the handoff (HTTP 500)"));

        scheduler.runCycleOnce();

        verify(reader).markExecutionFailed(planId);
        ArgumentCaptor<String> msg = ArgumentCaptor.forClass(String.class);
        verify(alertService).critical(eq(planId), eq("futures_gtt_handoff_failed"), msg.capture());
        assertThat(msg.getValue()).contains("Agent 5 rejected the handoff (HTTP 500)");
    }

    @Test
    void breakTooFarThenBackInside_marksInvalidated_noHandoff() {
        when(reader.findWatchable()).thenReturn(List.of(breakoutPlan(FuturePlanStatus.ARMED)));
        when(intradayClient.fetchNiftyIntradayCandles(5))
                .thenReturn(List.of(candle(20, "24330"), candle(25, "24290"))); // too far, then failed

        scheduler.runCycleOnce();

        verify(reader).updateStatus(planId, FuturePlanStatus.INVALIDATED);
        verify(agent5Client, never()).placeGtt(any());
        verify(reader, never()).markExecutionFailed(any());
        verify(alertService).info(eq(planId), eq("futures_invalidated"), contains("invalidated"),
                eq("fut_invalidated:" + planId));
        verify(alertService, never()).info(any(), eq("futures_entry_confirmed"), anyString(), anyString());
    }

    @Test
    void closeBeyondZone_advancesToBreakDetected_noHandoff() {
        when(reader.findWatchable()).thenReturn(List.of(breakoutPlan(FuturePlanStatus.ARMED)));
        when(intradayClient.fetchNiftyIntradayCandles(5))
                .thenReturn(List.of(candle(25, "24330"))); // 24,330 > 24,320 zone limit

        scheduler.runCycleOnce();

        verify(reader).updateStatus(planId, FuturePlanStatus.BREAK_DETECTED);
        verify(agent5Client, never()).placeGtt(any());
    }

    @Test
    void noWatchablePlans_skipsCandleFetch() {
        when(reader.findWatchable()).thenReturn(List.of());

        scheduler.runCycleOnce();

        verify(intradayClient, never()).fetchNiftyIntradayCandles(anyInt());
    }

    @Test
    void alreadyBreakDetected_stillBreakDetected_noRedundantWrite() {
        when(reader.findWatchable()).thenReturn(List.of(breakoutPlan(FuturePlanStatus.BREAK_DETECTED)));
        when(intradayClient.fetchNiftyIntradayCandles(5))
                .thenReturn(List.of(candle(25, "24330"))); // still beyond the zone → BREAK_DETECTED again

        scheduler.runCycleOnce();

        verify(reader, never()).updateStatus(any(), any());
        verify(reader, never()).markExecutionFailed(any());
    }

    /** Phantom-fill regression at orchestration level: sell the rise with no touch of H3 never fires. */
    @Test
    void sellTheRise_closesBelowH3WithoutTouching_staysArmed_noHandoff() {
        FuturesPlanRow sellTheRise = new FuturesPlanRow(planId, "FUT-20260803-004", "SHORT_ROTATION",
                new BigDecimal("24290.00"), new BigDecimal("24340.00"), FuturePlanStatus.ARMED, at(9, 0),
                new BigDecimal("24290.00"), new BigDecimal("24340.00"),
                new BigDecimal("24180.00"), new BigDecimal("24130.00"));
        when(reader.findWatchable()).thenReturn(List.of(sellTheRise));
        when(intradayClient.fetchNiftyIntradayCandles(5))
                .thenReturn(List.of(candle(20, "24250"), candle(25, "24255"))); // below H3, never touching it

        scheduler.runCycleOnce();

        verify(reader, never()).markConfirmed(any(), any(), any(), any());
        verify(reader, never()).updateStatus(any(), any());
        verify(agent5Client, never()).placeGtt(any());
    }

    // ── pure helpers ───────────────────────────────────────────────────────────

    @Test
    void effectiveStop_shiftsByEntrySlippage_forLongsAndShorts() {
        // Breakout long: planned 24,295 / stop 24,240; filled 24,305 → stop 24,250 (risk 55 either way).
        assertThat(FuturesEntryScheduler.effectiveStop(breakoutPlan(FuturePlanStatus.ARMED), new BigDecimal("24305")))
                .isEqualByComparingTo("24250.00");

        // Sell the rise: planned H3 25,584.74 / stop H4 25,643.48; filled 25,562 → stop 25,620.74.
        FuturesPlanRow sellTheRise = new FuturesPlanRow(planId, "FUT-X", "SHORT_ROTATION",
                new BigDecimal("25584.74"), new BigDecimal("25643.48"), FuturePlanStatus.ARMED, null,
                null, null, null, null);
        assertThat(FuturesEntryScheduler.effectiveStop(sellTheRise, new BigDecimal("25562")))
                .isEqualByComparingTo("25620.74");
    }

    @Test
    void bandGap_usesUpperBandForBreakoutAndSellTheRise_lowerBandOtherwise() {
        FuturesPlanRow row = breakoutPlan(FuturePlanStatus.ARMED); // H4−H3 = 50, L3−L4 = 50
        FuturesPlanRow asym = new FuturesPlanRow(planId, "FUT-Y", "LONG_ROTATION",
                new BigDecimal("24180"), new BigDecimal("24130"), FuturePlanStatus.ARMED, null,
                new BigDecimal("24240"), new BigDecimal("24300"),   // upper gap 60
                new BigDecimal("24180"), new BigDecimal("24140"));  // lower gap 40
        assertThat(FuturesEntryScheduler.bandGap(FutureArmType.LONG_BREAKOUT, row)).isEqualByComparingTo("50");
        assertThat(FuturesEntryScheduler.bandGap(FutureArmType.SHORT_ROTATION, asym)).isEqualByComparingTo("60");
        assertThat(FuturesEntryScheduler.bandGap(FutureArmType.LONG_ROTATION, asym)).isEqualByComparingTo("40");
        assertThat(FuturesEntryScheduler.bandGap(FutureArmType.SHORT_BREAKDOWN, asym)).isEqualByComparingTo("40");
    }
}
