package com.the3Cgrp.zupptrade.agent1.service;

import com.the3Cgrp.zupptrade.agent1.config.TradingProperties;
import com.the3Cgrp.zupptrade.agent1.domain.model.OhlcCandle;
import com.the3Cgrp.zupptrade.agent1.domain.model.PrecomputedIndicators;
import com.the3Cgrp.zupptrade.agent1.momentum.MomentumShiftDetector;
import com.the3Cgrp.zupptrade.agent1.momentum.ParkinsonRvCalculator;
import com.the3Cgrp.zupptrade.shared.enums.MomentumShift;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Integration of the Agent 1 emit path (SPEC_MOMENTUM_RVIV_REGIME_FEATURE §A1/§A2): real
 * TA4J BarSeries → ±DI / prior-ADX / strong-close counter → MomentumShiftDetector, and the
 * Parkinson RV calculator — all wired exactly as production does, no DB.
 */
class TechnicalIndicatorServiceMomentumTest {

    private final TechnicalIndicatorService service = new TechnicalIndicatorService(
            new MomentumShiftDetector(new TradingProperties()),
            new ParkinsonRvCalculator(),
            new TradingProperties());

    private static OhlcCandle candle(LocalDate d, double o, double h, double l, double c) {
        return new OhlcCandle(d, BigDecimal.valueOf(o), BigDecimal.valueOf(h),
                BigDecimal.valueOf(l), BigDecimal.valueOf(c), 1000L);
    }

    /** Clean, strengthening up-trend with top-third closes → SHIFT_UP, RV computed. */
    @Test
    void strengtheningUptrend_emitsShiftUp_withRealizedVol() {
        List<OhlcCandle> candles = new ArrayList<>();
        LocalDate start = LocalDate.of(2026, 9, 1);
        for (int i = 0; i < 35; i++) {
            double base = 23000 + (double) i * i;   // accelerating → ADX keeps rising
            candles.add(candle(start.plusDays(i), base + 10, base + 120, base, base + 110)); // close top ~8%
        }
        PrecomputedIndicators ind = service.compute(candles);

        assertThat(ind.momentumShift()).isEqualTo(MomentumShift.SHIFT_UP);
        assertThat(ind.realizedVol5dParkinson()).isNotNull();
        assertThat(ind.realizedVol5dParkinson()).isGreaterThan(BigDecimal.ZERO);
    }

    /** Choppy run-in (alternating strong/weak closes) → NONE: the feature does NOT over-react. */
    @Test
    void choppySeries_emitsNone_discriminator() {
        List<OhlcCandle> candles = new ArrayList<>();
        LocalDate start = LocalDate.of(2026, 9, 1);
        for (int i = 0; i < 35; i++) {
            double base = 23000 + (i % 2 == 0 ? 60 : 0);
            double close = (i % 2 == 0) ? base + 95 : base + 5; // alternate top / bottom third
            candles.add(candle(start.plusDays(i), base + 50, base + 100, base, close));
        }
        PrecomputedIndicators ind = service.compute(candles);
        assertThat(ind.momentumShift()).isEqualTo(MomentumShift.NONE);
    }

    /** Flat series: no higher highs/lows → NONE; RV still computed (small, non-null). */
    @Test
    void flatSeries_emitsNone_withSmallRv() {
        List<OhlcCandle> candles = new ArrayList<>();
        LocalDate start = LocalDate.of(2026, 9, 1);
        for (int i = 0; i < 35; i++) {
            candles.add(candle(start.plusDays(i), 23005, 23010, 23000, 23005)); // identical bars
        }
        PrecomputedIndicators ind = service.compute(candles);
        assertThat(ind.momentumShift()).isEqualTo(MomentumShift.NONE);
        assertThat(ind.realizedVol5dParkinson()).isNotNull();
    }

    /** Fewer bars than the RV lookback / ADX window → NONE and null RV, never a false signal. */
    @Test
    void insufficientHistory_emitsNone_nullRv() {
        List<OhlcCandle> candles = List.of(
                candle(LocalDate.of(2026, 9, 1), 23000, 23100, 22950, 23050),
                candle(LocalDate.of(2026, 9, 2), 23050, 23150, 23000, 23100),
                candle(LocalDate.of(2026, 9, 3), 23100, 23200, 23050, 23150));
        PrecomputedIndicators ind = service.compute(candles);
        assertThat(ind.momentumShift()).isEqualTo(MomentumShift.NONE);
        assertThat(ind.realizedVol5dParkinson()).isNull();
    }
}
