package com.the3Cgrp.zupptrade.core.futures;

import com.the3Cgrp.zupptrade.core.futures.FuturesExitEngine.ExitKind;
import com.the3Cgrp.zupptrade.core.futures.FuturesExitEngine.Milestone;
import com.the3Cgrp.zupptrade.core.futures.FuturesExitEngine.Position;
import com.the3Cgrp.zupptrade.core.futures.FuturesExitEngine.TrailPhase;
import com.the3Cgrp.zupptrade.core.futures.FuturesExitEngine.Walk;
import com.the3Cgrp.zupptrade.core.upstox.client.UpstoxIntradayCandleClient.IntradayCandle;
import com.the3Cgrp.zupptrade.shared.enums.TradeDirection;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Trailing stop + exit walk. Long: fill 25000, target 25100 (expected profit 100), stop 24930 (risk 70).
 * The reward schedule: breakeven at 50% (close 25050), cap +50 locked at 75% (close 25075), 2 pts per
 * pt between. Most tests pin that schedule alone ({@code engine}, risk trigger off); the risk trigger
 * (breakeven at half the risk, 31-Dec-2026) has its own nested class on the shipped defaults.
 */
class FuturesExitEngineTest {

    private static final ZoneOffset IST = ZoneOffset.ofHoursMinutes(5, 30);
    /** Fill at the END of the 10:00 confirming candle → walking starts with the 10:05 candle. */
    private static final OffsetDateTime FILL = at(10, 5);

    /** Reward schedule only (breakeven-risk-fraction = 0): the pre-31-Dec rule. */
    private final FuturesExitEngine engine = new FuturesExitEngine(rewardOnly());
    /** Shipped defaults: breakeven at half the risk OR halfway to the target, whichever first. */
    private final FuturesExitEngine defaults = new FuturesExitEngine(new TrailingStopProperties());

    private static TrailingStopProperties rewardOnly() {
        TrailingStopProperties p = new TrailingStopProperties();
        p.setBreakevenRiskFraction(BigDecimal.ZERO);
        return p;
    }

    private static final Position LONG = new Position(TradeDirection.LONG,
            bd("25000"), FILL, bd("25100"), bd("24930"));
    private static final Position SHORT = new Position(TradeDirection.SHORT,
            bd("25000"), FILL, bd("24900"), bd("25070"));

    /** Builds consecutive 5-min candles from 10:05 onward: each entry {high, low, close}. */
    private static List<IntradayCandle> candles(String[]... hlc) {
        List<IntradayCandle> out = new ArrayList<>();
        OffsetDateTime t = FILL;
        for (String[] c : hlc) {
            out.add(new IntradayCandle(t, bd(c[2]), bd(c[0]), bd(c[1]), bd(c[2]), 0L));
            t = t.plusMinutes(5);
        }
        return out;
    }

    private static String[] k(String high, String low, String close) {
        return new String[]{high, low, close};
    }

    private Walk walk(Position p, List<IntradayCandle> cs) {
        return engine.walk(cs, p, 5);
    }

    @Nested
    class Long {

        @Test
        void belowHalfway_keepsTheOriginalStop() {
            Walk w = walk(LONG, candles(k("25045", "24990", "25040")));   // 40% of the way

            assertThat(w.exit()).isNull();
            assertThat(w.trail().stop()).isEqualByComparingTo("24930");
            assertThat(w.trail().phase()).isEqualTo(TrailPhase.INITIAL);
            assertThat(w.trail().bestClose()).isEqualByComparingTo("25040");
            assertThat(w.trail().milestone()).isEqualTo(Milestone.NONE);
            assertThat(w.moves()).isEmpty();
        }

        @Test
        void halfwayClose_movesStopToBreakeven() {
            Walk w = walk(LONG, candles(k("25055", "25010", "25050")));   // 50%

            assertThat(w.trail().stop()).isEqualByComparingTo("25000");
            assertThat(w.trail().phase()).isEqualTo(TrailPhase.BREAKEVEN);
            assertThat(w.trail().milestone()).isEqualTo(Milestone.BREAKEVEN);
            assertThat(w.trail().lockedPoints()).isEqualByComparingTo("0");
            assertThat(w.trail().movedAt()).isEqualTo(at(10, 10));         // end of the 10:05 candle
        }

        @Test
        void afterHalfway_stopRisesTwoPointsPerPoint() {
            Walk w = walk(LONG, candles(k("25065", "25010", "25060")));   // 60% → lock 20%

            assertThat(w.trail().stop()).isEqualByComparingTo("25020");
            assertThat(w.trail().phase()).isEqualTo(TrailPhase.TRAILING);
            assertThat(w.trail().milestone()).isEqualTo(Milestone.BREAKEVEN);
        }

        @Test
        void quarterLocked_isTheHalfLockMilestone() {
            Walk w = walk(LONG, candles(k("25065", "25010", "25062.50"))); // 62.5% → lock 25%

            assertThat(w.trail().stop()).isEqualByComparingTo("25025");
            assertThat(w.trail().milestone()).isEqualTo(Milestone.HALF_LOCK);
        }

        @Test
        void threeQuartersOfTheWay_locksTheCap_andHoldsIt() {
            Walk w = walk(LONG, candles(
                    k("25080", "25010", "25075"),   // 75% → cap: stop 25050
                    k("25095", "25070", "25090"),   // 90%: stays at the cap
                    k("25092", "25056", "25058"))); // pull back: never moves down

            assertThat(w.exit()).isNull();
            assertThat(w.trail().stop()).isEqualByComparingTo("25050");
            assertThat(w.trail().phase()).isEqualTo(TrailPhase.LOCKED);
            assertThat(w.trail().milestone()).isEqualTo(Milestone.FULL_LOCK);
            assertThat(w.trail().lockedPoints()).isEqualByComparingTo("50.00");
            assertThat(w.trail().bestClose()).isEqualByComparingTo("25090");
            assertThat(w.moves()).hasSize(1);
        }

        @Test
        void aCandleCannotMoveTheStopAndHitIt() {
            // The 10:05 candle closes at 75% (stop → 25050) but its own low 25040 is below that:
            // the new stop applies only from 10:10 on, so no exit here.
            Walk w = walk(LONG, candles(k("25080", "25040", "25075")));

            assertThat(w.exit()).isNull();
            assertThat(w.trail().stop()).isEqualByComparingTo("25050");
        }

        @Test
        void touchingTheTrailedStop_exitsThere_withLockedProfitInTheReason() {
            Walk w = walk(LONG, candles(
                    k("25080", "25010", "25075"),    // stop → 25050
                    k("25070", "25049", "25060")));  // low touches 25050

            assertThat(w.exit().kind()).isEqualTo(ExitKind.STOP);
            assertThat(w.exit().price()).isEqualByComparingTo("25050");
            assertThat(w.exit().reason()).isEqualTo("Trailing stop (+50.00 pts locked)");
            assertThat(w.exit().candleStart()).isEqualTo(at(10, 10));
        }

        @Test
        void touchingTheBreakevenStop_exitsAtTheFill() {
            Walk w = walk(LONG, candles(
                    k("25055", "25010", "25050"),    // stop → breakeven 25000
                    k("25052", "24995", "25001")));

            assertThat(w.exit().price()).isEqualByComparingTo("25000");
            assertThat(w.exit().reason()).isEqualTo("Breakeven stop");
        }

        @Test
        void originalStop_isPlainStopHit() {
            Walk w = walk(LONG, candles(k("25010", "24925", "24940")));

            assertThat(w.exit().price()).isEqualByComparingTo("24930");
            assertThat(w.exit().reason()).isEqualTo("Stop hit");
        }

        @Test
        void targetTouched_exitsAtTheFullTarget() {
            Walk w = walk(LONG, candles(
                    k("25080", "25010", "25075"),
                    k("25101", "25060", "25095")));

            assertThat(w.exit().kind()).isEqualTo(ExitKind.TARGET);
            assertThat(w.exit().price()).isEqualByComparingTo("25100");
            assertThat(w.exit().reason()).isEqualTo("Target hit");
        }

        @Test
        void oneBarSpanningTargetAndTrailedStop_takesTheStop() {
            Walk w = walk(LONG, candles(
                    k("25080", "25010", "25075"),    // stop → 25050
                    k("25105", "25045", "25080")));  // spans both

            assertThat(w.exit().kind()).isEqualTo(ExitKind.STOP);
            assertThat(w.exit().price()).isEqualByComparingTo("25050");
        }

        @Test
        void candlesBeforeTheFill_areIgnored() {
            List<IntradayCandle> cs = new ArrayList<>();
            cs.add(new IntradayCandle(at(10, 0), bd("25000"), bd("25200"), bd("24800"), bd("25090"), 0L));
            cs.addAll(candles(k("25045", "24990", "25040")));

            Walk w = walk(LONG, cs);

            assertThat(w.exit()).isNull();
            assertThat(w.trail().bestClose()).isEqualByComparingTo("25040");
            assertThat(w.trail().stop()).isEqualByComparingTo("24930");
        }

        @Test
        void everyMoveIsReported_withOldAndNewStop() {
            Walk w = walk(LONG, candles(
                    k("25055", "25010", "25050"),    // → 25000
                    k("25065", "25040", "25060"),    // → 25020
                    k("25080", "25055", "25075")));  // → 25050

            assertThat(w.moves()).extracting(m -> m.newStop().toPlainString())
                    .containsExactly("25000.00", "25020.00", "25050.00");
            assertThat(w.moves().get(1).oldStop()).isEqualByComparingTo("25000");
            assertThat(w.moves().get(2).phase()).isEqualTo(TrailPhase.LOCKED);
            assertThat(w.moves().get(2).at()).isEqualTo(at(10, 20));
        }
    }

    @Nested
    class Short {

        @Test
        void mirror_breakevenThenCap_thenExitAtTheLockedStop() {
            Walk w = walk(SHORT, candles(
                    k("24990", "24945", "24950"),    // 50% → stop 25000
                    k("24960", "24920", "24925"),    // 75% → stop 24950
                    k("24951", "24930", "24945")));  // high touches 24950

            assertThat(w.moves()).extracting(m -> m.newStop().toPlainString())
                    .containsExactly("25000.00", "24950.00");
            assertThat(w.exit().kind()).isEqualTo(ExitKind.STOP);
            assertThat(w.exit().price()).isEqualByComparingTo("24950");
            assertThat(w.exit().reason()).isEqualTo("Trailing stop (+50.00 pts locked)");
        }

        @Test
        void stopNeverMovesUp_onABounce() {
            Walk w = walk(SHORT, candles(
                    k("24990", "24945", "24950"),    // → 25000
                    k("24995", "24960", "24990")));  // bounce: worse close, stop unchanged

            assertThat(w.exit()).isNull();
            assertThat(w.trail().stop()).isEqualByComparingTo("25000");
            assertThat(w.trail().bestClose()).isEqualByComparingTo("24950");
        }
    }

    @Test
    void plan004_numbers_breakevenNearHalfway_capAt25297() {
        // 28 Dec plan 004: fill 25246.70, target 25347.29 (100.59 pts), stop 25179.80.
        Position p = new Position(TradeDirection.LONG, bd("25246.70"), FILL, bd("25347.29"), bd("25179.80"));

        Walk w = walk(p, candles(
                k("25300", "25250", "25297.00"),   // just past halfway → ≈ breakeven
                k("25330", "25290", "25325.00"))); // past 75% → cap

        assertThat(w.moves().get(0).newStop()).isBetween(bd("25246.70"), bd("25246.80"));
        assertThat(w.trail().stop()).isEqualByComparingTo("25297.00"); // 25246.70 + 50.30
        assertThat(w.trail().lockedPoints()).isEqualByComparingTo("50.30");
    }

    @Test
    void disabled_keepsTheOriginalStopAllDay() {
        TrailingStopProperties off = new TrailingStopProperties();
        off.setEnabled(false);
        Walk w = new FuturesExitEngine(off).walk(candles(
                k("25080", "25010", "25075"),
                k("25070", "25040", "25060")), LONG, 5);

        assertThat(w.exit()).isNull();
        assertThat(w.trail().stop()).isEqualByComparingTo("24930");
        assertThat(w.moves()).isEmpty();
    }

    @Test
    void milestoneFor_matchesTheWalk() {
        assertThat(engine.milestoneFor(LONG, null)).isEqualTo(Milestone.NONE);
        assertThat(engine.milestoneFor(LONG, bd("25049.99"))).isEqualTo(Milestone.NONE);
        assertThat(engine.milestoneFor(LONG, bd("25050"))).isEqualTo(Milestone.BREAKEVEN);
        assertThat(engine.milestoneFor(LONG, bd("25062.50"))).isEqualTo(Milestone.HALF_LOCK);
        assertThat(engine.milestoneFor(LONG, bd("25080"))).isEqualTo(Milestone.FULL_LOCK);
        assertThat(engine.milestoneFor(SHORT, bd("24925"))).isEqualTo(Milestone.FULL_LOCK);
    }

    @Test
    void targetOnTheWrongSideOfTheFill_neverTrails() {
        Position p = new Position(TradeDirection.LONG, bd("25000"), FILL, bd("24990"), bd("24930"));
        Walk w = walk(p, candles(k("24995", "24985", "24992")));
        assertThat(w.trail().stop()).isEqualByComparingTo("24930");
    }

    // ── Risk trigger: breakeven at half the risk, whichever comes first (31-Dec-2026, option B) ──

    @Nested
    class RiskTrigger {

        /** FUT-20261231-001 (Sell the rise): fill 25219.30, stop 25348.29 (R 128.99), target 24949.66. */
        private final Position plan001 = new Position(TradeDirection.SHORT,
                bd("25219.30"), FILL, bd("24949.66"), bd("25348.29"));

        @Test
        void plan001_triggerIsHalfTheRisk_notHalfwayToTheFarTarget() {
            // 0.5 × 128.99 = 64.495 < 0.5 × 269.64 = 134.82 → 25219.30 − 64.495 = 25154.81 (rounded)
            assertThat(defaults.breakevenTrigger(plan001)).isEqualByComparingTo("25154.81");
            assertThat(engine.breakevenTrigger(plan001)).isEqualByComparingTo("25084.48");   // reward only
        }

        @Test
        void plan001_replay_breakevenAfterThe25144Close_thenExitsAtTheFill() {
            List<IntradayCandle> day = candles(
                    k("25230", "25150", "25160"),    // +59: not yet
                    k("25165", "25120", "25144.20"), // +75.1 ≥ 64.5 → breakeven from the next candle
                    k("25200", "25140", "25190"),
                    k("25260", "25185", "25250"));   // back above the fill → breakeven stop
            Walk w = defaults.walk(day, plan001, 5);

            assertThat(w.moves()).singleElement().satisfies(m -> {
                assertThat(m.oldStop()).isEqualByComparingTo("25348.29");
                assertThat(m.newStop()).isEqualByComparingTo("25219.30");
                assertThat(m.phase()).isEqualTo(TrailPhase.BREAKEVEN);
                assertThat(m.at()).isEqualTo(at(10, 15));
            });
            assertThat(w.exit().kind()).isEqualTo(ExitKind.STOP);
            assertThat(w.exit().price()).isEqualByComparingTo("25219.30");
            assertThat(w.exit().reason()).isEqualTo("Breakeven stop");
            assertThat(w.trail().milestone()).isEqualTo(Milestone.BREAKEVEN);

            // The old rule on the same day: never moved, still open at the original stop.
            Walk old = engine.walk(day, plan001, 5);
            assertThat(old.exit()).isNull();
            assertThat(old.trail().stop()).isEqualByComparingTo("25348.29");
        }

        @Test
        void long_halfTheRiskClose_movesToBreakeven_beforeHalfway() {
            // risk 70 → trigger +35 (close 25035), earlier than halfway (25050)
            Walk w = defaults.walk(candles(k("25040", "24995", "25035")), LONG, 5);
            assertThat(w.trail().stop()).isEqualByComparingTo("25000");
            assertThat(w.trail().phase()).isEqualTo(TrailPhase.BREAKEVEN);
            assertThat(w.trail().lockedPoints()).isEqualByComparingTo("0");
        }

        @Test
        void long_justShortOfHalfTheRisk_keepsTheOriginalStop() {
            Walk w = defaults.walk(candles(k("25040", "24995", "25034")), LONG, 5);
            assertThat(w.trail().stop()).isEqualByComparingTo("24930");
            assertThat(w.trail().phase()).isEqualTo(TrailPhase.INITIAL);
        }

        @Test
        void betweenTheTwoTriggers_stopWaitsAtBreakeven_trailingStillStartsAtHalfway() {
            Walk w = defaults.walk(candles(
                    k("25040", "24995", "25035"),    // breakeven (risk trigger)
                    k("25048", "25010", "25045"),    // 45% of the reward: still breakeven
                    k("25065", "25030", "25060")),   // 60% → trails to 25020, as before
                    LONG, 5);
            assertThat(w.moves()).hasSize(2);
            assertThat(w.moves().get(0).newStop()).isEqualByComparingTo("25000");
            assertThat(w.moves().get(1).newStop()).isEqualByComparingTo("25020");
            assertThat(w.trail().phase()).isEqualTo(TrailPhase.TRAILING);
        }

        @Test
        void narrowDay_rewardBelowRisk_rewardTriggerComesFirst() {
            // target only +40 (reward 40) with a 70 risk: halfway = +20 < half the risk = +35
            Position narrow = new Position(TradeDirection.LONG, bd("25000"), FILL, bd("25040"), bd("24930"));
            assertThat(defaults.breakevenTrigger(narrow)).isEqualByComparingTo("25020.00");
            Walk w = defaults.walk(candles(k("25025", "24995", "25020")), narrow, 5);
            assertThat(w.trail().phase()).isEqualTo(TrailPhase.BREAKEVEN);
        }

        @Test
        void short_mirror_halfTheRiskClose_movesToBreakeven() {
            // SHORT fill 25000, stop 25070 (risk 70) → trigger close ≤ 24965
            assertThat(defaults.breakevenTrigger(SHORT)).isEqualByComparingTo("24965.00");
            Walk w = defaults.walk(candles(k("25010", "24960", "24965")), SHORT, 5);
            assertThat(w.trail().stop()).isEqualByComparingTo("25000");
            assertThat(w.trail().phase()).isEqualTo(TrailPhase.BREAKEVEN);
        }

        @Test
        void milestoneFor_seesTheRiskTrigger() {
            assertThat(defaults.milestoneFor(LONG, bd("25035"))).isEqualTo(Milestone.BREAKEVEN);
            assertThat(defaults.milestoneFor(LONG, bd("25034"))).isEqualTo(Milestone.NONE);
        }

        @Test
        void trailingOff_noTrigger() {
            TrailingStopProperties off = new TrailingStopProperties();
            off.setEnabled(false);
            assertThat(new FuturesExitEngine(off).breakevenTrigger(LONG)).isNull();
        }

        @Test
        void riskFractionOutOfRange_isRejected() {
            TrailingStopProperties bad = new TrailingStopProperties();
            bad.setBreakevenRiskFraction(new BigDecimal("1.5"));
            assertThatThrownBy(() -> new FuturesExitEngine(bad)).isInstanceOf(IllegalArgumentException.class);
            bad.setBreakevenRiskFraction(new BigDecimal("-0.1"));
            assertThatThrownBy(() -> new FuturesExitEngine(bad)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void invalidConfig_isRejected() {
        TrailingStopProperties bad = new TrailingStopProperties();
        bad.setFullLockFraction(new BigDecimal("0.40"));          // not above the start (0.50)
        assertThatThrownBy(() -> new FuturesExitEngine(bad)).isInstanceOf(IllegalArgumentException.class);
    }

    private static OffsetDateTime at(int h, int m) {
        return OffsetDateTime.of(2026, 12, 28, h, m, 0, 0, IST);
    }

    private static BigDecimal bd(String s) {
        return new BigDecimal(s);
    }
}
