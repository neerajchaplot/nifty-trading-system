package com.the3Cgrp.zupptrade.agent5.service;

import com.the3Cgrp.zupptrade.agent5.client.UpstoxOrderClient;
import com.the3Cgrp.zupptrade.agent5.client.response.TaggedOrdersResponse;
import com.the3Cgrp.zupptrade.agent5.client.response.TaggedOrdersResponse.TaggedOrder;
import com.the3Cgrp.zupptrade.agent5.dto.FuturesCloseResponse;
import com.the3Cgrp.zupptrade.agent5.service.FuturesCloseService.PlanRow;
import com.the3Cgrp.zupptrade.core.alert.AlertService;
import com.the3Cgrp.zupptrade.core.futures.FuturesExitEngine;
import com.the3Cgrp.zupptrade.core.futures.TrailingStopProperties;
import com.the3Cgrp.zupptrade.core.upstox.client.UpstoxIntradayCandleClient.IntradayCandle;
import com.the3Cgrp.zupptrade.shared.enums.FuturePlanStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class FuturesCloseServiceTest {

    private JdbcTemplate jdbc;
    private UpstoxOrderClient orderClient;
    private AlertService alertService;
    private FuturesDayCandleProvider dayCandleProvider;
    private FuturesCloseService service;

    private final UUID planId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        jdbc = mock(JdbcTemplate.class);
        orderClient = mock(UpstoxOrderClient.class);
        alertService = mock(AlertService.class);
        dayCandleProvider = mock(FuturesDayCandleProvider.class);
        service = new FuturesCloseService(jdbc, orderClient, alertService,
                new FuturesCandleReplay(new FuturesExitEngine(new TrailingStopProperties())), dayCandleProvider);

        when(jdbc.queryForObject(anyString(), eq(Integer.class), any())).thenReturn(65); // lot size
    }

    private void stubPlan(PlanRow row) {
        when(jdbc.queryForObject(anyString(), any(RowMapper.class), eq(planId))).thenReturn(row);
    }

    // ── LIVE (by-tag) ──────────────────────────────────────────────────────────

    private PlanRow live(FuturePlanStatus status, String arm, String target, String stop,
                         String realized, String reason) {
        return new PlanRow(status, arm, new BigDecimal(target), new BigDecimal(stop),
                null, null, 0, realized == null ? null : new BigDecimal(realized), reason, "LIVE", "FUT-TEST-001");
    }

    private TaggedOrder order(String txn, int qty, String avg) {
        return new TaggedOrder("O-" + txn, "corr", "complete", txn, "NSE_FO|63812",
                qty, qty, 0, new BigDecimal(avg), "ZUPP_TAG");
    }

    private void stubOrders(TaggedOrder... orders) {
        when(orderClient.getOrderDetailsByTag(anyString()))
                .thenReturn(new TaggedOrdersResponse("success", List.of(orders)));
    }

    @Test
    void live_longTargetHit_booksPositivePnl() {
        stubPlan(live(FuturePlanStatus.FILLED, "LONG_ROTATION", "24357", "24237", null, null));
        stubOrders(order("BUY", 65, "24280"), order("SELL", 65, "24357"));

        FuturesCloseResponse res = service.closePlan(planId);

        assertThat(res.status()).isEqualTo("CLOSED");
        assertThat(res.realizedPnl()).isEqualByComparingTo("5005.00");
        assertThat(res.closeReason()).isEqualTo("Target hit");
    }

    @Test
    void live_noRoundTrip_raisesCriticalAlert_notClosed() {
        stubPlan(live(FuturePlanStatus.FILLED, "LONG_ROTATION", "24357", "24237", null, null));
        stubOrders(order("BUY", 65, "24280")); // entry only, no exit

        FuturesCloseResponse res = service.closePlan(planId);

        assertThat(res.status()).isEqualTo("UNRESOLVED");
        verify(alertService).critical(eq(planId), eq("futures_eod_unresolved"), anyString());
    }

    @Test
    void alreadyClosed_isIdempotent_noBrokerCall() {
        stubPlan(live(FuturePlanStatus.CLOSED, "LONG_ROTATION", "24357", "24237", "5005.00", "Target hit"));

        FuturesCloseResponse res = service.closePlan(planId);

        assertThat(res.status()).isEqualTo("CLOSED");
        verify(orderClient, never()).getOrderDetailsByTag(any());
    }

    // ── SIMULATION (candle replay) ─────────────────────────────────────────────

    @Test
    void simulation_replaysCandles_booksPnl_noBrokerCall() {
        OffsetDateTime fill = OffsetDateTime.of(2026, 8, 3, 9, 20, 0, 0, ZoneOffset.ofHoursMinutes(5, 30));
        PlanRow sim = new PlanRow(FuturePlanStatus.FILLED, "LONG_ROTATION",
                new BigDecimal("24357"), new BigDecimal("24237"),   // target, stop
                new BigDecimal("24280"), fill, 1,                    // fill_price, activated_at, lots
                null, null, "SIMULATION", "FUT-TEST-001");
        stubPlan(sim);
        when(dayCandleProvider.todayNifty5m()).thenReturn(List.of(
                candle(20, "24280", "24300", "24270", "24290"),
                candle(25, "24290", "24360", "24285", "24355"))); // high 24360 ≥ target

        FuturesCloseResponse res = service.closePlan(planId);

        assertThat(res.status()).isEqualTo("CLOSED");
        assertThat(res.realizedPnl()).isEqualByComparingTo("5005.00"); // (24357-24280)*65
        assertThat(res.closeReason()).isEqualTo("Target hit");
        verify(orderClient, never()).getOrderDetailsByTag(any());       // no broker call in sim
        verify(jdbc).update(contains("status = 'CLOSED'"), eq(new BigDecimal("5005.00")), eq("Target hit"),
                eq(new BigDecimal("24237")), eq("INITIAL"), eq(new BigDecimal("24290")), eq(planId));
        verify(alertService).info(eq(planId), eq("futures_closed"),
                contains("FUT-TEST-001 (LONG_ROTATION) closed: Target hit at 24357"), eq("fut_closed:" + planId));
    }

    /** Phantom fill (24-Dec shape): recorded fill price never traded → VOIDED, ₹0, critical alert, not CLOSED. */
    @Test
    void simulation_fillPriceNeverTraded_voidsPlan_withCriticalAlert() {
        OffsetDateTime fill = OffsetDateTime.of(2026, 8, 3, 9, 25, 0, 0, ZoneOffset.ofHoursMinutes(5, 30));
        PlanRow sim = new PlanRow(FuturePlanStatus.FILLED, "SHORT_ROTATION",
                new BigDecimal("24170"), new BigDecimal("24340"),   // target, stop
                new BigDecimal("24290"), fill, 2,                    // "filled" at 24,290 …
                null, null, "SIMULATION", "FUT-TEST-001");
        stubPlan(sim);
        when(dayCandleProvider.todayNifty5m()).thenReturn(List.of(
                candle(25, "24200", "24215", "24180", "24190"),     // … while Nifty traded 24,160–24,215
                candle(30, "24190", "24195", "24160", "24165")));

        FuturesCloseResponse res = service.closePlan(planId);

        assertThat(res.status()).isEqualTo("VOIDED");
        assertThat(res.realizedPnl()).isEqualByComparingTo("0");
        verify(jdbc).update(contains("status = 'VOIDED'"), contains("Not filled"), eq(planId));
        verify(jdbc, never()).update(contains("status = 'CLOSED'"), any(), any(), any());
        verify(alertService).critical(eq(planId), eq("futures_not_filled"), anyString());
    }

    private IntradayCandle candle(int minute, String o, String h, String l, String c) {
        OffsetDateTime t = OffsetDateTime.of(2026, 8, 3, 9, minute, 0, 0, ZoneOffset.ofHoursMinutes(5, 30));
        return new IntradayCandle(t, new BigDecimal(o), new BigDecimal(h), new BigDecimal(l), new BigDecimal(c), 0L);
    }

    // ── Intraday close (Agent 3 exit watcher, onlyIfExited=true) ───────────────

    private PlanRow simLong() {
        OffsetDateTime fill = OffsetDateTime.of(2026, 8, 3, 9, 20, 0, 0, ZoneOffset.ofHoursMinutes(5, 30));
        return new PlanRow(FuturePlanStatus.FILLED, "LONG_ROTATION",
                new BigDecimal("24357"), new BigDecimal("24237"),
                new BigDecimal("24280"), fill, 1, null, null, "SIMULATION", "FUT-TEST-001");
    }

    @Test
    void intraday_simulation_noLevelHit_staysOpen_nothingBooked() {
        stubPlan(simLong());
        when(dayCandleProvider.todayNifty5m()).thenReturn(List.of(
                candle(20, "24280", "24300", "24270", "24290")));

        FuturesCloseResponse res = service.closePlan(planId, true);

        assertThat(res.status()).isEqualTo("FILLED");
        assertThat(res.realizedPnl()).isNull();
        verify(jdbc, never()).update(contains("status = 'CLOSED'"), any(Object[].class));
        verify(alertService, never()).info(any(), eq("futures_closed"), anyString(), anyString());
    }

    @Test
    void intraday_simulation_trailingStopHit_booksAtOnce_andEmails() {
        stubPlan(simLong());
        when(dayCandleProvider.todayNifty5m()).thenReturn(List.of(
                candle(20, "24280", "24345", "24275", "24340"),    // stop locked at 24318.50
                candle(25, "24340", "24342", "24310", "24315")));  // hits it

        FuturesCloseResponse res = service.closePlan(planId, true);

        assertThat(res.status()).isEqualTo("CLOSED");
        assertThat(res.closeReason()).isEqualTo("Trailing stop (+38.50 pts locked)");
        assertThat(res.realizedPnl()).isEqualByComparingTo("2502.50");
        verify(jdbc).update(contains("status = 'CLOSED'"), eq(new BigDecimal("2502.50")),
                eq("Trailing stop (+38.50 pts locked)"), eq(new BigDecimal("24318.50")), eq("LOCKED"),
                eq(new BigDecimal("24340")), eq(planId));
        verify(alertService).info(eq(planId), eq("futures_closed"),
                contains("closed: Trailing stop (+38.50 pts locked) at 24318.50 (09:25 candle)"),
                eq("fut_closed:" + planId));
    }

    @Test
    void intraday_live_isLeftToTheBroker_noBrokerCall_noBooking() {
        stubPlan(live(FuturePlanStatus.FILLED, "LONG_ROTATION", "24357", "24237", null, null));

        FuturesCloseResponse res = service.closePlan(planId, true);

        assertThat(res.status()).isEqualTo("FILLED");
        verify(orderClient, never()).getOrderDetailsByTag(any());
        verify(dayCandleProvider, never()).todayNifty5m();
    }
}
