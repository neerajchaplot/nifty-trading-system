package com.the3Cgrp.zupptrade.core.futures;

import com.the3Cgrp.zupptrade.core.upstox.client.UpstoxIntradayCandleClient.IntradayCandle;
import com.the3Cgrp.zupptrade.shared.enums.TradeDirection;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * Exit resolution for a FILLED futures position: walks the completed 5-min candles after the fill,
 * checking target and stop on each, and trails the stop on the closes (see {@link TrailingStopProperties}).
 *
 * <p>Stateless and deterministic — the whole path is recomputed from the fill on every call, so
 * Agent 3 (every 5 min) and Agent 5 (the close replay) can never disagree. Pattern: a pure domain
 * service (Strategy-free; one rule, config-driven).
 *
 * <p>Per candle, in order:
 * <ol>
 *   <li>stop touched (LONG low ≤ stop / SHORT high ≥ stop) → exit at the stop. Checked before the
 *       target: when one bar spans both we can't know which came first, so assume the worse.</li>
 *   <li>target touched (LONG high ≥ target / SHORT low ≤ target) → exit at the target.</li>
 *   <li>otherwise the candle's close updates the best close, which may move the stop — effective
 *       from the NEXT candle only (a candle never both moves the stop and hits it).</li>
 * </ol>
 * The stop only ever moves in the trade's favour. The caller passes completed candles only.
 *
 * <p>Breakeven fires on the FIRST of two triggers (31-Dec-2026, "option B"): a close half the risk
 * in profit ({@code breakevenRiskFraction × R}) or a close {@code startFraction} of the way to the
 * target. Trailing beyond breakeven still starts at {@code startFraction} of the reward, so between
 * the two the stop simply waits at breakeven.
 */
public class FuturesExitEngine {

    private static final MathContext MC = MathContext.DECIMAL64;

    public enum TrailPhase { INITIAL, BREAKEVEN, TRAILING, LOCKED }

    /** Alert milestones: breakeven, half the cap locked, the cap locked (0 / 25% / 50% by default). */
    public enum Milestone { NONE, BREAKEVEN, HALF_LOCK, FULL_LOCK }

    public enum ExitKind { TARGET, STOP }

    /** A filled position. {@code initialStop} is the slippage-shifted (effective) stop. */
    public record Position(TradeDirection direction, BigDecimal fill, OffsetDateTime fillTime,
                           BigDecimal target, BigDecimal initialStop) {}

    /**
     * The stop as of the last walked candle. {@code bestClose} is null until a post-fill candle
     * closes; {@code lockFraction} is null while the original stop is in force.
     */
    public record TrailState(BigDecimal stop, TrailPhase phase, BigDecimal bestClose,
                             BigDecimal lockFraction, BigDecimal lockedPoints, Milestone milestone,
                             OffsetDateTime movedAt) {}

    /** One stop move: the candle end whose close caused it, and old → new. */
    public record StopMove(OffsetDateTime at, BigDecimal bestClose, BigDecimal oldStop,
                           BigDecimal newStop, TrailPhase phase, BigDecimal lockedPoints) {}

    /** Where the position exited; {@code candleStart} is the start time of the exit candle. */
    public record Exit(ExitKind kind, BigDecimal price, String reason, OffsetDateTime candleStart) {}

    /** Result of a walk. {@code exit} is null while the position is still open. */
    public record Walk(Exit exit, TrailState trail, List<StopMove> moves) {}

    private final TrailingStopProperties props;

    public FuturesExitEngine(TrailingStopProperties props) {
        props.validate();
        this.props = props;
    }

    public TrailingStopProperties properties() {
        return props;
    }

    /**
     * Walks {@code candles} (oldest-first, completed only) that start at or after the fill time.
     * The confirming candle (it ends at the fill) is therefore never walked.
     */
    public Walk walk(List<IntradayCandle> candles, Position p, int intervalMinutes) {
        boolean longSide = p.direction() == TradeDirection.LONG;
        TrailState state = initial(p);
        List<StopMove> moves = new ArrayList<>();

        for (IntradayCandle c : candles) {
            if (c.time().isBefore(p.fillTime())) continue;

            boolean stopHit = longSide ? c.low().compareTo(state.stop()) <= 0
                                       : c.high().compareTo(state.stop()) >= 0;
            if (stopHit) {
                return new Walk(new Exit(ExitKind.STOP, state.stop(), stopReason(state), c.time()), state, moves);
            }
            boolean targetHit = longSide ? c.high().compareTo(p.target()) >= 0
                                         : c.low().compareTo(p.target()) <= 0;
            if (targetHit) {
                return new Walk(new Exit(ExitKind.TARGET, p.target(), "Target hit", c.time()), state, moves);
            }

            BigDecimal best = better(longSide, state.bestClose(), c.close());
            TrailState next = stateFor(p, best, state, c.time().plusMinutes(intervalMinutes));
            if (next.stop().compareTo(state.stop()) != 0) {
                moves.add(new StopMove(next.movedAt(), best, state.stop(), next.stop(),
                        next.phase(), next.lockedPoints()));
            }
            state = next;
        }
        return new Walk(null, state, moves);
    }

    /**
     * The close that moves the stop to breakeven: fill ± the smaller of the two trigger distances
     * (half the risk, half the reward by default). Null when trailing is off or there is no reward.
     */
    public BigDecimal breakevenTrigger(Position p) {
        BigDecimal gain = breakevenGain(p);
        if (gain == null) return null;
        BigDecimal level = p.direction() == TradeDirection.LONG ? p.fill().add(gain) : p.fill().subtract(gain);
        return level.setScale(2, RoundingMode.HALF_UP);
    }

    /** The alert milestone a given best close has reached (NONE for a null best close). */
    public Milestone milestoneFor(Position p, BigDecimal bestClose) {
        BigDecimal lock = lockFraction(p, bestClose);
        return milestone(lock);
    }

    // ── rule ───────────────────────────────────────────────────────────────────

    private TrailState initial(Position p) {
        return new TrailState(p.initialStop(), TrailPhase.INITIAL, null, null, null, Milestone.NONE, null);
    }

    /** New state after a best close; the stop never moves against the trade. */
    private TrailState stateFor(Position p, BigDecimal best, TrailState prev, OffsetDateTime candleEnd) {
        BigDecimal lock = lockFraction(p, best);
        if (lock == null) {
            return new TrailState(prev.stop(), prev.phase(), best, prev.lockFraction(),
                    prev.lockedPoints(), prev.milestone(), prev.movedAt());
        }
        boolean longSide = p.direction() == TradeDirection.LONG;
        BigDecimal lockedPts = lock.multiply(reward(p), MC).setScale(2, RoundingMode.HALF_UP);
        BigDecimal candidate = longSide ? p.fill().add(lockedPts) : p.fill().subtract(lockedPts);
        candidate = candidate.setScale(2, RoundingMode.HALF_UP);

        boolean tighter = longSide ? candidate.compareTo(prev.stop()) > 0 : candidate.compareTo(prev.stop()) < 0;
        if (!tighter) {
            return new TrailState(prev.stop(), prev.phase(), best, prev.lockFraction(),
                    prev.lockedPoints(), prev.milestone(), prev.movedAt());
        }
        TrailPhase phase = lock.signum() == 0 ? TrailPhase.BREAKEVEN
                : lock.compareTo(props.getCapFraction()) >= 0 ? TrailPhase.LOCKED
                : TrailPhase.TRAILING;
        return new TrailState(candidate, phase, best, lock, lockedPts, milestone(lock), candleEnd);
    }

    /**
     * Fraction of the expected profit the stop locks for this best close, or null while the
     * original stop applies (trailing off, no close yet, progress below the start, or no reward).
     */
    private BigDecimal lockFraction(Position p, BigDecimal best) {
        if (!props.isEnabled() || best == null) return null;
        BigDecimal reward = reward(p);
        if (reward.signum() <= 0) return null;
        BigDecimal gained = p.direction() == TradeDirection.LONG
                ? best.subtract(p.fill()) : p.fill().subtract(best);
        BigDecimal progress = gained.divide(reward, MC);
        if (progress.compareTo(props.getStartFraction()) < 0) {
            // Not yet trailing: breakeven only if the close cleared the (earlier) risk trigger.
            BigDecimal trigger = breakevenGain(p);
            return trigger != null && gained.compareTo(trigger) >= 0 ? BigDecimal.ZERO : null;
        }
        BigDecimal span = props.getFullLockFraction().subtract(props.getStartFraction());
        BigDecimal lock = progress.subtract(props.getStartFraction())
                .multiply(props.getCapFraction(), MC)
                .divide(span, MC);
        return lock.min(props.getCapFraction());
    }

    private Milestone milestone(BigDecimal lock) {
        if (lock == null) return Milestone.NONE;
        if (lock.compareTo(props.getCapFraction()) >= 0) return Milestone.FULL_LOCK;
        BigDecimal half = props.getCapFraction().divide(BigDecimal.TWO, MC);
        if (lock.compareTo(half) >= 0) return Milestone.HALF_LOCK;
        return Milestone.BREAKEVEN;
    }

    /**
     * Points of gain that move the stop to breakeven: min(startFraction × reward, breakevenRiskFraction × R),
     * the risk part only when it is on (> 0) and the stop lies on the loss side. Null with no reward.
     */
    private BigDecimal breakevenGain(Position p) {
        if (!props.isEnabled()) return null;
        BigDecimal reward = reward(p);
        if (reward.signum() <= 0) return null;
        BigDecimal gain = props.getStartFraction().multiply(reward, MC);
        BigDecimal risk = risk(p);
        if (props.getBreakevenRiskFraction().signum() > 0 && risk.signum() > 0) {
            gain = gain.min(props.getBreakevenRiskFraction().multiply(risk, MC));
        }
        return gain;
    }

    /** Risk in points: |fill − initial stop| when the stop lies on the loss side, else 0. */
    private static BigDecimal risk(Position p) {
        BigDecimal r = p.direction() == TradeDirection.LONG
                ? p.fill().subtract(p.initialStop()) : p.initialStop().subtract(p.fill());
        return r.max(BigDecimal.ZERO);
    }

    /** Expected profit in points: |target − fill| when the target lies on the profit side, else 0. */
    private static BigDecimal reward(Position p) {
        BigDecimal r = p.direction() == TradeDirection.LONG
                ? p.target().subtract(p.fill()) : p.fill().subtract(p.target());
        return r.max(BigDecimal.ZERO);
    }

    private static BigDecimal better(boolean longSide, BigDecimal best, BigDecimal close) {
        if (best == null) return close;
        return longSide ? best.max(close) : best.min(close);
    }

    private static String stopReason(TrailState s) {
        return switch (s.phase()) {
            case INITIAL -> "Stop hit";
            case BREAKEVEN -> "Breakeven stop";
            case TRAILING, LOCKED -> "Trailing stop (+" + s.lockedPoints().toPlainString() + " pts locked)";
        };
    }
}
