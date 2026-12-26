package com.the3Cgrp.zupptrade.agent5.service;

import com.the3Cgrp.zupptrade.core.upstox.client.UpstoxIntradayCandleClient.IntradayCandle;
import com.the3Cgrp.zupptrade.shared.enums.TradeDirection;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * Simulated exit resolution for a futures position (paper trade). First checks the fill price
 * actually traded around the fill time (else "Not filled", ₹0). Then walks the day's 5-min candles
 * from the fill time and determines where the broker's GTT OCO would have exited:
 *   - target hit  (LONG: high ≥ target ; SHORT: low ≤ target)
 *   - stop hit    (LONG: low ≤ stop    ; SHORT: high ≥ stop)
 *   - square-off  (neither touched by close → exit at the last bar's close, intraday auto-square)
 *
 * Stop takes priority when a single 5-min bar's range spans BOTH levels (conservative — we can't
 * know which was hit first within the bar). The first bar (chronologically) that touches a level wins.
 */
@Component
public class FuturesCandleReplay {

    /** Close reason when the recorded fill price never traded around the fill time (phantom fill). */
    public static final String NOT_FILLED = "Not filled";

    /** The day series is 5-minute candles (FuturesDayCandleProvider.todayNifty5m). */
    private static final int CANDLE_MINUTES = 5;

    public record ReplayResult(BigDecimal exitPrice, String closeReason, BigDecimal realizedPnl) {}

    public ReplayResult replay(List<IntradayCandle> dayCandles, BigDecimal entry, BigDecimal target,
                               BigDecimal stop, TradeDirection direction, OffsetDateTime fillTime, long quantity) {
        // Safety net: the position can only exist if the fill price actually traded around the fill
        // time. If candles exist for that window and none of them spans the fill price, the fill was
        // phantom — book nothing rather than replay a trade that could not have happened.
        if (!fillPriceTraded(dayCandles, entry, fillTime)) {
            return new ReplayResult(entry, NOT_FILLED, BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP));
        }

        List<IntradayCandle> after = dayCandles.stream()
                .filter(c -> !c.time().isBefore(fillTime))   // from the fill candle onward
                .toList();

        BigDecimal exit = null;
        String reason = null;
        for (IntradayCandle c : after) {
            boolean stopHit = direction == TradeDirection.LONG
                    ? c.low().compareTo(stop) <= 0
                    : c.high().compareTo(stop) >= 0;
            boolean targetHit = direction == TradeDirection.LONG
                    ? c.high().compareTo(target) >= 0
                    : c.low().compareTo(target) <= 0;
            if (stopHit) { exit = stop; reason = "Stop hit"; break; }       // stop priority within a bar
            if (targetHit) { exit = target; reason = "Target hit"; break; }
        }

        if (exit == null) {
            // No level touched all day → square off at the last available close.
            exit = after.isEmpty()
                    ? (dayCandles.isEmpty() ? entry : dayCandles.get(dayCandles.size() - 1).close())
                    : after.get(after.size() - 1).close();
            reason = "Square-off";
        }

        BigDecimal pnl = (direction == TradeDirection.LONG
                ? exit.subtract(entry)
                : entry.subtract(exit))
                .multiply(BigDecimal.valueOf(quantity))
                .setScale(2, RoundingMode.HALF_UP);

        return new ReplayResult(exit, reason, pnl);
    }

    /**
     * True when some candle starting within one candle of the fill time spans the fill price — i.e.
     * the confirming candle that just closed, or the one in progress at the fill. When no candle
     * covers that window at all (data gap), the fill cannot be checked and is given the benefit of
     * the doubt: missing data must never void a real trade.
     */
    private boolean fillPriceTraded(List<IntradayCandle> dayCandles, BigDecimal fillPrice, OffsetDateTime fillTime) {
        OffsetDateTime from = fillTime.minusMinutes(CANDLE_MINUTES);
        OffsetDateTime to = fillTime.plusMinutes(CANDLE_MINUTES);
        List<IntradayCandle> window = dayCandles.stream()
                .filter(c -> !c.time().isBefore(from) && !c.time().isAfter(to))
                .toList();
        if (window.isEmpty()) {
            return true;
        }
        return window.stream().anyMatch(c ->
                c.low().compareTo(fillPrice) <= 0 && c.high().compareTo(fillPrice) >= 0);
    }
}
