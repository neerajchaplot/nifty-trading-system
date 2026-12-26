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
 *   invalid : the stop (H4 | L4) is reached before confirming → the fade failed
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
 *   <li><b>Entry zone</b> — the confirming close must lie within {@code zoneGapFraction × bandGap}
 *       of the planned entry in the trade's direction. A close further out is "too late": no entry
 *       on that candle, keep watching for a later close back inside the zone.</li>
 *   <li><b>Armed time</b> — only candles that close after the plan was armed can confirm or
 *       invalidate it. Earlier candles are context only: a setup that completed or failed before
 *       you armed the plan is ignored (it resets), never acted on.</li>
 *   <li><b>Cutoff</b> — a candle can trigger an entry only if it completed at or before the cutoff;
 *       past the cutoff with no entry → EXPIRED.</li>
 * </ul>
 *
 * States returned: CONFIRMED (fire) | INVALIDATED | EXPIRED | BREAK_DETECTED | ARMED.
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

        boolean touched = false;
        int count = 0;
        for (IntradayCandle c : candles) {
            OffsetDateTime end = end(c, r);
            if (afterCutoff(end, r)) break;
            boolean preArm = preArm(end, r);

            if (!touched) {
                if (!reaches(c, level, fadeFromAbove)) continue;
                touched = true;                               // this candle's close may count as #1
            }
            if (r.stop() != null && reaches(c, r.stop(), fadeFromAbove)) {
                if (preArm) { touched = false; count = 0; continue; }   // destroyed before arming: reset
                return EntryDecision.of(FuturePlanStatus.INVALIDATED,
                        "Reached the stop " + plain(r.stop()) + " before confirming the "
                                + (fadeFromAbove ? "rejection of " : "reclaim of ") + plain(level));
            }
            if (backInside(c.close(), level, fadeFromAbove)) {
                count++;
                if (count >= r.requiredCloses()) {
                    if (preArm) { touched = false; count = 0; continue; }   // completed before arming: ignore
                    if (withinZone(c.close(), limit, fadeFromAbove ? -1 : 1)) {
                        return EntryDecision.confirmed(c.close(), end, "Touched " + plain(level) + ", then "
                                + r.requiredCloses() + " close(s) back " + (fadeFromAbove ? "below" : "above")
                                + "; entry at close " + plain(c.close()));
                    }
                    // Too late (closed beyond the entry zone): keep watching for a close back inside it.
                }
            } else {
                count = 0;                                    // closed beyond the level again → still testing
            }
        }

        if (r.pastCutoff()) {
            return EntryDecision.of(FuturePlanStatus.EXPIRED, "No confirmed entry before cutoff");
        }
        if (!touched) {
            return EntryDecision.of(FuturePlanStatus.ARMED, "Waiting for price to touch " + plain(level));
        }
        String waiting = count >= r.requiredCloses()
                ? "Confirmed but closed beyond the entry zone (limit " + plain(limit) + "); waiting for a close back inside it"
                : "Touched " + plain(level) + "; " + count + " of " + r.requiredCloses() + " close(s) back inside";
        return EntryDecision.of(FuturePlanStatus.BREAK_DETECTED, waiting);
    }

    // ── Breakout / breakdown: N closes beyond the trigger ─────────────────────

    private EntryDecision evaluateBreakout(List<IntradayCandle> candles, EntryRule r) {
        boolean isLong = r.arm().isLong();
        BigDecimal trigger = r.entry();
        BigDecimal limit = zoneLimit(r, isLong ? 1 : -1);

        int count = 0;
        for (IntradayCandle c : candles) {
            OffsetDateTime end = end(c, r);
            if (afterCutoff(end, r)) break;
            boolean preArm = preArm(end, r);

            if (beyond(c.close(), trigger, isLong)) {
                count++;
                if (count >= r.requiredCloses() && !preArm && withinZone(c.close(), limit, isLong ? 1 : -1)) {
                    return EntryDecision.confirmed(c.close(), end, count + " close(s) "
                            + (isLong ? "above " : "below ") + plain(trigger) + "; entry at close " + plain(c.close()));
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

    /** Rotation: back inside the band = below H3 (fade from above) or above L3 (fade from below). */
    private static boolean backInside(BigDecimal close, BigDecimal level, boolean fromAbove) {
        return fromAbove ? close.compareTo(level) < 0 : close.compareTo(level) > 0;
    }

    /** Breakout: LONG close strictly above the trigger; SHORT close strictly below. */
    private static boolean beyond(BigDecimal close, BigDecimal trigger, boolean isLong) {
        return isLong ? close.compareTo(trigger) > 0 : close.compareTo(trigger) < 0;
    }

    private static String plain(BigDecimal v) {
        return v == null ? "—" : v.toPlainString();
    }
}
