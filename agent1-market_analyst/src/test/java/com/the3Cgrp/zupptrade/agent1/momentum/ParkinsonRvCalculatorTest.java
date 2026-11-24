package com.the3Cgrp.zupptrade.agent1.momentum;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * Parkinson 5-day realized vol (SPEC_MOMENTUM_RVIV_REGIME_FEATURE §A2).
 *
 * Hand-computed fixture — 5 identical bars H=110, L=100:
 *   variance_t = (1/(4 ln2)) · ln(110/100)^2 = 0.360674 · 0.0953102^2 = 0.0032768
 *   RV = sqrt(0.0032768) · sqrt(252) = 0.057243 · 15.87451 ≈ 0.90879
 */
class ParkinsonRvCalculatorTest {

    private final ParkinsonRvCalculator calc = new ParkinsonRvCalculator();

    @Test
    void annualized_matchesHandComputedFixture() {
        double[] highs = {110, 110, 110, 110, 110};
        double[] lows  = {100, 100, 100, 100, 100};
        assertThat(calc.annualized(highs, lows).doubleValue()).isCloseTo(0.90879, within(0.0005));
    }

    @Test
    void flatBars_haveZeroRealizedVol() {
        double[] highs = {100, 100, 100, 100, 100};
        double[] lows  = {100, 100, 100, 100, 100};
        assertThat(calc.annualized(highs, lows)).isEqualByComparingTo("0.00000");
    }

    @Test
    void widerRange_givesHigherRv() {
        BigDecimal narrow = calc.annualized(new double[]{101, 101}, new double[]{100, 100});
        BigDecimal wide   = calc.annualized(new double[]{110, 110}, new double[]{100, 100});
        assertThat(wide).isGreaterThan(narrow);
    }

    @Test
    void malformedBarIsSkipped_notPoisoning() {
        // Second bar has high < low → skipped; result equals the single valid 110/100 bar.
        BigDecimal mixed = calc.annualized(new double[]{110, 90}, new double[]{100, 100});
        BigDecimal single = calc.annualized(new double[]{110}, new double[]{100});
        assertThat(mixed).isEqualByComparingTo(single);
    }

    @Test
    void emptyOrMismatched_returnsNull() {
        assertThat(calc.annualized(new double[]{}, new double[]{})).isNull();
        assertThat(calc.annualized(new double[]{110}, new double[]{100, 100})).isNull();
        assertThat(calc.annualized(null, null)).isNull();
    }
}
