package com.the3Cgrp.zupptrade.agent1.momentum;

import com.the3Cgrp.zupptrade.agent1.config.TradingProperties;
import com.the3Cgrp.zupptrade.agent1.momentum.MomentumShiftDetector.Inputs;
import com.the3Cgrp.zupptrade.shared.enums.MomentumShift;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * MomentumShift truth table (SPEC_MOMENTUM_RVIV_REGIME_FEATURE §A1).
 * Defaults: adxFloor 18, minConsecutiveStrongCloses 2.
 */
class MomentumShiftDetectorTest {

    private final MomentumShiftDetector detector = new MomentumShiftDetector(new TradingProperties());

    private static BigDecimal bd(String v) { return new BigDecimal(v); }

    /** A fully-qualifying SHIFT_UP: HH+HL, 2 strong up closes, ADX rising ≥18, +DI>−DI. */
    @Test
    void shiftUp_allConditionsMet() {
        Inputs in = new Inputs(true, true, false, false, 2, 0,
                bd("22"), bd("19"), bd("28"), bd("15"));
        assertThat(detector.detect(in)).isEqualTo(MomentumShift.SHIFT_UP);
    }

    /** Mirror: LH+LL, 2 strong down closes, ADX rising ≥18, −DI>+DI. */
    @Test
    void shiftDown_mirror() {
        Inputs in = new Inputs(false, false, true, true, 0, 2,
                bd("22"), bd("19"), bd("15"), bd("28"));
        assertThat(detector.detect(in)).isEqualTo(MomentumShift.SHIFT_DOWN);
    }

    /** 20-Nov discriminator: up move but only ONE strong close (choppy run-in) → NONE, not a panic. */
    @Test
    void discriminator_fewerThanTwoStrongCloses_none() {
        Inputs in = new Inputs(true, true, false, false, 1, 0,
                bd("22"), bd("19"), bd("28"), bd("15"));
        assertThat(detector.detect(in)).isEqualTo(MomentumShift.NONE);
    }

    @Test
    void adxNotRising_none() {
        Inputs in = new Inputs(true, true, false, false, 3, 0,
                bd("20"), bd("21"), bd("28"), bd("15")); // today < prev
        assertThat(detector.detect(in)).isEqualTo(MomentumShift.NONE);
    }

    @Test
    void adxBelowChopFloor_none() {
        Inputs in = new Inputs(true, true, false, false, 3, 0,
                bd("17"), bd("15"), bd("28"), bd("15")); // rising but < 18
        assertThat(detector.detect(in)).isEqualTo(MomentumShift.NONE);
    }

    @Test
    void directionNotConfirmedByDi_none() {
        // HH/HL + strong closes + ADX rising, but +DI <= −DI → direction not confirmed.
        Inputs in = new Inputs(true, true, false, false, 3, 0,
                bd("22"), bd("19"), bd("15"), bd("20"));
        assertThat(detector.detect(in)).isEqualTo(MomentumShift.NONE);
    }

    @Test
    void missingAdxOrDi_none() {
        assertThat(detector.detect(new Inputs(true, true, false, false, 3, 0,
                null, bd("19"), bd("28"), bd("15")))).isEqualTo(MomentumShift.NONE);
        assertThat(detector.detect(new Inputs(true, true, false, false, 3, 0,
                bd("22"), bd("19"), null, bd("15")))).isEqualTo(MomentumShift.NONE);
    }

    /** Structure says up but down-closes present → the up branch fails (HH/HL only drives up). */
    @Test
    void upStructureButNoStrongUpCloses_none() {
        Inputs in = new Inputs(true, true, false, false, 0, 2,
                bd("22"), bd("19"), bd("28"), bd("15"));
        assertThat(detector.detect(in)).isEqualTo(MomentumShift.NONE);
    }

    @Test
    void nullInputs_none() {
        assertThat(detector.detect(null)).isEqualTo(MomentumShift.NONE);
    }
}
