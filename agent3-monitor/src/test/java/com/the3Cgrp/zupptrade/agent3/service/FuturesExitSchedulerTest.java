package com.the3Cgrp.zupptrade.agent3.service;

import com.the3Cgrp.zupptrade.agent3.client.Agent5FuturesCloseClient;
import com.the3Cgrp.zupptrade.agent3.config.FuturesEntryProperties;
import com.the3Cgrp.zupptrade.agent3.service.FuturesPlanReader.OpenPositionRow;
import com.the3Cgrp.zupptrade.core.alert.AlertService;
import com.the3Cgrp.zupptrade.core.futures.FuturesExitEngine;
import com.the3Cgrp.zupptrade.core.futures.FuturesExitEngine.StopMove;
import com.the3Cgrp.zupptrade.core.futures.FuturesExitEngine.TrailPhase;
import com.the3Cgrp.zupptrade.core.futures.FuturesExitEngine.TrailState;
import com.the3Cgrp.zupptrade.core.futures.TrailingStopProperties;
import com.the3Cgrp.zupptrade.core.upstox.client.UpstoxIntradayCandleClient;
import com.the3Cgrp.zupptrade.core.upstox.client.UpstoxIntradayCandleClient.IntradayCandle;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Exit watcher orchestration — real FuturesExitEngine, mocked reader/candles/Agent 5/alerts.
 * SIM long: fill 25000 at 10:05 (end of the confirming candle), target 25100, stop 24930.
 * Clock 10:21 IST → the 10:05, 10:10 and 10:15 candles are complete; 10:20 is in progress.
 */
class FuturesExitSchedulerTest {

    private static final ZoneOffset IST = ZoneOffset.ofHoursMinutes(5, 30);

    private FuturesPlanReader reader;
    private UpstoxIntradayCandleClient intradayClient;
    private Agent5FuturesCloseClient closeClient;
    private AlertService alertService;

    private final UUID planId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        reader = mock(FuturesPlanReader.class);
        intradayClient = mock(UpstoxIntradayCandleClient.class);
        closeClient = mock(Agent5FuturesCloseClient.class);
        alertService = mock(AlertService.class);
    }

    private FuturesExitScheduler scheduler(int h, int m) {
        Environment env = mock(Environment.class);
        when(env.acceptsProfiles(any(Profiles.class))).thenReturn(false);
        Clock clock = Clock.fixed(at(h, m).toInstant(), ZoneOffset.UTC);
        return new FuturesExitScheduler(reader, new FuturesExitEngine(new TrailingStopProperties()),
                intradayClient, closeClient, alertService, new FuturesEntryProperties(), clock, env);
    }

    private FuturesExitScheduler scheduler() {
        return scheduler(10, 21);
    }

    private OpenPositionRow position(String mode, String currentStop, String bestClose, OffsetDateTime movedAt) {
        return new OpenPositionRow(planId, "FUT-20261228-004", "LONG_ROTATION",
                bd("25000"), at(10, 5), bd("25100"), bd("24930"),
                currentStop == null ? null : bd(currentStop),
                bestClose == null ? null : bd(bestClose), movedAt, mode);
    }

    private OpenPositionRow sim() {
        return position("SIMULATION", null, null, null);
    }

    /** Candles from 10:05 onward, each {high, low, close}; plus an in-progress 10:20 candle that must be ignored. */
    private void candles(String[]... hlc) {
        List<IntradayCandle> out = new ArrayList<>();
        OffsetDateTime t = at(10, 5);
        for (String[] c : hlc) {
            out.add(new IntradayCandle(t, bd(c[2]), bd(c[0]), bd(c[1]), bd(c[2]), 0L));
            t = t.plusMinutes(5);
        }
        out.add(new IntradayCandle(at(10, 20), bd("25000"), bd("25200"), bd("24800"), bd("25000"), 0L));
        when(intradayClient.fetchNiftyIntradayCandles(5)).thenReturn(out);
    }

    private static String[] k(String h, String l, String c) {
        return new String[]{h, l, c};
    }

    @SuppressWarnings("unchecked")
    private ArgumentCaptor<List<StopMove>> movesCaptor() {
        return ArgumentCaptor.forClass(List.class);
    }

    @Test
    void belowTheBreakevenTrigger_recordsTheOriginalStop_noEmail_noClose() {
        // risk 70 → breakeven at +35 (half the risk, before halfway +50); +30 is below both triggers
        when(reader.findOpenPositions()).thenReturn(List.of(sim()));
        candles(k("25035", "24990", "25030"));

        scheduler().runCycleOnce();

        ArgumentCaptor<TrailState> trail = ArgumentCaptor.forClass(TrailState.class);
        ArgumentCaptor<List<StopMove>> moves = movesCaptor();
        verify(reader).saveTrail(eq(planId), trail.capture(), moves.capture());
        assertThat(trail.getValue().stop()).isEqualByComparingTo("24930");
        assertThat(trail.getValue().phase()).isEqualTo(TrailPhase.INITIAL);
        assertThat(trail.getValue().bestClose()).isEqualByComparingTo("25030");
        assertThat(moves.getValue()).isEmpty();
        verifyNoInteractions(alertService, closeClient);
    }

    @Test
    void halfwayClose_movesToBreakeven_recordsTheMove_andEmailsOnce() {
        when(reader.findOpenPositions()).thenReturn(List.of(position("SIMULATION", "24930", "25030", null)));
        candles(k("25055", "25010", "25050"));

        scheduler().runCycleOnce();

        ArgumentCaptor<TrailState> trail = ArgumentCaptor.forClass(TrailState.class);
        ArgumentCaptor<List<StopMove>> moves = movesCaptor();
        verify(reader).saveTrail(eq(planId), trail.capture(), moves.capture());
        assertThat(trail.getValue().stop()).isEqualByComparingTo("25000");
        assertThat(trail.getValue().phase()).isEqualTo(TrailPhase.BREAKEVEN);
        assertThat(moves.getValue()).hasSize(1);
        assertThat(moves.getValue().get(0).at()).isEqualTo(at(10, 10));
        verify(alertService).info(eq(planId), eq("futures_stop_moved"),
                contains("stop moved to breakeven 25000.00 (was 24930)"),
                eq("fut_trail:" + planId + ":BREAKEVEN"));
        verifyNoInteractions(closeClient);
    }

    @Test
    void nextTick_nothingNew_noSave_noEmail() {
        when(reader.findOpenPositions()).thenReturn(List.of(position("SIMULATION", "25000.00", "25050", at(10, 10))));
        candles(k("25055", "25010", "25050"), k("25048", "25010", "25030"));  // worse close, stop holds

        scheduler().runCycleOnce();

        verify(reader, never()).saveTrail(any(), any(), any());
        verifyNoInteractions(alertService, closeClient);
    }

    @Test
    void quarterLocked_emailsTheHalfLockMilestone() {
        when(reader.findOpenPositions()).thenReturn(List.of(position("SIMULATION", "25000.00", "25050", at(10, 10))));
        candles(k("25055", "25010", "25050"), k("25065", "25040", "25062.50"));

        scheduler().runCycleOnce();

        verify(alertService).info(eq(planId), eq("futures_stop_moved"),
                contains("stop moved to 25025.00 (was 25000.00), locking +25.00 pts, 25% of the expected profit"),
                eq("fut_trail:" + planId + ":HALF_LOCK"));
    }

    @Test
    void oneCandlePastSeveralMilestones_emailsOnlyTheHighest() {
        when(reader.findOpenPositions()).thenReturn(List.of(position("SIMULATION", "24930", "25030", null)));
        candles(k("25085", "25010", "25080"));                                // 80% in one go

        scheduler().runCycleOnce();

        verify(alertService, times(1)).info(any(), anyString(), anyString(), anyString());
        verify(alertService).info(eq(planId), eq("futures_stop_moved"),
                contains("stop locked at 25050.00 (was 24930): +50.00 pts, 50% of the expected profit"),
                eq("fut_trail:" + planId + ":FULL_LOCK"));
    }

    @Test
    void onlyMovesAfterTheLastRecordedOne_areInserted() {
        when(reader.findOpenPositions()).thenReturn(List.of(position("SIMULATION", "25000.00", "25050", at(10, 10))));
        candles(k("25055", "25010", "25050"), k("25065", "25040", "25060"));  // 2nd moves 25000 → 25020

        scheduler().runCycleOnce();

        ArgumentCaptor<List<StopMove>> moves = movesCaptor();
        verify(reader).saveTrail(eq(planId), any(), moves.capture());
        assertThat(moves.getValue()).singleElement()
                .satisfies(m -> assertThat(m.newStop()).isEqualByComparingTo("25020"));
    }

    @Test
    void trailedStopHit_asksAgent5ToCloseNow() {
        when(reader.findOpenPositions()).thenReturn(List.of(position("SIMULATION", "25050.00", "25075", at(10, 10))));
        candles(k("25080", "25010", "25075"), k("25070", "25049", "25060"));

        scheduler().runCycleOnce();

        verify(closeClient).closeIfExited(planId);
    }

    @Test
    void targetHit_asksAgent5ToCloseNow() {
        when(reader.findOpenPositions()).thenReturn(List.of(sim()));
        candles(k("25101", "25010", "25095"));

        scheduler().runCycleOnce();

        verify(closeClient).closeIfExited(planId);
    }

    @Test
    void livePositions_areLeftToTheBroker() {
        when(reader.findOpenPositions()).thenReturn(List.of(position("LIVE", null, null, null)));
        candles(k("25101", "25010", "25095"));

        scheduler().runCycleOnce();

        verify(reader, never()).saveTrail(any(), any(), any());
        verifyNoInteractions(alertService, closeClient);
    }

    @Test
    void afterTheWatchEnd_theScheduledRunDoesNothing() {
        scheduler(15, 40).runExitCycle();

        verifyNoInteractions(reader, intradayClient);
    }

    private static OffsetDateTime at(int h, int m) {
        return OffsetDateTime.of(2026, 12, 28, h, m, 0, 0, IST);
    }

    private static BigDecimal bd(String s) {
        return new BigDecimal(s);
    }
}
