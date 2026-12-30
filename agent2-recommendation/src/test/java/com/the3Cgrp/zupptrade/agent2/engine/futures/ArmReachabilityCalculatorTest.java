package com.the3Cgrp.zupptrade.agent2.engine.futures;

import com.the3Cgrp.zupptrade.shared.enums.ArmReachability;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Reachability (30-Dec-2026): MISSED only once the live level is past the arm's TARGET; everything
 * else — inside the band, before the entry, beyond the stop — is still REACHABLE. Null when unknown.
 */
class ArmReachabilityCalculatorTest {

    private final ArmReachabilityCalculator calc = new ArmReachabilityCalculator();

    // Long-rotation shape: stop below, target above.
    private static final BigDecimal STOP = new BigDecimal("24237.64");
    private static final BigDecimal TARGET = new BigDecimal("24356.92");

    @Test
    void insideBand_isReachable() {
        assertThat(calc.evaluate(new BigDecimal("24300"), STOP, TARGET)).isEqualTo(ArmReachability.REACHABLE);
    }

    @Test
    void aboveTarget_isMissed() {
        assertThat(calc.evaluate(new BigDecimal("24400"), STOP, TARGET)).isEqualTo(ArmReachability.MISSED);
    }

    /** Beyond the stop is no longer "missed": a rotation plan keeps waiting for a fresh touch. */
    @Test
    void belowStop_isStillReachable() {
        assertThat(calc.evaluate(new BigDecimal("24200"), STOP, TARGET)).isEqualTo(ArmReachability.REACHABLE);
    }

    /** The range-day bug: breakout long (stop H3, target H5) with Nifty still below H3 is waiting, not missed. */
    @Test
    void breakoutLong_priceStillBelowH3_isReachable() {
        BigDecimal h3 = new BigDecimal("25353.82");
        BigDecimal h5 = new BigDecimal("25600.00");
        assertThat(calc.evaluate(new BigDecimal("25250"), h3, h5)).isEqualTo(ArmReachability.REACHABLE);
        assertThat(calc.evaluate(new BigDecimal("25650"), h3, h5)).isEqualTo(ArmReachability.MISSED);
    }

    /** Breakdown short (stop L3 above, target L5 below) with Nifty still above L3: reachable. */
    @Test
    void breakdownShort_priceStillAboveL3_isReachable() {
        BigDecimal l3 = new BigDecimal("25150.00");
        BigDecimal l5 = new BigDecimal("24900.00");
        assertThat(calc.evaluate(new BigDecimal("25250"), l3, l5)).isEqualTo(ArmReachability.REACHABLE);
        assertThat(calc.evaluate(new BigDecimal("24880"), l3, l5)).isEqualTo(ArmReachability.MISSED);
    }

    @Test
    void bandEdges_areInclusive_soReachable() {
        assertThat(calc.evaluate(STOP, STOP, TARGET)).isEqualTo(ArmReachability.REACHABLE);
        assertThat(calc.evaluate(TARGET, STOP, TARGET)).isEqualTo(ArmReachability.REACHABLE);
    }

    @Test
    void shortArm_stopAboveTarget_missedOnlyBelowTheTarget() {
        // Short-rotation shape: stop above (24396.68), target below (24277.40).
        BigDecimal shortStop = new BigDecimal("24396.68");
        BigDecimal shortTarget = new BigDecimal("24277.40");
        assertThat(calc.evaluate(new BigDecimal("24300"), shortStop, shortTarget))
                .isEqualTo(ArmReachability.REACHABLE);
        assertThat(calc.evaluate(new BigDecimal("24450"), shortStop, shortTarget))
                .isEqualTo(ArmReachability.REACHABLE);                      // above the stop: still waiting
        assertThat(calc.evaluate(new BigDecimal("24250"), shortStop, shortTarget))
                .isEqualTo(ArmReachability.MISSED);                         // past the target
    }

    @Test
    void nullLevel_isUndetermined() {
        assertThat(calc.evaluate(null, STOP, TARGET)).isNull();
    }
}
