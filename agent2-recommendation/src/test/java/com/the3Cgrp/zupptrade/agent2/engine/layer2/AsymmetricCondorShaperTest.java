package com.the3Cgrp.zupptrade.agent2.engine.layer2;

import com.the3Cgrp.zupptrade.agent2.config.TradingConfig;
import com.the3Cgrp.zupptrade.agent2.engine.RecommendationContext;
import com.the3Cgrp.zupptrade.shared.enums.MomentumShift;
import com.the3Cgrp.zupptrade.shared.enums.Strategy;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Asymmetric condor geometry (SPEC_MOMENTUM_RVIV_REGIME_FEATURE §B3/§B4, rules E3/E4).
 *
 * The shaper pushes only the THREATENED wing's boundary out by RangeShift = clamp(baseShift × RV/IV,
 * minShift, maxShift), where RV/IV = 1/ivrv. Defaults: baseShift 150, clamp [100, 300].
 */
class AsymmetricCondorShaperTest {

    private final AsymmetricCondorShaper shaper = new AsymmetricCondorShaper(new TradingConfig());

    private static final BigDecimal BASE = new BigDecimal("300.00");

    /** §E illustration: SHIFT_UP, ivrv 1.15 → RangeShift ≈ 130; call wing out, put wing unchanged. */
    @Test
    void shiftUp_pushesCallWing_leavesPutWing() {
        RecommendationContext ctx = condor(MomentumShift.SHIFT_UP, new BigDecimal("1.15"));
        shaper.execute(ctx);

        assertThat(ctx.getRangeShift()).isBetween(new BigDecimal("100"), new BigDecimal("300"));
        assertThat(ctx.getCallBoundary()).isEqualByComparingTo(BASE.add(ctx.getRangeShift()));
        assertThat(ctx.getPutBoundary()).isEqualByComparingTo(BASE);
    }

    @Test
    void shiftDown_pushesPutWing_leavesCallWing() {
        RecommendationContext ctx = condor(MomentumShift.SHIFT_DOWN, new BigDecimal("1.15"));
        shaper.execute(ctx);

        assertThat(ctx.getPutBoundary()).isEqualByComparingTo(BASE.add(ctx.getRangeShift()));
        assertThat(ctx.getCallBoundary()).isEqualByComparingTo(BASE);
    }

    @Test
    void none_leavesSymmetric() {
        RecommendationContext ctx = condor(MomentumShift.NONE, new BigDecimal("1.15"));
        shaper.execute(ctx);

        assertThat(ctx.getCallBoundary()).isEqualByComparingTo(BASE);
        assertThat(ctx.getPutBoundary()).isEqualByComparingTo(BASE);
        assertThat(ctx.getRangeShift()).isNull();
    }

    @Test
    void nonCondorStrategy_noop() {
        RecommendationContext ctx = condor(MomentumShift.SHIFT_UP, new BigDecimal("1.15"));
        ctx.setStrategy(Strategy.BULL_PUT_SPREAD);
        shaper.execute(ctx);

        assertThat(ctx.getCallBoundary()).isEqualByComparingTo(BASE);
        assertThat(ctx.getPutBoundary()).isEqualByComparingTo(BASE);
    }

    /** A refused trade keeps its symmetric base — the shaper never reshapes a blocked card. */
    @Test
    void skipDecision_noop() {
        RecommendationContext ctx = condor(MomentumShift.SHIFT_UP, new BigDecimal("1.15"));
        ctx.setSkipDecision(true);
        shaper.execute(ctx);

        assertThat(ctx.getCallBoundary()).isEqualByComparingTo(BASE);
        assertThat(ctx.getPutBoundary()).isEqualByComparingTo(BASE);
    }

    @Test
    void rvUnavailable_noop() {
        RecommendationContext ctx = condor(MomentumShift.SHIFT_UP, null); // ivrv null
        shaper.execute(ctx);

        assertThat(ctx.getCallBoundary()).isEqualByComparingTo(BASE);
        assertThat(ctx.getPutBoundary()).isEqualByComparingTo(BASE);
    }

    /** RV outruns IV hard (ivrv 0.3 → RV/IV 3.33 → raw 500) → clamped to the 300 ceiling. */
    @Test
    void clampsToCeiling() {
        RecommendationContext ctx = condor(MomentumShift.SHIFT_UP, new BigDecimal("0.30"));
        shaper.execute(ctx);
        assertThat(ctx.getRangeShift()).isEqualByComparingTo("300");
    }

    /** IV well above RV (ivrv 2.0 → RV/IV 0.5 → raw 75) → clamped up to the 100 floor. */
    @Test
    void clampsToFloor() {
        RecommendationContext ctx = condor(MomentumShift.SHIFT_DOWN, new BigDecimal("2.0"));
        shaper.execute(ctx);
        assertThat(ctx.getRangeShift()).isEqualByComparingTo("100");
    }

    @Test
    void disabledConfig_noop() {
        TradingConfig cfg = new TradingConfig();
        cfg.getMomentum().setEntryShapingEnabled(false);
        AsymmetricCondorShaper disabled = new AsymmetricCondorShaper(cfg);

        RecommendationContext ctx = condor(MomentumShift.SHIFT_UP, new BigDecimal("1.15"));
        disabled.execute(ctx);

        assertThat(ctx.getCallBoundary()).isEqualByComparingTo(BASE);
        assertThat(ctx.getPutBoundary()).isEqualByComparingTo(BASE);
    }

    /** Builds a post-ExpectedMoveCalculator context: condor strategy, symmetric base already seeded. */
    private RecommendationContext condor(MomentumShift shift, BigDecimal ivrv) {
        RecommendationContext ctx = new RecommendationContext();
        ctx.setStrategy(Strategy.IRON_CONDOR);
        ctx.setOneFourSdBoundary(BASE);
        ctx.setCallBoundary(BASE);
        ctx.setPutBoundary(BASE);
        ctx.setMomentumShift(shift);
        ctx.setIvrv(ivrv);
        return ctx;
    }
}
