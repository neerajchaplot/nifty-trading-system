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

    /** 30-Dec-2026: a rotation plan that runs through its stop while waiting goes back to ARMED — no cancel, no email. */
    @Test
    void rotationThroughTheStopWhileWaiting_backToArmed_notInvalidated() {
        FuturesPlanRow sellTheRise = new FuturesPlanRow(planId, "FUT-20260803-002", "SHORT_ROTATION",
                new BigDecimal("24240.00"), new BigDecimal("24290.00"), FuturePlanStatus.BREAK_DETECTED, at(9, 0),
                new BigDecimal("24240.00"), new BigDecimal("24290.00"),
                new BigDecimal("24180.00"), new BigDecimal("24130.00"));
        when(reader.findWatchable()).thenReturn(List.of(sellTheRise));
        when(intradayClient.fetchNiftyIntradayCandles(5))
                .thenReturn(List.of(candle(20, "24245"), candle(25, "24295"))); // touches H3, then reaches H4

        scheduler.runCycleOnce();

        verify(reader).updateStatus(planId, FuturePlanStatus.ARMED);
        verify(reader, never()).markEnded(any(), any(), any());
        verify(alertService, never()).info(any(), eq("futures_invalidated"), anyString(), anyString());
        verify(agent5Client, never()).placeGtt(any());
    }

    @Test
    void pastTheCutoffWithoutEntry_expires_withTheReasonRecorded() {
        FuturesEntryProperties early = new FuturesEntryProperties();
        early.setCutoffTime(java.time.LocalTime.of(9, 0));               // 09:30 clock is past it
        Environment env = mock(Environment.class);
        when(env.acceptsProfiles(any(Profiles.class))).thenReturn(false);
        FuturesEntryScheduler late = new FuturesEntryScheduler(reader, new FuturesEntryStateMachine(),
                intradayClient, agent5Client, alertService, early, clock, env);
        when(reader.findWatchable()).thenReturn(List.of(breakoutPlan(FuturePlanStatus.ARMED)));
        when(intradayClient.fetchNiftyIntradayCandles(5)).thenReturn(List.of(candle(20, "24250")));

        late.runCycleOnce();

        verify(reader).markEnded(planId, FuturePlanStatus.EXPIRED, "No confirmed entry before cutoff");
        verify(agent5Client, never()).placeGtt(any());
    }

    @Test
    void breakTooFarThenBackInside_marksInvalidated_noHandoff() {
        when(reader.findWatchable()).thenReturn(List.of(breakoutPlan(FuturePlanStatus.ARMED)));
        when(intradayClient.fetchNiftyIntradayCandles(5))
                .thenReturn(List.of(candle(20, "24330"), candle(25, "24290"))); // too far, then failed

        scheduler.runCycleOnce();

        verify(reader).markEnded(eq(planId), eq(FuturePlanStatus.INVALIDATED), contains("Closed back inside"));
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

    /**
     * 28-Dec-2026 replay through the scheduler with the DEFAULT properties (tolerance 0.10): plan
     * FUT-20261228-004 (buy the dip at L3 25,213.51, stop L4 25,146.61) confirms on the 09:50 close
     * 25,208.40 — 5.11 under L3, inside the 6.69 tolerance — and the stop shifts by the same 5.11 to
     * 25,141.50 so the planned 66.90-pt risk is kept. Closes from the user's NSE feed; see the FSM's
     * Replay28Dec test for the full day.
     */
    @Test
    void replay28Dec_defaultTolerance_confirmsAt0950_withStopShiftedDown() {
        Clock at0955 = Clock.fixed(Instant.parse("2026-12-28T04:25:00Z"), ZoneOffset.UTC); // 09:55 IST
        FuturesEntryScheduler s = new FuturesEntryScheduler(reader, new FuturesEntryStateMachine(),
                intradayClient, agent5Client, alertService, new FuturesEntryProperties(), at0955,
                mockNonSimEnv());
        OffsetDateTime armed = OffsetDateTime.of(2026, 12, 28, 9, 15, 39, 0, IST);
        FuturesPlanRow plan = new FuturesPlanRow(planId, "FUT-20261228-004", "LONG_ROTATION",
                new BigDecimal("25213.51"), new BigDecimal("25146.61"), FuturePlanStatus.BREAK_DETECTED, armed,
                null, null, new BigDecimal("25213.51"), new BigDecimal("25146.61"));
        when(reader.findWatchable()).thenReturn(List.of(plan));
        when(intradayClient.fetchNiftyIntradayCandles(5)).thenReturn(List.of(
                d28(9, 15, "25340", "25345", "25200", "25195.00"),     // touch (placeholder close)
                d28(9, 20, "25195", "25198", "25182", "25185.00"),     // placeholder
                d28(9, 25, "25185", "25188", "25176", "25179.25"),
                d28(9, 30, "25179", "25201", "25176", "25198.10"),
                d28(9, 35, "25198", "25201", "25178", "25181.55"),
                d28(9, 40, "25181", "25220", "25178", "25217.20"),     // 1st close back above L3
                d28(9, 45, "25217", "25220", "25205", "25208.40"),     // 2nd — inside tolerance
                d28(9, 50, "25208", "25211", "25194", "25197.25")));   // completes at 09:55 — after the confirming candle, irrelevant
        when(agent5Client.placeGtt(planId)).thenReturn(Agent5FuturesClient.HandoffResult.ok());

        s.runCycleOnce();

        verify(reader).markConfirmed(eq(planId),
                argThat(p -> p.compareTo(new BigDecimal("25208.40")) == 0),
                eq(OffsetDateTime.of(2026, 12, 28, 9, 50, 0, 0, IST)),
                argThat(st -> st.compareTo(new BigDecimal("25141.50")) == 0));
        verify(agent5Client).placeGtt(planId);
        verify(alertService).info(eq(planId), eq("futures_entry_confirmed"),
                argThat((String m) -> m.contains("fill 25208.40") && m.contains("stop 25141.50")),
                eq("fut_confirmed:" + planId));
    }

    /**
     * Rule 1 (missed setup) through the scheduler, with the exact rule that ran live on 28-Dec
     * (tolerance 0): the L3 reclaim completes at the 10:25 close 25,296.35, beyond the 25,246.96 zone
     * limit. The plan goes BREAK_DETECTED → ARMED (needs a fresh touch), no order, and one
     * "futures_entry_missed" email — the next tick re-reports the same miss under the same dedupe key,
     * so AlertService (ON CONFLICT dedupe_key) does not send it twice.
     */
    @Test
    void replay28Dec_exactRule_reclaimRanAway_missed_backToArmed_emailedOnce() {
        Clock at1030 = Clock.fixed(Instant.parse("2026-12-28T05:00:00Z"), ZoneOffset.UTC); // 10:30 IST
        FuturesEntryProperties exact = new FuturesEntryProperties();
        exact.setCloseToleranceGapFraction(BigDecimal.ZERO);
        FuturesEntryScheduler s = new FuturesEntryScheduler(reader, new FuturesEntryStateMachine(),
                intradayClient, agent5Client, alertService, exact, at1030, mockNonSimEnv());
        when(reader.findWatchable()).thenReturn(List.of(plan004(FuturePlanStatus.BREAK_DETECTED)));
        when(intradayClient.fetchNiftyIntradayCandles(5)).thenReturn(day28To1025());

        s.runCycleOnce();

        verify(reader).updateStatus(planId, FuturePlanStatus.ARMED);
        verify(reader, never()).markConfirmed(any(), any(), any(), any());
        verify(agent5Client, never()).placeGtt(any());
        String missKey = "fut_missed:" + planId + ":2026-12-28T04:55:00Z";   // 10:25 IST candle end
        verify(alertService).info(eq(planId), eq("futures_entry_missed"),
                argThat((String m) -> m.contains("FUT-20261228-004")
                        && m.contains("10:25 close 25296.35")
                        && m.contains("limit 25246.96")
                        && m.contains("No order placed")
                        && m.contains("fresh touch of 25213.51")),
                eq(missKey));

        // Next tick: plan is now ARMED, a drift back into the zone with no fresh touch → no entry, no
        // status write; the miss is re-reported with the SAME key (deduped in the DB → one email).
        clearInvocations(reader, alertService);
        when(reader.findWatchable()).thenReturn(List.of(plan004(FuturePlanStatus.ARMED)));
        List<IntradayCandle> next = new java.util.ArrayList<>(day28To1025());
        next.add(d28(10, 25, "25296", "25299", "25240", "25244.00"));   // in the zone, low above L3
        when(intradayClient.fetchNiftyIntradayCandles(5)).thenReturn(next);
        FuturesEntryScheduler s2 = new FuturesEntryScheduler(reader, new FuturesEntryStateMachine(),
                intradayClient, agent5Client, alertService, exact,
                Clock.fixed(Instant.parse("2026-12-28T05:05:00Z"), ZoneOffset.UTC), mockNonSimEnv());

        s2.runCycleOnce();

        verify(reader, never()).updateStatus(any(), any());
        verify(reader, never()).markConfirmed(any(), any(), any(), any());
        verify(agent5Client, never()).placeGtt(any());
        verify(alertService).info(eq(planId), eq("futures_entry_missed"), anyString(), eq(missKey));
    }

    private FuturesPlanRow plan004(FuturePlanStatus status) {
        return new FuturesPlanRow(planId, "FUT-20261228-004", "LONG_ROTATION",
                new BigDecimal("25213.51"), new BigDecimal("25146.61"), status,
                OffsetDateTime.of(2026, 12, 28, 9, 15, 39, 0, IST),
                null, null, new BigDecimal("25213.51"), new BigDecimal("25146.61"));
    }

    /** 28-Dec candles 09:15–10:20 (starts); closes from the user's feed, 09:15/09:20 placeholders. */
    private static List<IntradayCandle> day28To1025() {
        return List.of(
                d28(9, 15, "25340", "25345", "25200", "25195.00"),     // touch (placeholder close)
                d28(9, 20, "25195", "25198", "25182", "25185.00"),     // placeholder
                d28(9, 25, "25185", "25188", "25176", "25179.25"),
                d28(9, 30, "25179", "25201", "25176", "25198.10"),
                d28(9, 35, "25198", "25201", "25178", "25181.55"),
                d28(9, 40, "25181", "25220", "25178", "25217.20"),     // 1 above L3
                d28(9, 45, "25217", "25220", "25205", "25208.40"),     // below → reset (exact rule)
                d28(9, 50, "25208", "25211", "25194", "25197.25"),
                d28(9, 55, "25197", "25200", "25176", "25179.60"),
                d28(10, 0, "25179", "25182", "25173", "25176.00"),
                d28(10, 5, "25176", "25182", "25173", "25179.60"),
                d28(10, 10, "25179", "25210", "25176", "25206.75"),    // the whisker, below → 0
                d28(10, 15, "25206", "25303", "25204", "25299.80"),    // 1, beyond the zone
                d28(10, 20, "25299", "25302", "25293", "25296.35"));   // 2, beyond the zone → MISSED (ends 10:25)
    }

    private static IntradayCandle d28(int h, int m, String o, String hi, String lo, String c) {
        return new IntradayCandle(OffsetDateTime.of(2026, 12, 28, h, m, 0, 0, IST), new BigDecimal(o),
                new BigDecimal(hi), new BigDecimal(lo), new BigDecimal(c), 0L);
    }

    private static Environment mockNonSimEnv() {
        Environment env = mock(Environment.class);
        when(env.acceptsProfiles(any(Profiles.class))).thenReturn(false);
        return env;
    }
}
