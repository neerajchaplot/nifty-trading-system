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
        // Existing scenarios pin the exact-close behaviour; tolerance has its own nested class below.
        return new EntryRule(arm, entry, stop, GAP, required, HALF_GAP_FRACTION, BigDecimal.ZERO,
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

        /** 30-Dec-2026: reaching the stop while WAITING never cancels a rotation plan — it resets. */
        @Test
        void reachesStopBeforeConfirming_resets_andKeepsWaiting() {
            List<IntradayCandle> candles = List.of(
                    c(9, 35, "25560", "25592", "25555", "25571"),   // touch, below → 1
                    c(9, 40, "25571", "25650", "25566", "25600"));  // high ≥ H4 stop → reset, not cancelled
            EntryDecision d = fsm.evaluate(candles, sellTheRise(ARMED_0931));

            assertThat(d.state()).isEqualTo(FuturePlanStatus.ARMED);
            assertThat(d.fire()).isFalse();
            assertThat(d.reason()).isEqualTo("Went through the stop level 25643.48 before a rejection of "
                    + "25584.74; waiting for a fresh touch of 25584.74");
        }

        /** The plan-008 shape: runs through H4, fails, falls back through H3 with 2 closes below → sells. */
        @Test
        void failedBreakout_fallsBackThroughH3_twoClosesBelow_enters() {
            List<IntradayCandle> candles = List.of(
                    c(9, 35, "25560", "25592", "25555", "25571"),   // touch, below → 1
                    c(9, 40, "25571", "25650", "25566", "25600"),   // reaches H4 → reset
                    c(9, 45, "25600", "25660", "25610", "25630"),   // still at the stop → reset again
                    c(9, 50, "25630", "25632", "25578", "25580"),   // fresh touch of H3, closes below → 1
                    c(9, 55, "25580", "25590", "25560", "25570"));  // below, inside zone → 2 → enter
            assertConfirmedAt(fsm.evaluate(candles, sellTheRise(ARMED_0931)), "25570", at(10, 0));
        }

        /** Coming back down below H3 without the two closes yet: level touched, still waiting. */
        @Test
        void afterTheStop_backBelowH3Once_isLevelTouched() {
            List<IntradayCandle> candles = List.of(
                    c(9, 35, "25560", "25592", "25555", "25571"),
                    c(9, 40, "25571", "25650", "25566", "25600"),   // reaches H4 → reset
                    c(9, 45, "25600", "25602", "25575", "25580"));  // touches H3, closes below → 1 of 2
            EntryDecision d = fsm.evaluate(candles, sellTheRise(ARMED_0931));
            assertThat(d.state()).isEqualTo(FuturePlanStatus.BREAK_DETECTED);
            assertThat(d.reason()).contains("1 of 2");
        }

        @Test
        void throughTheStopUntilTheCutoff_expires() {
            List<IntradayCandle> candles = List.of(
                    c(9, 35, "25560", "25592", "25555", "25571"),
                    c(9, 40, "25571", "25650", "25566", "25600"));
            EntryRule pastCutoff = rule(FutureArmType.SHORT_ROTATION, H3, H4, 2, ARMED_0931, true);
            assertThat(fsm.evaluate(candles, pastCutoff).state()).isEqualTo(FuturePlanStatus.EXPIRED);
        }

        /** Rule 1 (28-Dec-2026): a setup completing beyond the zone is MISSED — back to ARMED, needs a fresh touch. */
        @Test
        void secondCloseTooFarBelowZone_isMissed_backToArmed() {
            List<IntradayCandle> tooFar = List.of(
                    c(9, 35, "25560", "25592", "25555", "25571"),   // touch, below → 1
                    c(9, 40, "25571", "25575", "25530", "25540"));  // below → 2, but 25,540 < 25,555.37 → missed
            EntryDecision d = fsm.evaluate(tooFar, sellTheRise(ARMED_0931));

            assertThat(d.state()).isEqualTo(FuturePlanStatus.ARMED);
            assertThat(d.fire()).isFalse();
            assertThat(d.reason()).contains("Missed").contains("limit 25555.37").contains("fresh touch of 25584.74");
            assertThat(d.lastMiss().at()).isEqualTo(at(9, 45));
            assertThat(d.lastMiss().close()).isEqualByComparingTo("25540");
            assertThat(d.lastMiss().zoneLimit()).isEqualByComparingTo("25555.37");
        }

        @Test
        void afterAMiss_driftBackIntoZoneWithoutTouch_doesNotEnter() {
            List<IntradayCandle> candles = List.of(
                    c(9, 35, "25560", "25592", "25555", "25571"),   // touch, below → 1
                    c(9, 40, "25571", "25575", "25530", "25540"),   // 2, beyond zone → missed
                    c(9, 45, "25540", "25570", "25538", "25565"),   // back in the zone, below H3 — no touch
                    c(9, 50, "25565", "25578", "25560", "25572"));  // still no touch (high < 25,584.74)
            EntryDecision d = fsm.evaluate(candles, sellTheRise(ARMED_0931));

            assertThat(d.state()).isEqualTo(FuturePlanStatus.ARMED);
            assertThat(d.fire()).isFalse();
            assertThat(d.lastMiss().at()).isEqualTo(at(9, 45));
        }

        @Test
        void afterAMiss_freshTouchThenTwoClosesInZone_enters_andStillReportsTheMiss() {
            List<IntradayCandle> candles = List.of(
                    c(9, 35, "25560", "25592", "25555", "25571"),   // touch, below → 1
                    c(9, 40, "25571", "25575", "25530", "25540"),   // 2, beyond zone → missed
                    c(9, 45, "25540", "25570", "25538", "25565"),   // no touch
                    c(9, 50, "25565", "25590", "25560", "25575"),   // FRESH touch, below → 1
                    c(9, 55, "25575", "25580", "25562", "25568"));  // below, inside zone → 2 → entry
            EntryDecision d = fsm.evaluate(candles, sellTheRise(ARMED_0931));

            assertConfirmedAt(d, "25568", at(10, 0));
            assertThat(d.lastMiss().at()).isEqualTo(at(9, 45));
        }

        @Test
        void missCandleThatAlsoTouches_isNotItsOwnFreshTouch() {
            List<IntradayCandle> candles = List.of(
                    c(9, 35, "25560", "25592", "25555", "25571"),   // touch, below → 1
                    c(9, 40, "25571", "25600", "25530", "25540"),   // re-tags H3 but completes beyond zone → missed
                    c(9, 45, "25540", "25570", "25538", "25560"));  // back in zone, no touch → no entry
            EntryDecision d = fsm.evaluate(candles, sellTheRise(ARMED_0931));

            assertThat(d.state()).isEqualTo(FuturePlanStatus.ARMED);
            assertThat(d.fire()).isFalse();
        }

        @Test
        void setupBeyondZoneBeforeArming_isNotReportedAsMissed() {
            List<IntradayCandle> candles = List.of(
                    c(9, 35, "25560", "25592", "25555", "25571"),   // touch, below → 1 (pre-arm)
                    c(9, 40, "25571", "25575", "25530", "25540"));  // 2 beyond zone, but ends 9:45 < arm 10:00
            EntryDecision d = fsm.evaluate(candles, sellTheRise(at(10, 0)));

            assertThat(d.state()).isEqualTo(FuturePlanStatus.ARMED);
            assertThat(d.lastMiss()).isNull();
        }

        @Test
        void normalConfirmation_hasNoMiss() {
            List<IntradayCandle> candles = List.of(
                    c(9, 35, "25560", "25592", "25555", "25571"),
                    c(9, 40, "25571", "25580", "25558", "25562"));
            assertThat(fsm.evaluate(candles, sellTheRise(ARMED_0931)).lastMiss()).isNull();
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

        /** Rule 1, upside: the reclaim completes ABOVE the zone (limit L3 + 29.37 = 25,496.63) → missed. */
        @Test
        void secondCloseTooFarAboveZone_isMissed_pullbackIntoZoneDoesNotEnter() {
            List<IntradayCandle> candles = List.of(
                    c(9, 35, "25475", "25480", "25460", "25472"),   // touch, above → 1
                    c(9, 40, "25472", "25530", "25470", "25525"),   // 2, but 25,525 > 25,496.63 → missed
                    c(9, 45, "25525", "25528", "25488", "25492"));  // pullback into zone, low > L3 → no entry
            EntryDecision d = fsm.evaluate(candles, buyTheDip());

            assertThat(d.state()).isEqualTo(FuturePlanStatus.ARMED);
            assertThat(d.fire()).isFalse();
            assertThat(d.lastMiss().close()).isEqualByComparingTo("25525");
            assertThat(d.lastMiss().zoneLimit()).isEqualByComparingTo("25496.63");
        }

        /** Mirror of the 30-Dec rule: dips through L4 first, then reclaims L3 with 2 closes → buys. */
        @Test
        void throughL4ThenReclaimsL3_enters_notCancelled() {
            List<IntradayCandle> candles = List.of(
                    c(9, 35, "25475", "25480", "25460", "25472"),   // touch, above → 1
                    c(9, 40, "25472", "25474", "25400", "25420"),   // low ≤ L4 stop → reset
                    c(9, 45, "25420", "25475", "25440", "25470"),   // fresh touch of L3, closes above → 1
                    c(9, 50, "25470", "25486", "25465", "25480"));  // above, inside zone → 2 → enter
            assertConfirmedAt(fsm.evaluate(candles, buyTheDip()), "25480", at(9, 55));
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
            EntryDecision d = fsm.evaluate(pullback, breakout(1, ARMED_0931, false));
            assertConfirmedAt(d, "25668", at(9, 45));
            assertThat(d.lastMiss()).isNull();   // the missed-setup rule is rotation-only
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

    // ── Close tolerance (0.10 × band gap), both directions ─────────────────────

    /**
     * Tolerance = 0.10 × 58.74 = 5.874 pts on the 24-Dec levels. Upside arms count a close above
     * level − 5.874; downside arms a close below level + 5.874. Each boundary is pinned to the paisa.
     */
    @Nested
    class CloseTolerance {

        private final BigDecimal tenth = new BigDecimal("0.10");

        private EntryRule tolRule(FutureArmType arm, BigDecimal entry, BigDecimal stop, int required) {
            return new EntryRule(arm, entry, stop, GAP, required, HALF_GAP_FRACTION, tenth,
                    ARMED_0931, CUTOFF_1445, 5, false);
        }

        @Test
        void tolerance_isFractionOfBandGap_zeroWhenUnknown() {
            assertThat(FuturesEntryStateMachine.tolerance(tolRule(FutureArmType.LONG_ROTATION, L3, L4, 2)))
                    .isEqualByComparingTo("5.874");
            assertThat(FuturesEntryStateMachine.tolerance(new EntryRule(FutureArmType.LONG_ROTATION, L3, L4,
                    null, 2, HALF_GAP_FRACTION, tenth, ARMED_0931, CUTOFF_1445, 5, false))).isZero();
            assertThat(FuturesEntryStateMachine.tolerance(new EntryRule(FutureArmType.LONG_ROTATION, L3, L4,
                    GAP, 2, HALF_GAP_FRACTION, null, ARMED_0931, CUTOFF_1445, 5, false))).isZero();
        }

        // Buy the dip (upside): L3 25,467.26 − 5.874 = 25,461.386 — closes must be ABOVE it.
        @Test
        void buyTheDip_closesJustBelowL3_withinTolerance_confirm() {
            List<IntradayCandle> candles = List.of(
                    c(9, 35, "25480", "25482", "25455", "25462.00"),   // touch L3; close 5.26 under it
                    c(9, 40, "25462", "25470", "25458", "25461.39"));  // 0.004 above the tolerant line

            EntryDecision d = fsm.evaluate(candles, tolRule(FutureArmType.LONG_ROTATION, L3, L4, 2));

            assertConfirmedAt(d, "25461.39", at(9, 45));
            assertThat(d.reason()).contains("tolerance 5.87 pts");
        }

        @Test
        void buyTheDip_closeBeyondTolerance_doesNotCount() {
            List<IntradayCandle> candles = List.of(
                    c(9, 35, "25480", "25482", "25455", "25462.00"),
                    c(9, 40, "25462", "25470", "25458", "25461.38"));  // 0.006 below the tolerant line

            EntryDecision d = fsm.evaluate(candles, tolRule(FutureArmType.LONG_ROTATION, L3, L4, 2));

            assertThat(d.state()).isEqualTo(FuturePlanStatus.BREAK_DETECTED);
        }

        @Test
        void buyTheDip_withoutTolerance_sameClosesDoNotConfirm() {
            List<IntradayCandle> candles = List.of(
                    c(9, 35, "25480", "25482", "25455", "25462.00"),
                    c(9, 40, "25462", "25470", "25458", "25461.39"));

            assertThat(fsm.evaluate(candles, buyTheDip()).state()).isEqualTo(FuturePlanStatus.BREAK_DETECTED);
        }

        // Sell the rise (downside): H3 25,584.74 + 5.874 = 25,590.614 — closes must be BELOW it.
        @Test
        void sellTheRise_closesJustAboveH3_withinTolerance_confirm() {
            List<IntradayCandle> candles = List.of(
                    c(9, 35, "25570", "25596", "25568", "25590.00"),   // touch H3; close 5.26 over it
                    c(9, 40, "25590", "25595", "25585", "25590.61"));  // 0.004 below the tolerant line

            EntryDecision d = fsm.evaluate(candles, tolRule(FutureArmType.SHORT_ROTATION, H3, H4, 2));

            assertConfirmedAt(d, "25590.61", at(9, 45));
        }

        @Test
        void sellTheRise_closeBeyondTolerance_doesNotCount() {
            List<IntradayCandle> candles = List.of(
                    c(9, 35, "25570", "25596", "25568", "25590.00"),
                    c(9, 40, "25590", "25595", "25585", "25590.62"));

            assertThat(fsm.evaluate(candles, tolRule(FutureArmType.SHORT_ROTATION, H3, H4, 2)).state())
                    .isEqualTo(FuturePlanStatus.BREAK_DETECTED);
        }

        // Breakout long (upside): 25,649.35 − 5.874 = 25,643.476.
        @Test
        void breakout_closeJustUnderTrigger_withinTolerance_confirms() {
            EntryDecision d = fsm.evaluate(List.of(c(9, 35, "25630", "25648", "25628", "25643.48")),
                    tolRule(FutureArmType.LONG_BREAKOUT, BREAKOUT_TRIGGER, H3, 1));

            assertConfirmedAt(d, "25643.48", at(9, 40));
        }

        @Test
        void breakout_closeBeyondTolerance_staysArmed() {
            EntryDecision d = fsm.evaluate(List.of(c(9, 35, "25630", "25648", "25628", "25643.47")),
                    tolRule(FutureArmType.LONG_BREAKOUT, BREAKOUT_TRIGGER, H3, 1));

            assertThat(d.state()).isEqualTo(FuturePlanStatus.ARMED);
        }

        // Breakdown (downside): 25,402.65 + 5.874 = 25,408.524.
        @Test
        void breakdown_closeJustOverTrigger_withinTolerance_confirms() {
            EntryDecision d = fsm.evaluate(List.of(c(9, 35, "25420", "25422", "25404", "25408.52")),
                    tolRule(FutureArmType.SHORT_BREAKDOWN, BREAKDOWN_TRIGGER, L3, 1));

            assertConfirmedAt(d, "25408.52", at(9, 40));
        }

        @Test
        void breakdown_closeBeyondTolerance_staysArmed() {
            EntryDecision d = fsm.evaluate(List.of(c(9, 35, "25420", "25422", "25404", "25408.53")),
                    tolRule(FutureArmType.SHORT_BREAKDOWN, BREAKDOWN_TRIGGER, L3, 1));

            assertThat(d.state()).isEqualTo(FuturePlanStatus.ARMED);
        }

        @Test
        void breakout_invalidation_usesTheSameTolerantLine() {
            IntradayCandle broke = c(9, 35, "25640", "25655", "25638", "25650.00");
            EntryRule twoCloses = tolRule(FutureArmType.LONG_BREAKOUT, BREAKOUT_TRIGGER, H3, 2);

            // Second close inside the tolerance still counts → confirms (2 of 2).
            assertConfirmedAt(fsm.evaluate(List.of(broke, c(9, 40, "25650", "25652", "25640", "25643.48")), twoCloses),
                    "25643.48", at(9, 45));
            // Second close past the tolerance → back inside → invalidated.
            assertThat(fsm.evaluate(List.of(broke, c(9, 40, "25650", "25652", "25640", "25643.47")), twoCloses)
                    .state()).isEqualTo(FuturePlanStatus.INVALIDATED);
        }
    }

    // ── Replay: 28-Dec-2026, FUT-20261228-004 (buy the dip at L3) ──────────────

    /**
     * The real plan that missed: L3 25,213.51 · L4 25,146.61 (gap 66.90 → zone limit 25,246.96,
     * tolerance 0.10 → 6.69, so a close counts above 25,206.82). Armed 09:15:39.
     *
     * <p>Closes 09:30–10:40 are the user's NSE 5-min closes (each labelled by its END time; a
     * candle's time here is its START, so the 09:50 close is the 09:45 candle). The 09:20 and 09:25
     * closes were not in that feed and are placeholders below L3, consistent with the 09:20 log
     * "Touched 25213.51; 0 of 2 close(s) back inside". Highs/lows are close ±3 (the lows never get
     * near the 25,146.61 stop).
     */
    @Nested
    class Replay28Dec {

        private final BigDecimal l3 = new BigDecimal("25213.51");
        private final BigDecimal l4 = new BigDecimal("25146.61");
        private final BigDecimal gap = new BigDecimal("66.90");

        private OffsetDateTime d28(int h, int m) {
            return OffsetDateTime.of(2026, 12, 28, h, m, 0, 0, IST);
        }

        /** Candle starting at h:m, opening at the previous close. */
        private IntradayCandle k(int h, int m, String open, String close) {
            BigDecimal o = new BigDecimal(open), cl = new BigDecimal(close);
            return new IntradayCandle(d28(h, m), o, o.max(cl).add(BigDecimal.valueOf(3)),
                    o.min(cl).subtract(BigDecimal.valueOf(3)), cl, 0L);
        }

        private List<IntradayCandle> dayTo1040() {
            return List.of(
                    new IntradayCandle(d28(9, 15), new BigDecimal("25340"), new BigDecimal("25345"),
                            new BigDecimal("25200"), new BigDecimal("25195.00"), 0L),   // touch (placeholder close)
                    k(9, 20, "25195.00", "25185.00"),                                    // placeholder
                    k(9, 25, "25185.00", "25179.25"),
                    k(9, 30, "25179.25", "25198.10"),
                    k(9, 35, "25198.10", "25181.55"),
                    k(9, 40, "25181.55", "25217.20"),   // 1st close back above L3
                    k(9, 45, "25217.20", "25208.40"),   // 5.11 under L3 — inside the 6.69 tolerance
                    k(9, 50, "25208.40", "25197.25"),
                    k(9, 55, "25197.25", "25179.60"),
                    k(10, 0, "25179.60", "25176.00"),
                    k(10, 5, "25176.00", "25179.60"),
                    k(10, 10, "25179.60", "25206.75"),  // the whisker: 6.76 under L3
                    k(10, 15, "25206.75", "25299.80"),  // +93 reversal candle
                    k(10, 20, "25299.80", "25296.35"),
                    k(10, 25, "25296.35", "25295.00"),
                    k(10, 30, "25295.00", "25309.75"),
                    k(10, 35, "25309.75", "25306.55"));
        }

        private EntryRule rule(BigDecimal toleranceFraction) {
            return new EntryRule(FutureArmType.LONG_ROTATION, l3, l4, gap, 2, HALF_GAP_FRACTION,
                    toleranceFraction, d28(9, 15).plusSeconds(39),
                    d28(14, 45), 5, false);
        }

        /**
         * Through 12:15. The 10:45–12:10 closes are placeholders above the zone limit (the plan saw
         * nothing in the zone until 12:15); the 12:15 close 25,246.70 is the real one that filled live.
         * Lows stay well above L3 — no fresh touch (assumption: the real lows were not supplied).
         */
        private List<IntradayCandle> dayTo1215() {
            List<IntradayCandle> all = new ArrayList<>(dayTo1040());
            String prev = "25306.55";
            String[] placeholders = {"25290.00", "25282.00", "25275.00", "25270.00", "25268.00", "25265.00",
                    "25262.00", "25260.00", "25258.00", "25255.00", "25252.00", "25250.00",
                    "25262.00", "25270.00", "25265.00", "25258.00", "25254.00", "25251.00"};
            OffsetDateTime t = d28(10, 40);
            for (String close : placeholders) {
                all.add(k(t.getHour(), t.getMinute(), prev, close));
                prev = close;
                t = t.plusMinutes(5);
            }
            all.add(k(12, 10, prev, "25246.70"));   // the live 12:15 fill: 0.26 inside the 25,246.96 limit
            return all;
        }

        @Test
        void exactCloses_reclaimAt1025RanAway_isMissed() {
            // 10:20 close 25,299.80 = 1, 10:25 close 25,296.35 = 2 — both beyond the 25,246.96 limit.
            EntryDecision d = fsm.evaluate(dayTo1040(), rule(BigDecimal.ZERO));

            assertThat(d.state()).isEqualTo(FuturePlanStatus.ARMED);
            assertThat(d.fire()).isFalse();
            assertThat(d.lastMiss().at()).isEqualTo(d28(10, 25));
            assertThat(d.lastMiss().close()).isEqualByComparingTo("25296.35");
            assertThat(d.lastMiss().zoneLimit()).isEqualByComparingTo("25246.96");
            assertThat(d.reason()).contains("waiting for a fresh touch of 25213.51");
        }

        /** What filled live at 12:15 (the pullback, two hours after the move) must NOT enter any more. */
        @Test
        void exactCloses_1215PullbackIntoZone_noLongerEnters() {
            EntryDecision d = fsm.evaluate(dayTo1215(), rule(BigDecimal.ZERO));

            assertThat(d.state()).isEqualTo(FuturePlanStatus.ARMED);
            assertThat(d.fire()).isFalse();
            assertThat(d.lastMiss().at()).isEqualTo(d28(10, 25));
        }

        @Test
        void exactCloses_freshTouchOfL3After1215_canStillEnter() {
            List<IntradayCandle> candles = new ArrayList<>(dayTo1215());
            candles.add(new IntradayCandle(d28(12, 15), new BigDecimal("25246.70"), new BigDecimal("25249"),
                    new BigDecimal("25210.00"), new BigDecimal("25222.00"), 0L));   // fresh touch of L3, close above → 1
            candles.add(k(12, 20, "25222.00", "25230.00"));                          // above, in zone → 2 → entry

            EntryDecision d = fsm.evaluate(candles, rule(BigDecimal.ZERO));

            assertThat(d.state()).isEqualTo(FuturePlanStatus.CONFIRMED);
            assertThat(d.triggerPrice()).isEqualByComparingTo("25230.00");
            assertThat(d.triggerAt()).isEqualTo(d28(12, 25));
            assertThat(d.lastMiss().at()).isEqualTo(d28(10, 25));
        }

        @Test
        void tenthOfGapTolerance_entersAt0950Close() {
            EntryDecision d = fsm.evaluate(dayTo1040(), rule(new BigDecimal("0.10")));

            assertThat(d.state()).isEqualTo(FuturePlanStatus.CONFIRMED);
            assertThat(d.triggerPrice()).isEqualByComparingTo("25208.40");
            assertThat(d.triggerAt()).isEqualTo(d28(9, 50));
            assertThat(d.reason()).contains("tolerance 6.69 pts");
        }

        @Test
        void tenthOfGap_stillDoesNotCountTheWhisker_byItself() {
            // Only the 10:15 near-miss (6.76 under) — 0.10 × 66.90 = 6.69 does not cover it.
            List<IntradayCandle> fromTen = dayTo1040().stream()
                    .filter(c -> !c.time().isBefore(d28(9, 50))).toList();
            List<IntradayCandle> touchThenFromTen = new ArrayList<>();
            touchThenFromTen.add(dayTo1040().get(0));
            touchThenFromTen.addAll(fromTen);

            EntryDecision d = fsm.evaluate(touchThenFromTen, rule(new BigDecimal("0.10")));

            // The whisker does not count, so the reclaim only completes at 10:25 — beyond the zone → missed.
            assertThat(d.fire()).isFalse();
            assertThat(d.state()).isEqualTo(FuturePlanStatus.ARMED);
            assertThat(d.lastMiss().at()).isEqualTo(d28(10, 25));
        }
    }
}
