package com.the3Cgrp.zupptrade.agent1.momentum;

import com.the3Cgrp.zupptrade.agent1.config.TradingProperties;
import com.the3Cgrp.zupptrade.shared.enums.MomentumShift;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;

/**
 * Directional trend-CHANGE detector (SPEC_MOMENTUM_RVIV_REGIME_FEATURE §A1).
 *
 * <pre>
 * SHIFT_UP when ALL:
 *   higherHighs AND higherLows
 *   consecutiveStrongUpCloses   >= minConsecutiveStrongCloses   (close in top third, N sessions)
 *   ADX14 rising                 (adx > adxPrev)
 *   ADX14 >= adxFloor            (above the chop floor)
 *   +DI > -DI                    (direction confirmed)
 * SHIFT_DOWN = mirror (lowerHighs AND lowerLows, strong DOWN closes, -DI > +DI).
 * NONE = neither.
 * </pre>
 *
 * Pure: all inputs are supplied by the caller (from the TA4J BarSeries), so the truth table is
 * unit-tested in isolation. A missing input (null ADX/±DI, or too few bars) yields NONE — a shift
 * is only ever asserted, never assumed.
 */
@Component
public class MomentumShiftDetector {

    private final TradingProperties props;

    public MomentumShiftDetector(TradingProperties props) {
        this.props = props;
    }

    /** Structural + trend inputs for one evaluation. Nulls mean "unavailable" → treated as not-met. */
    public record Inputs(
            Boolean higherHighs, Boolean higherLows,
            Boolean lowerHighs, Boolean lowerLows,
            int consecutiveStrongUpCloses, int consecutiveStrongDownCloses,
            BigDecimal adx, BigDecimal adxPrev,
            BigDecimal plusDi, BigDecimal minusDi
    ) {}

    public MomentumShift detect(Inputs in) {
        if (in == null) {
            return MomentumShift.NONE;
        }
        int minStrong = props.getMomentum().getMinConsecutiveStrongCloses();
        BigDecimal adxFloor = props.getMomentum().getAdxFloor();

        // ADX must be present AND rising AND above the chop floor — shared by both directions.
        boolean adxRisingAboveFloor =
                in.adx() != null && in.adxPrev() != null
                && in.adx().compareTo(in.adxPrev()) > 0
                && in.adx().compareTo(adxFloor) >= 0;
        if (!adxRisingAboveFloor) {
            return MomentumShift.NONE;
        }

        boolean diUp   = in.plusDi() != null && in.minusDi() != null && in.plusDi().compareTo(in.minusDi()) > 0;
        boolean diDown = in.plusDi() != null && in.minusDi() != null && in.minusDi().compareTo(in.plusDi()) > 0;

        boolean up = Boolean.TRUE.equals(in.higherHighs()) && Boolean.TRUE.equals(in.higherLows())
                && in.consecutiveStrongUpCloses() >= minStrong
                && diUp;
        if (up) {
            return MomentumShift.SHIFT_UP;
        }

        boolean down = Boolean.TRUE.equals(in.lowerHighs()) && Boolean.TRUE.equals(in.lowerLows())
                && in.consecutiveStrongDownCloses() >= minStrong
                && diDown;
        if (down) {
            return MomentumShift.SHIFT_DOWN;
        }

        return MomentumShift.NONE;
    }
}
