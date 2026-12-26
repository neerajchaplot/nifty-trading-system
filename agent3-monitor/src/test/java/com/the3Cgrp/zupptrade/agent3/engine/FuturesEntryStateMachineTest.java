package com.the3Cgrp.zupptrade.agent3.engine;

import com.the3Cgrp.zupptrade.agent3.engine.FuturesEntryStateMachine.EntryRule;
import com.the3Cgrp.zupptrade.core.upstox.client.UpstoxIntradayCandleClient.IntradayCandle;
import com.the3Cgrp.zupptrade.shared.enums.FutureArmType;
import com.the3Cgrp.zupptrade.shared.enums.FuturePlanStatus;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Entry FSM (spec §3, Dec-2026 phantom-fill fix) on the real 24-Dec-2026 Camarilla levels:
 * <pre>
 *   H4 25,643.48 · H3 25,584.74 · L3 25,467.26 · L4 25,408.52   (band gap 58.74, half = 29.37)
 *   Sell the rise  entry H3 25,584.74   stop H4 25,643.48   zone 25,555.37 … 25,584.74
 *   Buy the dip    entry L3 25,467.26   stop L4 25,408.52   zone 25,467.26 … 25,496.63
 *   Breakout long  trigger 25,649.35    stop H3             zone 25,649.35 … 25,678.72
 *   Breakdown      trigger 25,402.65    stop L3             zone 25,373.28 … 25,402.65
 * </pre>
 */
class FuturesEntryStateMachineTest {

    private final FuturesEntryStateMachine fsm = new FuturesEntryStateMachine();

    private static final ZoneOffset IST = ZoneOffset.ofHoursMinutes(5, 30);
    private static final BigDecimal GAP = new BigDecimal("58.74");
    private static final BigDecimal HALF_GAP_FRACTION = new BigDecimal("0.5");

    private static final BigDecimal H3 = new BigDecimal("25584.74");
    private static final BigDecimal H4 = new BigDecimal("25643.48");
    private static final BigDecimal L3 = new BigDecimal("25467.26");
    private static final BigDecimal L4 = new BigDecimal("25408.52");
    private static final BigDecimal BREAKOUT_TRIGGER = new BigDecimal("25649.35");
    private static final BigDecimal BREAKDOWN_TRIGGER = new BigDecimal("25402.65");

    private static final OffsetDateTime ARMED_0931 = at(9, 31);
    private static final OffsetDateTime CUTOFF_1445 = at(14, 45);

    // ── fixtures ───────────────────────────────────────────────────────────────

    private static OffsetDateTime at(int h, int m) {
        return OffsetDateTime.of(2026, 12, 24, h, m, 0, 0, IST);
    }

    /** 5-min candle starting at h:m (the candle's time is its start). */
    private static IntradayCandle c(int h, int m, String o, String hi, String lo, String close) {
        return new IntradayCandle(at(h, m), new BigDecimal(o), new BigDecimal(hi),
                new BigDecimal(lo), new BigDecimal(close), 0L);
    }

    private static EntryRule rule(FutureArmType arm, BigDecimal entry, BigDecimal stop, int required,
                                  OffsetDateTime armedAt, boolean pastCutoff) {
        return new EntryRule(arm, entry, stop, GAP, required, HALF_GAP_FRACTION,
                armedAt, CUTOFF_1445, 5, pastCutoff);
    }

    private static EntryRule sellTheRise(OffsetDateTime armedAt) {
        return rule(FutureArmType.SHORT_ROTATION, H3, H4, 2, armedAt, false);
    }

    private static EntryRule buyTheDip() {
        return rule(FutureArmType.LONG_ROTATION, L3, L4, 2, ARMED_0931, false);
    }

    private static EntryRule breakout(int required, OffsetDateTime armedAt, boolean pastCutoff) {
        return rule(FutureArmType.LONG_BREAKOUT, BREAKOUT_TRIGGER, H3, required, armedAt, pastCutoff);
    }

    private static void assertConfirmedAt(EntryDecision d, String price, OffsetDateTime candleEnd) {
        assertThat(d.state()).isEqualTo(FuturePlanStatus.CONFIRMED);
        assertThat(d.fire()).isTrue();
        assertThat(d.triggerPrice()).isEqualByComparingTo(price);
        assertThat(d.triggerAt()).isEqualTo(candleEnd);
    }

    private static List<IntradayCandle> plus(List<IntradayCandle> base, IntradayCandle... more) {
        List<IntradayCandle> all = new ArrayList<>(base);
        all.addAll(List.of(more));
        return all;
    }

    // ── Rotation: sell the rise (reject H3) ────────────────────────────────────

    @Nested
    class SellTheRise {

        /** The 24-Dec phantom: Nifty below L3 all morning, never near H3 → must never fire. */
        private final List<IntradayCandle> dec24Morning = List.of(
                c(9, 15, "25452", "25463", "25430", "25441"),
                c(9, 20, "25441", "25458", "25428", "25449"),
                c(9, 25, "25449", "25455", "25431", "25438"),
                c(9, 30, "25438", "25466", "25436", "25455"),
                c(9, 35, "25455", "25462", "25440", "25447"),
                c(9, 40, "25447", "25451", "25425", "25433"));

        @Test
        void dec24_marketNeverReachesH3_staysArmed_neverFires() {
            EntryDecision d = fsm.evaluate(dec24Morning, sellTheRise(ARMED_0931));
            assertThat(d.state()).isEqualTo(FuturePlanStatus.ARMED);
            assertThat(d.fire()).isFalse();
        }

        @Test
        void dec24_marketNeverReachesH3_expiresAtCutoff() {
            EntryRule pastCutoff = rule(FutureArmType.SHORT_ROTATION, H3, H4, 2, ARMED_0931, true);
            assertThat(fsm.evaluate(dec24Morning, pastCutoff).state()).isEqualTo(FuturePlanStatus.EXPIRED);
        }

        /** 23-Dec shape: closes below H3 from the open but price never touches H3 — the old code fired here. */
        @Test
        void insideTheBandAllMorning_closesBelowH3ButNoTouch_doesNotFire() {
            List<IntradayCandle> insideBand = List.of(
                    c(9, 15, "25520", "25548", "25510", "25540"),
                    c(9, 20, "25540", "25566", "25530", "25555"),
                    c(9, 25, "25555", "25572", "25541", "25549"),
                    c(9, 35, "25549", "25579", "25536", "25560"));   // highs all < 25,584.74
            EntryDecision d = fsm.evaluate(insideBand, sellTheRise(null));
            assertThat(d.state()).isEqualTo(FuturePlanStatus.ARMED);
            assertThat(d.fire()).isFalse();
        }

        @Test
        void touchThenTwoClosesBackBelow_confirmsAtSecondClose() {
            List<IntradayCandle> candles = List.of(
                    c(9, 15, "25525", "25538", "25515", "25532"),
                    c(9, 20, "25532", "25545", "25528", "25540"),
                    c(9, 25, "25540", "25552", "25536", "25548"),
                    c(9, 30, "25548", "25563", "25544", "25557"),
                    c(9, 35, "25560", "25592", "25555", "25571"),   // touches H3, closes below → 1
                    c(9, 40, "25571", "25580", "25558", "25562"));  // closes below, inside zone → 2
            assertConfirmedAt(fsm.evaluate(candles, sellTheRise(ARMED_0931)), "25562", at(9, 45));
        }

        /** Touch persists: a close back above H3 only resets the count (that candle re-touches anyway). */
        @Test
        void closeBackAboveH3_resetsCount_thenTwoClosesBelowConfirm() {
            List<IntradayCandle> candles = List.of(
                    c(9, 35, "25560", "25592", "25555", "25571"),   // touch, below → 1
                    c(9, 40, "25571", "25596", "25566", "25590"),   // closes above → reset to 0
                    c(9, 45, "25590", "25588", "25565", "25570"),   // below → 1
                    c(9, 50, "25570", "25575", "25556", "25560"));  // below, inside zone → 2
            assertConfirmedAt(fsm.evaluate(candles, sellTheRise(ARMED_0931)), "25560", at(9, 55));
        }

        @Test
        void reachesStopBeforeConfirming_invalidates() {
            List<IntradayCandle> candles = List.of(
                    c(9, 35, "25560", "25592", "25555", "25571"),   // touch, below → 1
                    c(9, 40, "25571", "25650", "25566", "25600"));  // high ≥ H4 stop → INVALIDATED
            assertThat(fsm.evaluate(candles, sellTheRise(ARMED_0931)).state())
                    .isEqualTo(FuturePlanStatus.INVALIDATED);
        }

        @Test
        void secondCloseTooFarBelowZone_waits_thenEntersOnCloseBackInsideZone() {
            List<IntradayCandle> tooFar = List.of(
                    c(9, 35, "25560", "25592", "25555", "25571"),   // touch, below → 1
                    c(9, 40, "25571", "25575", "25530", "25540"));  // below → 2, but 25,540 < 25,555.37
            EntryDecision waiting = fsm.evaluate(tooFar, sellTheRise(ARMED_0931));
            assertThat(waiting.state()).isEqualTo(FuturePlanStatus.BREAK_DETECTED);
            assertThat(waiting.reason()).contains("entry zone");

            List<IntradayCandle> backInZone = plus(tooFar,
                    c(9, 45, "25540", "25570", "25538", "25565"));  // still below H3, inside zone → entry
            assertConfirmedAt(fsm.evaluate(backInZone, sellTheRise(ARMED_0931)), "25565", at(9, 50));
        }

        @Test
        void setupThatCompletedBeforeArming_isIgnored_needsFreshTouch() {
            OffsetDateTime armed1012 = at(10, 12);
            List<IntradayCandle> before = List.of(
                    c(9, 35, "25560", "25592", "25555", "25571"),   // touch + 1   (pre-arm)
                    c(9, 40, "25571", "25580", "25558", "25562"),   // 2 → completed BEFORE arming
                    c(9, 45, "25562", "25570", "25550", "25556"),   // below, no touch
                    c(10, 5, "25556", "25574", "25549", "25563"));  // below, no touch (ends 10:10)
            EntryDecision d = fsm.evaluate(before, sellTheRise(armed1012));
            assertThat(d.state()).isEqualTo(FuturePlanStatus.ARMED);
            assertThat(d.fire()).isFalse();

            List<IntradayCandle> freshSetup = plus(before,
                    c(10, 15, "25563", "25590", "25560", "25575"),  // fresh touch, below → 1
                    c(10, 20, "25575", "25578", "25562", "25570")); // below → 2
            assertConfirmedAt(fsm.evaluate(freshSetup, sellTheRise(armed1012)), "25570", at(10, 25));
        }

        @Test
        void stopReachedBeforeArming_resetsInsteadOfInvalidating() {
            OffsetDateTime armed1000 = at(10, 0);
            List<IntradayCandle> candles = List.of(
                    c(9, 35, "25600", "25650", "25560", "25565"),   // touch + stop, but pre-arm → reset
                    c(9, 45, "25565", "25578", "25550", "25560"),   // below H3, no fresh touch yet
                    c(10, 0, "25560", "25590", "25555", "25575"),   // fresh touch (post-arm), below → 1
                    c(10, 5, "25575", "25581", "25560", "25568"));  // below → 2
            assertConfirmedAt(fsm.evaluate(candles, sellTheRise(armed1000)), "25568", at(10, 10));
        }
    }

    // ── Rotation: buy the dip (reclaim L3) ─────────────────────────────────────

    @Nested
    class BuyTheDip {

        @Test
        void touchThenTwoClosesBackAbove_confirms() {
            List<IntradayCandle> candles = List.of(
                    c(9, 35, "25475", "25480", "25460", "25472"),   // low ≤ L3 touch, closes above → 1
                    c(9, 40, "25472", "25490", "25468", "25485"));  // above, inside zone → 2
            assertConfirmedAt(fsm.evaluate(candles, buyTheDip()), "25485", at(9, 45));
        }

        /** 23-Dec phantom long: market above L3 all morning (never dips to it) → must not fire. */
        @Test
        void marketAboveL3AllMorning_neverTouches_doesNotFire() {
            List<IntradayCandle> candles = List.of(
                    c(9, 15, "25500", "25520", "25488", "25510"),
                    c(9, 20, "25510", "25530", "25495", "25525"),
                    c(9, 35, "25525", "25540", "25492", "25530"));  // lows all > 25,467.26
            EntryDecision d = fsm.evaluate(candles, buyTheDip());
            assertThat(d.state()).isEqualTo(FuturePlanStatus.ARMED);
            assertThat(d.fire()).isFalse();
        }
    }

    // ── Breakout / breakdown: 1 close past the buffered trigger ────────────────

    @Nested
    class Breakout {

        @Test
        void oneCloseInsideZone_confirmsAtThatClose() {
            List<IntradayCandle> candles = List.of(
                    c(9, 35, "25640", "25671", "25636", "25662"));  // 25,662 within 25,649.35 … 25,678.72
            assertConfirmedAt(fsm.evaluate(candles, breakout(1, ARMED_0931, false)), "25662", at(9, 40));
        }

        @Test
        void closeBeyondZone_isTooLate_waitsForPullbackIntoZone() {
            List<IntradayCandle> tooFar = List.of(
                    c(9, 35, "25650", "25715", "25646", "25705"));  // 25,705 > 25,678.72 limit
            EntryDecision waiting = fsm.evaluate(tooFar, breakout(1, ARMED_0931, false));
            assertThat(waiting.state()).isEqualTo(FuturePlanStatus.BREAK_DETECTED);
            assertThat(waiting.fire()).isFalse();

            List<IntradayCandle> pullback = plus(tooFar,
                    c(9, 40, "25705", "25708", "25660", "25668"));  // back inside the zone → entry
            assertConfirmedAt(fsm.evaluate(pullback, breakout(1, ARMED_0931, false)), "25668", at(9, 45));
        }

        @Test
        void breakThenCloseBackInsideTrigger_invalidates() {
            List<IntradayCandle> candles = List.of(
                    c(9, 35, "25650", "25715", "25646", "25705"),   // too far, waiting
                    c(9, 40, "25705", "25706", "25630", "25640"));  // closes back below the trigger
            assertThat(fsm.evaluate(candles, breakout(1, ARMED_0931, false)).state())
                    .isEqualTo(FuturePlanStatus.INVALIDATED);
        }

        @Test
        void wickAboveButCloseBelowTrigger_staysArmed() {
            List<IntradayCandle> candles = List.of(
                    c(9, 35, "25630", "25660", "25625", "25645"));  // high pierces, close below trigger
            assertThat(fsm.evaluate(candles, breakout(1, ARMED_0931, false)).state())
                    .isEqualTo(FuturePlanStatus.ARMED);
        }

        /** Bug #2: a breakout that broke and failed before the plan was armed must not fire later. */
        @Test
        void breakoutThatFailedBeforeArming_isIgnored_thenFreshBreakoutEnters() {
            OffsetDateTime armed1012 = at(10, 12);
            List<IntradayCandle> before = List.of(
                    c(9, 20, "25640", "25668", "25636", "25662"),   // broke (pre-arm)
                    c(9, 25, "25662", "25690", "25655", "25684"),
                    c(9, 40, "25684", "25686", "25625", "25630"),   // failed (pre-arm) → reset
                    c(9, 55, "25630", "25634", "25600", "25605"),
                    c(10, 10, "25605", "25618", "25601", "25611")); // post-arm, below trigger
            EntryDecision d = fsm.evaluate(before, breakout(1, armed1012, false));
            assertThat(d.state()).isEqualTo(FuturePlanStatus.ARMED);
            assertThat(d.fire()).isFalse();

            List<IntradayCandle> fresh = plus(before,
                    c(11, 5, "25640", "25672", "25638", "25665"));  // fresh close in the zone
            assertConfirmedAt(fsm.evaluate(fresh, breakout(1, armed1012, false)), "25665", at(11, 10));
        }

        @Test
        void requiredClosesIsConfigurable_twoClosesNeeded() {
            List<IntradayCandle> one = List.of(c(9, 35, "25640", "25671", "25636", "25662"));
            assertThat(fsm.evaluate(one, breakout(2, ARMED_0931, false)).state())
                    .isEqualTo(FuturePlanStatus.BREAK_DETECTED);

            List<IntradayCandle> two = plus(one, c(9, 40, "25662", "25675", "25655", "25670"));
            assertConfirmedAt(fsm.evaluate(two, breakout(2, ARMED_0931, false)), "25670", at(9, 45));
        }

        @Test
        void breakdown_oneCloseBelowTriggerInsideZone_confirms() {
            EntryRule breakdown = rule(FutureArmType.SHORT_BREAKDOWN, BREAKDOWN_TRIGGER, L3, 1, ARMED_0931, false);
            List<IntradayCandle> candles = List.of(
                    c(9, 35, "25410", "25414", "25388", "25395"));  // 25,395 within 25,373.28 … 25,402.65
            assertConfirmedAt(fsm.evaluate(candles, breakdown), "25395", at(9, 40));
        }
    }

    // ── Cutoff (14:45, inclusive of the 14:45 check) ───────────────────────────

    @Nested
    class Cutoff {

        @Test
        void candleCompletingAt1445_canStillConfirm() {
            List<IntradayCandle> candles = List.of(
                    c(14, 40, "25640", "25671", "25636", "25662")); // ends 14:45
            assertConfirmedAt(fsm.evaluate(candles, breakout(1, ARMED_0931, true)), "25662", at(14, 45));
        }

        @Test
        void candleCompletingAfter1445_cannotConfirm_expires() {
            List<IntradayCandle> candles = List.of(
                    c(14, 45, "25640", "25671", "25636", "25662")); // ends 14:50 → ignored
            assertThat(fsm.evaluate(candles, breakout(1, ARMED_0931, true)).state())
                    .isEqualTo(FuturePlanStatus.EXPIRED);
        }
    }
}
