package com.the3Cgrp.zupptrade.agent1.service;

import com.the3Cgrp.zupptrade.agent1.config.TradingProperties;
import com.the3Cgrp.zupptrade.agent1.domain.model.OhlcCandle;
import com.the3Cgrp.zupptrade.agent1.domain.model.PrecomputedIndicators;
import com.the3Cgrp.zupptrade.agent1.momentum.MomentumShiftDetector;
import com.the3Cgrp.zupptrade.agent1.momentum.ParkinsonRvCalculator;
import com.the3Cgrp.zupptrade.shared.enums.MomentumShift;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.ta4j.core.BarSeries;
import org.ta4j.core.BaseBarSeriesBuilder;
import org.ta4j.core.indicators.EMAIndicator;
import org.ta4j.core.indicators.MACDIndicator;
import org.ta4j.core.indicators.RSIIndicator;
import org.ta4j.core.indicators.adx.ADXIndicator;
import org.ta4j.core.indicators.adx.MinusDIIndicator;
import org.ta4j.core.indicators.adx.PlusDIIndicator;
import org.ta4j.core.indicators.candles.BullishEngulfingIndicator;
import org.ta4j.core.indicators.candles.BearishEngulfingIndicator;
import org.ta4j.core.indicators.helpers.ClosePriceIndicator;

import java.math.BigDecimal;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Comparator;
import java.util.List;

/**
 * Computes all TA4J indicators from raw OHLC candles.
 * Returns PrecomputedIndicators — nulls for any indicator needing more bars than available.
 * TA4J uses double internally; we bridge via doubleValue() then wrap in BigDecimal.
 *
 * Also emits the momentum-shift + Parkinson RV pair (SPEC_MOMENTUM_RVIV_REGIME_FEATURE §A1/§A2)
 * off the same BarSeries, delegating the decision logic to pure, unit-tested helpers.
 */
@Service
public class TechnicalIndicatorService {

    private static final Logger log = LoggerFactory.getLogger(TechnicalIndicatorService.class);
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final int ADX_PERIOD = 14;
    private static final int ADX_MIN_BARS = 28;   // existing: ADX needs ~2×period bars

    private final MomentumShiftDetector momentumShiftDetector;
    private final ParkinsonRvCalculator parkinsonRvCalculator;
    private final TradingProperties props;

    public TechnicalIndicatorService(MomentumShiftDetector momentumShiftDetector,
                                     ParkinsonRvCalculator parkinsonRvCalculator,
                                     TradingProperties props) {
        this.momentumShiftDetector = momentumShiftDetector;
        this.parkinsonRvCalculator = parkinsonRvCalculator;
        this.props = props;
    }

    public PrecomputedIndicators compute(List<OhlcCandle> candles) {
        if (candles == null || candles.isEmpty()) {
            return PrecomputedIndicators.empty();
        }

        BarSeries series = buildSeries(candles);
        int endIdx = series.getEndIndex();
        int barCount = series.getBarCount();

        ClosePriceIndicator close = new ClosePriceIndicator(series);

        BigDecimal ema20   = barCount >= 20  ? toBD(new EMAIndicator(close, 20).getValue(endIdx))  : null;
        BigDecimal ema50   = barCount >= 50  ? toBD(new EMAIndicator(close, 50).getValue(endIdx))  : null;
        BigDecimal ema200  = barCount >= 200 ? toBD(new EMAIndicator(close, 200).getValue(endIdx)) : null;
        BigDecimal rsi14   = barCount >= 14  ? toBD(new RSIIndicator(close, 14).getValue(endIdx))  : null;

        BigDecimal macdLine = null, macdSignal = null;
        if (barCount >= 35) {
            MACDIndicator macd = new MACDIndicator(close, 12, 26);
            EMAIndicator signal = new EMAIndicator(macd, 9);
            macdLine   = toBD(macd.getValue(endIdx));
            macdSignal = toBD(signal.getValue(endIdx));
        }

        BigDecimal adx = barCount >= ADX_MIN_BARS ? toBD(new ADXIndicator(series, ADX_PERIOD).getValue(endIdx)) : null;

        boolean bullish = false, bearish = false;
        if (barCount >= 2) {
            bullish = new BullishEngulfingIndicator(series).getValue(endIdx);
            bearish = new BearishEngulfingIndicator(series).getValue(endIdx);
        }

        Boolean higherHighs = null, higherLows = null;
        if (barCount >= 3) {
            higherHighs = isHigherHighs(series, endIdx);
            higherLows  = isHigherLows(series, endIdx);
        }

        // --- Momentum-shift + Parkinson RV (new) ---------------------------------------------
        MomentumShift momentumShift = computeMomentumShift(series, endIdx, barCount, adx, higherHighs, higherLows);
        BigDecimal realizedVol = computeParkinsonRv(series, endIdx, barCount);

        log.debug("indicators.computed barCount={} ema20={} ema50={} rsi14={} adx={} momentum={} rv5d={}",
                barCount, ema20, ema50, rsi14, adx, momentumShift, realizedVol);

        return new PrecomputedIndicators(ema20, ema50, ema200, rsi14, macdLine, macdSignal,
                adx, bullish, bearish, higherHighs, higherLows, momentumShift, realizedVol);
    }

    // -------------------------------------------------------------------------------------------
    // Momentum shift
    // -------------------------------------------------------------------------------------------

    private MomentumShift computeMomentumShift(BarSeries series, int endIdx, int barCount,
                                               BigDecimal adx, Boolean higherHighs, Boolean higherLows) {
        if (barCount < ADX_MIN_BARS + 1) {
            // Need the prior-bar ADX to judge "rising" — not enough history yet.
            return MomentumShift.NONE;
        }
        ADXIndicator adxInd = new ADXIndicator(series, ADX_PERIOD);
        PlusDIIndicator plusDiInd = new PlusDIIndicator(series, ADX_PERIOD);
        MinusDIIndicator minusDiInd = new MinusDIIndicator(series, ADX_PERIOD);

        BigDecimal adxPrev = toBD(adxInd.getValue(endIdx - 1));
        BigDecimal plusDi  = toBD(plusDiInd.getValue(endIdx));
        BigDecimal minusDi = toBD(minusDiInd.getValue(endIdx));

        double topFraction = props.getMomentum().getStrongCloseTopFraction().doubleValue();
        int strongUp   = consecutiveStrongCloses(series, endIdx, topFraction, true);
        int strongDown = consecutiveStrongCloses(series, endIdx, topFraction, false);

        Boolean lowerHighs = barCount >= 3 ? isLowerHighs(series, endIdx) : null;
        Boolean lowerLows  = barCount >= 3 ? isLowerLows(series, endIdx) : null;

        return momentumShiftDetector.detect(new MomentumShiftDetector.Inputs(
                higherHighs, higherLows, lowerHighs, lowerLows,
                strongUp, strongDown, adx, adxPrev, plusDi, minusDi));
    }

    /**
     * Counts consecutive sessions (most recent first) whose close sits in the top (up) / bottom
     * (down) {@code topFraction} of that day's range. Stops at the first session that fails.
     */
    private int consecutiveStrongCloses(BarSeries series, int endIdx, double topFraction, boolean up) {
        int count = 0;
        for (int i = endIdx; i >= 0; i--) {
            double high = series.getBar(i).getHighPrice().doubleValue();
            double low = series.getBar(i).getLowPrice().doubleValue();
            double closeP = series.getBar(i).getClosePrice().doubleValue();
            double range = high - low;
            if (range <= 0) break; // doji / flat bar is not a "strong" directional close
            boolean strong = up
                    ? closeP >= low + topFraction * range
                    : closeP <= low + (1.0 - topFraction) * range;
            if (!strong) break;
            count++;
        }
        return count;
    }

    // -------------------------------------------------------------------------------------------
    // Parkinson realized vol
    // -------------------------------------------------------------------------------------------

    private BigDecimal computeParkinsonRv(BarSeries series, int endIdx, int barCount) {
        int lookback = props.getMomentum().getRvLookbackDays();
        if (barCount < lookback) {
            return null;
        }
        double[] highs = new double[lookback];
        double[] lows = new double[lookback];
        for (int k = 0; k < lookback; k++) {
            int idx = endIdx - (lookback - 1) + k;
            highs[k] = series.getBar(idx).getHighPrice().doubleValue();
            lows[k] = series.getBar(idx).getLowPrice().doubleValue();
        }
        return parkinsonRvCalculator.annualized(highs, lows);
    }

    // -------------------------------------------------------------------------------------------

    private BarSeries buildSeries(List<OhlcCandle> candles) {
        // TA4J requires bars in strict ascending chronological order.
        // Upstox returns candles newest-first — sort a local copy (do NOT mutate the caller's list;
        // ScoringPipeline.candles.get(0) intentionally accesses the most-recent candle).
        List<OhlcCandle> ascending = candles.stream()
                .sorted(Comparator.comparing(OhlcCandle::date))
                .toList();

        BarSeries series = new BaseBarSeriesBuilder().withName("NIFTY_DAILY").build();
        for (OhlcCandle c : ascending) {
            ZonedDateTime endTime = c.date().atTime(15, 30).atZone(IST);
            series.addBar(endTime,
                    c.open().doubleValue(),
                    c.high().doubleValue(),
                    c.low().doubleValue(),
                    c.close().doubleValue(),
                    (double) c.volume());
        }
        return series;
    }

    private boolean isHigherHighs(BarSeries series, int endIdx) {
        return series.getBar(endIdx).getHighPrice().isGreaterThan(series.getBar(endIdx - 1).getHighPrice())
                && series.getBar(endIdx - 1).getHighPrice().isGreaterThan(series.getBar(endIdx - 2).getHighPrice());
    }

    private boolean isHigherLows(BarSeries series, int endIdx) {
        return series.getBar(endIdx).getLowPrice().isGreaterThan(series.getBar(endIdx - 1).getLowPrice())
                && series.getBar(endIdx - 1).getLowPrice().isGreaterThan(series.getBar(endIdx - 2).getLowPrice());
    }

    private boolean isLowerHighs(BarSeries series, int endIdx) {
        return series.getBar(endIdx).getHighPrice().isLessThan(series.getBar(endIdx - 1).getHighPrice())
                && series.getBar(endIdx - 1).getHighPrice().isLessThan(series.getBar(endIdx - 2).getHighPrice());
    }

    private boolean isLowerLows(BarSeries series, int endIdx) {
        return series.getBar(endIdx).getLowPrice().isLessThan(series.getBar(endIdx - 1).getLowPrice())
                && series.getBar(endIdx - 1).getLowPrice().isLessThan(series.getBar(endIdx - 2).getLowPrice());
    }

    private BigDecimal toBD(org.ta4j.core.num.Num num) {
        if (num == null || num.isNaN()) return null;
        return BigDecimal.valueOf(num.doubleValue());
    }
}
