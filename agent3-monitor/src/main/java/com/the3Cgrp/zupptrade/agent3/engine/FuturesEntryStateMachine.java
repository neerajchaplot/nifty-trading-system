package com.the3Cgrp.zupptrade.agent3.engine;

import com.the3Cgrp.zupptrade.core.upstox.client.UpstoxIntradayCandleClient.IntradayCandle;
import com.the3Cgrp.zupptrade.shared.enums.FutureArmType;
import com.the3Cgrp.zupptrade.shared.enums.FuturePlanStatus;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * Entry state machine for a single futures arm (spec §3), computed statelessly from the day's
 * completed 5-min candles each tick — restart-safe and fully unit-testable.
 *
 * <h3>Rotation arms — "Sell the rise" (reject H3) / "Buy the dip" (reclaim L3)</h3>
 * Spec: "2× 5-min close back inside <b>after tagging</b> the level".
 * <pre>
 *   touch   : a candle reaches the level   (sell the rise: high ≥ H3 | buy the dip: low ≤ L3)
 *   confirm : N consecutive closes back inside after the touch (close &lt; H3 | close &gt; L3)
 *             — the touching candle's own close can be the first. A close back beyond the level
 *             resets the count (that candle is itself a fresh touch, so the touch never goes stale).
 *   stop    : the stop (H4 | L4) is reached before confirming → NOT a cancellation (30-Dec-2026,
 *             owner decision): nothing is at risk while waiting, so the setup just resets and needs
 *             a FRESH touch on a later candle. E.g. a failed breakout that falls back through H3
 *             with 2 closes below it is still sold. A rotation plan ends only by entering, at the
 *             cutoff (EXPIRED), or by the user's reject.
 *   missed  : the N-th close lands beyond the entry zone → the move ran away without the plan. The
 *             setup is dropped (back to ARMED) and needs a FRESH touch on a later candle; a drift
 *             back into the zone hours later is not the reclaim (28-Dec-2026: 004 entered at 12:15
 *             on a pullback, two hours after the real L3 reclaim). Reported as {@code lastMiss}.
 * </pre>
 * Without the touch the "back inside" condition is simply the market's starting state, which is
 * what produced phantom fills at the open (Dec 2026).
 *
 * <h3>Breakout arms — breakout above H4+buffer / breakdown below L4−buffer</h3>
 * <pre>
 *   confirm : N consecutive closes beyond the trigger (default N = 1)
 *   invalid : a close back inside the trigger after breaking out
 * </pre>
 * No touch rule is needed: the trigger sits on the far side of the market, so a close beyond it
 * can only happen if price really travelled through it.
 *
 * <h3>Rules shared by every arm</h3>
 * <ul>
 *   <li><b>Close tolerance</b> — {@code closeToleranceFraction × bandGap} points of slack on every
 *       confirming close, on the side that lets a near-miss count (Dec 2026: a 28-Dec reclaim of L3
 *       missed by 5 points and the move ran 90+ without the plan). Upside arms (buy the dip,
 *       breakout): a close counts when it is above level − tolerance. Downside arms (sell the rise,
 *       breakdown): below level + tolerance. The touch and the stop stay exact.</li>
 *   <li><b>Entry zone</b> — the confirming close must lie within {@code zoneGapFraction × bandGap}
 *       of the planned entry in the trade's direction. A close further out is "too late": no entry
 *       on that candle. Rotation: the setup is missed and needs a fresh touch (above). Breakout:
 *       keep watching for a later close back inside the zone (a retest of the trigger).</li>
 *   <li><b>Armed time</b> — only candles that close after the plan was armed can confirm or
 *       invalidate it. Earlier candles are context only: a setup that completed or failed before
 *       you armed the plan is ignored (it resets), never acted on.</li>
 *   <li><b>Cutoff</b> — a candle can trigger an entry only if it completed at or before the cutoff;
 *       past the cutoff with no entry → EXPIRED.</li>
 * </ul>
 *
 * States returned: CONFIRMED (fire) | INVALIDATED (breakout arms only) | EXPIRED | BREAK_DETECTED | ARMED.
 * Only completed candles should be passed in (the caller drops the in-progress one).
 */
@Component
public class FuturesEntryStateMachine {

    /**
     * Everything the FSM needs about one plan.
     *
     * @param entry           planned entry: rotation = the band level (H3/L3); breakout = the
     *                        buffered trigger (H4+buffer / L4−buffer)
     * @param stop            planned stop (rotation: H4/L4; breakout: H3/L3); null → no stop check
     * @param bandGap         H4−H3 for upper-band arms, L3−L4 for lower-band arms; null → no zone limit
     * @param zoneGapFraction width of the entry zone as a fraction of the band gap (0.5 = half)
     * @param closeToleranceFraction slack on each confirming close, as a fraction of the band gap
     *                        (0.10 = a tenth); null or 0 → closes must clear the level exactly
     * @param armedAt         when the plan was armed (approved); null → every candle can decide
     * @param cutoffAt        last moment a confirming candle may complete; null → no limit
     * @param pastCutoff      true once the wall clock is at/after the cutoff
     */
    public record EntryRule(
            FutureArmType arm,
            BigDecimal entry,
            BigDecimal stop,
            BigDecimal bandGap,
            int requiredCloses,
            BigDecimal zoneGapFraction,
            BigDecimal closeToleranceFraction,
            OffsetDateTime armedAt,
            OffsetDateTime cutoffAt,
            int intervalMinutes,
            boolean pastCutoff
    ) {}

    public EntryDecision evaluate(List<IntradayCandle> candles, EntryRule rule) {
        return rule.arm().isRotation() ? evaluateRotation(candles, rule) : evaluateBreakout(candles, rule);
    }

    // ── Rotation: touch the level, then N closes back inside ──────────────────

    private EntryDecision evaluateRotation(List<IntradayCandle> candles, EntryRule r) {
        // Sell the rise fades H3 from above (touch = high); buy the dip fades L3 from below (touch = low).
        boolean fadeFromAbove = !r.arm().isLong();
        BigDecimal level = r.entry();
        BigDecimal limit = zoneLimit(r, fadeFromAbove ? -1 : 1);
        BigDecimal tol = tolerance(r);

        boolean touched = false;
        int count = 0;
        EntryDecision.Miss lastMiss = null;
        OffsetDateTime lastStopReach = null;   // end of the last post-arm candle that reached the stop
        for (IntradayCandle c : candles) {
            OffsetDateTime end = end(c, r);
            if (afterCutoff(end, r)) break;
            boolean preArm = preArm(end, r);

            if (!touched) {
                if (!reaches(c, level, fadeFromAbove)) continue;
                touched = true;                               // this candle's close may count as #1
            }
            if (r.stop() != null && reaches(c, r.stop(), fadeFromAbove)) {
                // Went through the stop level before an entry: the setup resets (never cancels) and a
                // later candle must touch the level afresh. Pre-arm, it is context only.
                if (!preArm) lastStopReach = end;
                touched = false;
                count = 0;
                continue;
            }
            if (backInside(c.close(), level, fadeFromAbove, tol)) {
                count++;
                if (count >= r.requiredCloses()) {
                    if (preArm) { touched = false; count = 0; continue; }   // completed before arming: ignore
                    if (withinZone(c.close(), limit, fadeFromAbove ? -1 : 1)) {
                        return EntryDecision.confirmed(c.close(), end, "Touched " + plain(level) + ", then "
                                + r.requiredCloses() + " close(s) back " + (fadeFromAbove ? "below" : "above")
                                + toleranceNote(tol) + "; entry at close " + plain(c.close()), lastMiss);
                    }
                    // Missed (28-Dec-2026 rule): the setup completed beyond the entry zone — the move ran
                    // away without the plan. The setup is spent: a later drift back into the zone is NOT
                    // the reclaim/rejection, so a fresh touch of the level (on a later candle) is required.
                    lastMiss = new EntryDecision.Miss(end, c.close(), limit);
                    touched = false;
                    count = 0;
                }
            } else {
                count = 0;                                    // closed beyond the level again → still testing
            }
        }

        if (r.pastCutoff()) {
            return EntryDecision.of(FuturePlanStatus.EXPIRED, "No confirmed entry before cutoff", lastMiss);
        }
        if (!touched) {
            boolean stopIsLatest = lastStopReach != null
                    && (lastMiss == null || lastStopReach.isAfter(lastMiss.at()));
            String waiting;
            if (stopIsLatest) {
                waiting = "Went through the stop level " + plain(r.stop()) + " before a "
                        + (fadeFromAbove ? "rejection of " : "reclaim of ") + plain(level)
                        + "; waiting for a fresh touch of " + plain(level);
            } else if (lastMiss != null) {
                waiting = "Missed: setup completed at close " + plain(lastMiss.close()) + ", beyond the entry zone (limit "
                        + plain(lastMiss.zoneLimit()) + "); waiting for a fresh touch of " + plain(level);
            } else {
                waiting = "Waiting for price to touch " + plain(level);
            }
            return EntryDecision.of(FuturePlanStatus.ARMED, waiting, lastMiss);
        }
        return EntryDecision.of(FuturePlanStatus.BREAK_DETECTED,
                "Touched " + plain(level) + "; " + count + " of " + r.requiredCloses() + " close(s) back inside",
                lastMiss);
    }

    // ── Breakout / breakdown: N closes beyond the trigger ─────────────────────

    private EntryDecision evaluateBreakout(List<IntradayCandle> candles, EntryRule r) {
        boolean isLong = r.arm().isLong();
        BigDecimal trigger = r.entry();
        BigDecimal limit = zoneLimit(r, isLong ? 1 : -1);
        BigDecimal tol = tolerance(r);

        int count = 0;
        for (IntradayCandle c : candles) {
            OffsetDateTime end = end(c, r);
            if (afterCutoff(end, r)) break;
            boolean preArm = preArm(end, r);

            if (beyond(c.close(), trigger, isLong, tol)) {
                count++;
                if (count >= r.requiredCloses() && !preArm && withinZone(c.close(), limit, isLong ? 1 : -1)) {
                    return EntryDecision.confirmed(c.close(), end, count + " close(s) "
                            + (isLong ? "above " : "below ") + plain(trigger) + toleranceNote(tol)
                            + "; entry at close " + plain(c.close()));
                }
                // Not enough closes yet, still before arming, or too late (beyond the zone): keep watching.
            } else if (count > 0) {
                if (preArm) { count = 0; continue; }          // a break that failed before arming: context only
                return EntryDecision.of(FuturePlanStatus.INVALIDATED,
                        "Closed back inside " + plain(trigger) + " after breaking out");
            }
        }

        if (r.pastCutoff()) {
            return EntryDecision.of(FuturePlanStatus.EXPIRED, "No confirmed entry before cutoff");
        }
        if (count == 0) {
            return EntryDecision.of(FuturePlanStatus.ARMED, "Waiting for a close "
                    + (isLong ? "above " : "below ") + plain(trigger));
        }
        String waiting = count >= r.requiredCloses()
                ? "Broke out but closed beyond the entry zone (limit " + plain(limit) + "); waiting for a close back inside it"
                : count + " of " + r.requiredCloses() + " close(s) beyond " + plain(trigger) + "; awaiting confirmation";
        return EntryDecision.of(FuturePlanStatus.BREAK_DETECTED, waiting);
    }

    // ── helpers ────────────────────────────────────────────────────────────────

    /** Candle end = start + interval (the IntradayCandle time is the candle's start). */
    private static OffsetDateTime end(IntradayCandle c, EntryRule r) {
        return c.time().plusMinutes(r.intervalMinutes());
    }

    /** A candle that completed after the cutoff may not trigger anything. */
    private static boolean afterCutoff(OffsetDateTime end, EntryRule r) {
        return r.cutoffAt() != null && end.isAfter(r.cutoffAt());
    }

    /** True when the candle completed at/before the arm time — context only, never a decision. */
    private static boolean preArm(OffsetDateTime end, EntryRule r) {
        return r.armedAt() != null && !end.isAfter(r.armedAt());
    }

    /** Entry-zone edge: planned entry ± fraction × band gap in the trade's direction. Null → no limit. */
    private static BigDecimal zoneLimit(EntryRule r, int sign) {
        if (r.bandGap() == null || r.zoneGapFraction() == null) return null;
        BigDecimal half = r.bandGap().multiply(r.zoneGapFraction());
        return r.entry().add(half.multiply(BigDecimal.valueOf(sign))).setScale(2, RoundingMode.HALF_UP);
    }

    /** sign +1: price must be ≤ limit (zone extends upward); sign −1: price must be ≥ limit. */
    private static boolean withinZone(BigDecimal price, BigDecimal limit, int sign) {
        if (limit == null) return true;
        return sign > 0 ? price.compareTo(limit) <= 0 : price.compareTo(limit) >= 0;
    }

    /** fromAbove: the candle's high reaches x; otherwise its low reaches x. */
    private static boolean reaches(IntradayCandle c, BigDecimal x, boolean fromAbove) {
        return fromAbove ? c.high().compareTo(x) >= 0 : c.low().compareTo(x) <= 0;
    }

    /** Close tolerance in points = fraction × band gap; 0 when either is unknown (exact behaviour). */
    static BigDecimal tolerance(EntryRule r) {
        if (r.bandGap() == null || r.closeToleranceFraction() == null || r.closeToleranceFraction().signum() <= 0) {
            return BigDecimal.ZERO;
        }
        return r.bandGap().multiply(r.closeToleranceFraction());
    }

    /**
     * Rotation: back inside the band = below H3 + tol (fade from above, a downside entry) or
     * above L3 − tol (fade from below, an upside entry).
     */
    private static boolean backInside(BigDecimal close, BigDecimal level, boolean fromAbove, BigDecimal tol) {
        return fromAbove ? close.compareTo(level.add(tol)) < 0 : close.compareTo(level.subtract(tol)) > 0;
    }

    /** Breakout: LONG close above trigger − tol; SHORT (breakdown) close below trigger + tol. */
    private static boolean beyond(BigDecimal close, BigDecimal trigger, boolean isLong, BigDecimal tol) {
        return isLong ? close.compareTo(trigger.subtract(tol)) > 0 : close.compareTo(trigger.add(tol)) < 0;
    }

    private static String toleranceNote(BigDecimal tol) {
        return tol.signum() > 0 ? " (tolerance " + tol.setScale(2, RoundingMode.HALF_UP).toPlainString() + " pts)" : "";
    }

    private static String plain(BigDecimal v) {
        return v == null ? "—" : v.toPlainString();
    }
}
