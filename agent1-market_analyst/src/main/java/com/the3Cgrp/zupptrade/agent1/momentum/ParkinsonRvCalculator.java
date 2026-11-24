package com.the3Cgrp.zupptrade.agent1.momentum;

import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 5-day Parkinson realized volatility (SPEC_MOMENTUM_RVIV_REGIME_FEATURE §A2).
 *
 * <pre>
 * variance_t = (1 / (4 ln2)) * ln(High_t / Low_t)^2
 * RV (annualized) = sqrt( mean(variance over last N days) ) * sqrt(252)
 * </pre>
 *
 * Range-based (daily high-low), NOT close-to-close: a smooth up-trend has low close-to-close stdev
 * even while price travels far, which is exactly the regime this must catch. Returned as an
 * annualized DECIMAL (e.g. 0.09500 = 9.5%) — the same scale as Agent 2's ATM IV, so {@code iv/rv}
 * is meaningful. TA math is inherently double; we bridge to BigDecimal at the boundary, matching
 * {@code TechnicalIndicatorService} / {@code VolatilityService}.
 */
@Component
public class ParkinsonRvCalculator {

    private static final double INV_4_LN2 = 1.0 / (4.0 * Math.log(2.0));
    private static final double SQRT_252 = Math.sqrt(252.0);
    private static final int SCALE = 5;

    /**
     * @param highs the daily highs for the lookback window (most recent N, order irrelevant)
     * @param lows  the matching daily lows
     * @return annualized Parkinson RV, or null if there is no usable bar
     */
    public BigDecimal annualized(double[] highs, double[] lows) {
        if (highs == null || lows == null || highs.length == 0 || highs.length != lows.length) {
            return null;
        }
        double sumVar = 0.0;
        int n = 0;
        for (int i = 0; i < highs.length; i++) {
            double h = highs[i];
            double l = lows[i];
            if (h <= 0 || l <= 0 || h < l) {
                continue; // skip a malformed bar rather than poison the whole estimate
            }
            double lnHl = Math.log(h / l);
            sumVar += INV_4_LN2 * lnHl * lnHl;
            n++;
        }
        if (n == 0) {
            return null;
        }
        double rv = Math.sqrt(sumVar / n) * SQRT_252;
        return BigDecimal.valueOf(rv).setScale(SCALE, RoundingMode.HALF_UP);
    }
}
