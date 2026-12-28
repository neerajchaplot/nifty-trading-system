package com.the3Cgrp.zupptrade.agent5.service;

import com.the3Cgrp.zupptrade.agent5.service.FuturesCandleReplay.ReplayResult;
import com.the3Cgrp.zupptrade.core.futures.FuturesExitEngine;
import com.the3Cgrp.zupptrade.core.futures.FuturesExitEngine.TrailPhase;
import com.the3Cgrp.zupptrade.core.futures.TrailingStopProperties;
import com.the3Cgrp.zupptrade.core.upstox.client.UpstoxIntradayCandleClient.IntradayCandle;
import com.the3Cgrp.zupptrade.shared.enums.TradeDirection;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Candle-replay exit resolution. Long arm: entry 24280, target 24357, stop 24237, 65 qty.
 * Fill at 09:20; only candles at/after fill count.
 */
class FuturesCandleReplayTest {

    private final FuturesCandleReplay replay =
            new FuturesCandleReplay(new FuturesExitEngine(new TrailingStopProperties()));

    private static final BigDecimal ENTRY = new BigDecimal("24280");
    private static final BigDecimal TARGET = new BigDecimal("24357");
    private static final BigDecimal STOP = new BigDecimal("24237");
    private static final OffsetDateTime FILL =
            OffsetDateTime.of(2026, 8, 3, 9, 20, 0, 0, ZoneOffset.ofHoursMinutes(5, 30));

    /** OHLC candle at 09:`minute`. */
    private IntradayCandle c(int minute, String o, String h, String l, String close) {
        OffsetDateTime t = OffsetDateTime.of(2026, 8, 3, 9, minute, 0, 0, ZoneOffset.ofHoursMinutes(5, 30));
        return new IntradayCandle(t, new BigDecimal(o), new BigDecimal(h), new BigDecimal(l), new BigDecimal(close), 0L);
    }

    @Test
    void longTargetHit_winsAtTarget() {
        ReplayResult r = replay.replay(List.of(
                c(20, "24280", "24300", "24270", "24290"),
                c(25, "24290", "24360", "24285", "24355")), // high 24360 ≥ target
                ENTRY, TARGET, STOP, TradeDirection.LONG, FILL, 65);

        assertThat(r.closeReason()).isEqualTo("Target hit");
        assertThat(r.exitPrice()).isEqualByComparingTo("24357");
        assertThat(r.realizedPnl()).isEqualByComparingTo("5005.00"); // (24357-24280)*65
    }

    @Test
    void longStopHit_losesAtStop() {
        ReplayResult r = replay.replay(List.of(
                c(25, "24280", "24290", "24230", "24240")), // low 24230 ≤ stop
                ENTRY, TARGET, STOP, TradeDirection.LONG, FILL, 65);

        assertThat(r.closeReason()).isEqualTo("Stop hit");
        assertThat(r.exitPrice()).isEqualByComparingTo("24237");
        assertThat(r.realizedPnl()).isEqualByComparingTo("-2795.00"); // (24237-24280)*65
    }

    @Test
    void bothInOneBar_stopWins() {
        ReplayResult r = replay.replay(List.of(
                c(25, "24280", "24360", "24230", "24300")), // high≥target AND low≤stop
                ENTRY, TARGET, STOP, TradeDirection.LONG, FILL, 65);

        assertThat(r.closeReason()).isEqualTo("Stop hit");
        assertThat(r.realizedPnl()).isEqualByComparingTo("-2795.00");
    }

    @Test
    void noTouch_squaresOffAtLastClose() {
        ReplayResult r = replay.replay(List.of(
                c(20, "24280", "24300", "24270", "24290"),
                c(25, "24290", "24310", "24280", "24305")), // never reaches target/stop
                ENTRY, TARGET, STOP, TradeDirection.LONG, FILL, 65);

        assertThat(r.closeReason()).isEqualTo("Square-off");
        assertThat(r.exitPrice()).isEqualByComparingTo("24305");        // last close
        assertThat(r.realizedPnl()).isEqualByComparingTo("1625.00");    // (24305-24280)*65
    }

    @Test
    void ignoresCandlesBeforeFill() {
        ReplayResult r = replay.replay(List.of(
                c(15, "24200", "24360", "24200", "24350"), // BEFORE fill (09:15) — must be ignored
                c(25, "24290", "24300", "24285", "24295")),
                ENTRY, TARGET, STOP, TradeDirection.LONG, FILL, 65);

        assertThat(r.closeReason()).isEqualTo("Square-off"); // pre-fill target spike ignored
    }

    // ── Phantom-fill safety net (Dec 2026) ─────────────────────────────────────

    /** The 24-Dec phantom: "filled" at 25,584.74 while Nifty traded ~25,425–25,466 → Not filled, ₹0. */
    @Test
    void fillPriceNeverTradedAroundFillTime_isNotFilled_zeroPnl() {
        OffsetDateTime fill = OffsetDateTime.of(2026, 12, 24, 9, 35, 0, 169_000_000, ZoneOffset.ofHoursMinutes(5, 30));
        List<IntradayCandle> dec24 = List.of(
                dec24(30, "25438", "25466", "25436", "25455"),
                dec24(35, "25455", "25462", "25440", "25447"),
                dec24(40, "25447", "25451", "25425", "25433"));   // low ≤ target, but no position existed

        ReplayResult r = replay.replay(dec24, new BigDecimal("25584.74"), new BigDecimal("25467.26"),
                new BigDecimal("25643.48"), TradeDirection.SHORT, fill, 130);

        assertThat(r.closeReason()).isEqualTo(FuturesCandleReplay.NOT_FILLED);
        assertThat(r.realizedPnl()).isEqualByComparingTo("0.00");
    }

    /** Missing candle data around the fill must never void a trade — it can't be checked, so replay as usual. */
    @Test
    void noCandlesAroundFillTime_isNotVoided() {
        ReplayResult r = replay.replay(List.of(
                c(55, "24290", "24300", "24285", "24295")),       // 35 min after the fill, nothing nearer
                ENTRY, TARGET, STOP, TradeDirection.LONG, FILL, 65);

        assertThat(r.closeReason()).isEqualTo("Square-off");
    }

    /** New-style fill: at the confirming candle's close, at its END — that candle is never replayed. */
    @Test
    void confirmingCandleIsNotReplayed_replayStartsAtNextCandle() {
        OffsetDateTime fillAtEndOf0920Candle =
                OffsetDateTime.of(2026, 8, 3, 9, 25, 0, 0, ZoneOffset.ofHoursMinutes(5, 30));
        ReplayResult r = replay.replay(List.of(
                c(20, "24270", "24360", "24268", "24280"),        // confirming candle: spikes to target, closes at fill
                c(25, "24280", "24300", "24275", "24290")),       // after the fill: no target/stop
                ENTRY, TARGET, STOP, TradeDirection.LONG, fillAtEndOf0920Candle, 65);

        assertThat(r.closeReason()).isEqualTo("Square-off"); // the pre-fill spike inside the confirming candle is ignored
        assertThat(r.realizedPnl()).isEqualByComparingTo("650.00"); // (24290-24280)*65
    }

    private IntradayCandle dec24(int minute, String o, String h, String l, String close) {
        OffsetDateTime t = OffsetDateTime.of(2026, 12, 24, 9, minute, 0, 0, ZoneOffset.ofHoursMinutes(5, 30));
        return new IntradayCandle(t, new BigDecimal(o), new BigDecimal(h), new BigDecimal(l), new BigDecimal(close), 0L);
    }

    @Test
    void shortArm_targetIsBelow_stopIsAbove() {
        // SHORT: entry 24357, target 24277 (below), stop 24397 (above).
        BigDecimal entry = new BigDecimal("24357");
        BigDecimal target = new BigDecimal("24277");
        BigDecimal stop = new BigDecimal("24397");
        ReplayResult r = replay.replay(List.of(
                c(25, "24357", "24360", "24270", "24280")), // low 24270 ≤ target
                entry, target, stop, TradeDirection.SHORT, FILL, 65);

        assertThat(r.closeReason()).isEqualTo("Target hit");
        assertThat(r.realizedPnl()).isEqualByComparingTo("5200.00"); // (24357-24277)*65
    }

    // ── Trailing stop (Dec 2026) ───────────────────────────────────────────────
    // Long 24280 → target 24357 (77 pts): breakeven at close ≥ 24318.50, cap +38.50 at close ≥ 24337.75.

    @Test
    void trailedStop_isHitAfterTheMove_booksTheLockedProfit_notTheOriginalLoss() {
        ReplayResult r = replay.replay(List.of(
                c(20, "24280", "24345", "24275", "24340"),   // 81% → stop locked at 24318.50
                c(25, "24340", "24342", "24310", "24315")),  // falls back through 24318.50
                ENTRY, TARGET, STOP, TradeDirection.LONG, FILL, 65);

        assertThat(r.closeReason()).isEqualTo("Trailing stop (+38.50 pts locked)");
        assertThat(r.exitPrice()).isEqualByComparingTo("24318.50");
        assertThat(r.realizedPnl()).isEqualByComparingTo("2502.50");   // 38.50 × 65
        assertThat(r.trail().phase()).isEqualTo(TrailPhase.LOCKED);
        assertThat(r.exitCandleStart()).isEqualTo(c(25, "0", "0", "0", "0").time());
    }

    @Test
    void intradayCheck_noLevelHit_leavesThePositionOpen_withTheCurrentStop() {
        ReplayResult r = replay.replay(List.of(
                c(20, "24280", "24325", "24275", "24320")),  // 52% → stop just past breakeven, nothing hit
                ENTRY, TARGET, STOP, TradeDirection.LONG, FILL, 65, false);

        assertThat(r.exited()).isFalse();
        assertThat(r.exitPrice()).isNull();
        assertThat(r.realizedPnl()).isNull();
        assertThat(r.trail().stop()).isEqualByComparingTo("24283.00");    // 24280 + 2 × 1.5 pts past halfway
    }

    @Test
    void endOfDay_noLevelHit_stillSquaresOff() {
        ReplayResult r = replay.replay(List.of(
                c(20, "24280", "24325", "24275", "24320")),
                ENTRY, TARGET, STOP, TradeDirection.LONG, FILL, 65, true);

        assertThat(r.closeReason()).isEqualTo("Square-off");
        assertThat(r.exitPrice()).isEqualByComparingTo("24320");
    }
}
