package com.the3Cgrp.zupptrade.agent2.engine.layer2;

import com.the3Cgrp.zupptrade.agent2.config.TradingConfig;
import com.the3Cgrp.zupptrade.agent2.engine.RecommendationContext;
import com.the3Cgrp.zupptrade.shared.enums.MomentumShift;
import com.the3Cgrp.zupptrade.shared.enums.Strategy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;

import static net.logstash.logback.argument.StructuredArguments.kv;

/**
 * Layer 2b — Asymmetric Condor Shaper (SPEC_MOMENTUM_RVIV_REGIME_FEATURE §B3/§B4, rules E3/E4).
 *
 * Runs AFTER {@link ExpectedMoveCalculator} (which seeds both wing boundaries from the symmetric base)
 * and BEFORE Layer 3 strike selection. When the final strategy is an iron condor and a momentum shift
 * is present, it pushes the THREATENED wing's boundary further from spot by RangeShift, leaving the
 * other wing at its normal distance — a condor that leans away from the nascent trend.
 *
 * <pre>
 *   RangeShift = clamp( baseShift × (RV / IV), minShift, maxShift )     // RV/IV = 1 / ivrv
 *   SHIFT_UP   → callBoundary += RangeShift   (put wing unchanged)
 *   SHIFT_DOWN → putBoundary  += RangeShift   (call wing unchanged)
 *   NONE / non-condor / shaping disabled / skip → no-op (symmetric, as today)
 * </pre>
 *
 * Design pattern: a focused pipeline step (same {@code execute(ctx)} contract as the other layers),
 * keeping the geometry edit out of both the expected-move maths and the strike picker.
 */
@Component
public class AsymmetricCondorShaper {

    private static final Logger log = LoggerFactory.getLogger(AsymmetricCondorShaper.class);

    private final TradingConfig config;

    public AsymmetricCondorShaper(TradingConfig config) {
        this.config = config;
    }

    public void execute(RecommendationContext ctx) {
        TradingConfig.Momentum cfg = config.getMomentum();
        if (!cfg.isEntryShapingEnabled()) return;

        // A refused trade (E1 block / VIX-extreme) keeps its symmetric base — no point shaping legs
        // the system is rejecting; the card shows the plain structure the user may override.
        if (ctx.isSkipDecision()) return;

        if (!isCondor(ctx.getStrategy())) return;

        MomentumShift shift = ctx.getMomentumShift();
        if (shift == null || shift == MomentumShift.NONE) return;

        BigDecimal ivrv = ctx.getIvrv();
        if (ivrv == null || ivrv.signum() <= 0) return;   // RV unavailable → symmetric (fail open)

        // E4 — magnitude. RV/IV = 1/ivrv. Past the E1 gate ivrv ≥ sellFloor ⇒ RV/IV ≤ 1 ⇒ the shift
        // sits in the lower band (~minShift..baseShift); the ceiling only bites if sellFloor < 1.0.
        BigDecimal rvOverIv = BigDecimal.ONE.divide(ivrv, 4, RoundingMode.HALF_UP);
        BigDecimal rawShift = cfg.getBaseShift().multiply(rvOverIv);
        BigDecimal rangeShift = clamp(rawShift, cfg.getMinShift(), cfg.getMaxShift())
                .setScale(2, RoundingMode.HALF_UP);
        ctx.setRangeShift(rangeShift);

        // E3 — direction. Push only the threatened wing out from the REAL-spot-measured base boundary.
        BigDecimal base = ctx.getOneFourSdBoundary();
        if (shift == MomentumShift.SHIFT_UP) {
            ctx.setCallBoundary(base.add(rangeShift));
            ctx.setPutBoundary(base);
        } else { // SHIFT_DOWN
            ctx.setPutBoundary(base.add(rangeShift));
            ctx.setCallBoundary(base);
        }

        log.info("layer2b.asymmetric.condor",
                kv("strategy", ctx.getStrategy()),
                kv("momentumShift", shift),
                kv("ivrv", ivrv),
                kv("rvOverIv", rvOverIv),
                kv("baseBoundary", base),
                kv("rangeShift", rangeShift),
                kv("callBoundary", ctx.getCallBoundary()),
                kv("putBoundary", ctx.getPutBoundary()));
    }

    private boolean isCondor(Strategy s) {
        return s == Strategy.IRON_CONDOR || s == Strategy.WIDE_IRON_CONDOR;
    }

    private BigDecimal clamp(BigDecimal value, BigDecimal min, BigDecimal max) {
        if (value.compareTo(min) < 0) return min;
        if (value.compareTo(max) > 0) return max;
        return value;
    }
}
