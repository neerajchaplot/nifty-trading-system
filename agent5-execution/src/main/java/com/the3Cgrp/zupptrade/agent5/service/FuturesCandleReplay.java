package com.the3Cgrp.zupptrade.agent5.service;

import com.the3Cgrp.zupptrade.core.futures.FuturesExitEngine;
import com.the3Cgrp.zupptrade.core.futures.FuturesExitEngine.Position;
import com.the3Cgrp.zupptrade.core.futures.FuturesExitEngine.TrailState;
import com.the3Cgrp.zupptrade.core.futures.FuturesExitEngine.Walk;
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
 * after the fill with the shared {@link FuturesExitEngine} — target, stop, and the trailing stop that
 * moves on the closes (the same rule Agent 3 applies intraday):
 *   - target hit        (LONG: high ≥ target ; SHORT: low ≤ target)
 *   - stop hit          (LONG: low ≤ stop    ; SHORT: high ≥ stop) — "Stop hit" / "Breakeven stop" /
 *                        "Trailing stop (+X pts locked)" depending on where the stop had moved to
 *   - square-off        (neither touched → exit at the last bar's close, intraday auto-square);
 *                        only when asked to square off — an intraday check leaves the position open.
 *
 * Stop takes priority when a single 5-min bar's range spans BOTH levels (conservative).
 */
@Component
public class FuturesCandleReplay {

    /** Close reason when the recorded fill price never traded around the fill time (phantom fill). */
    public static final String NOT_FILLED = "Not filled";

    /** The day series is 5-minute candles (FuturesDayCandleProvider.todayNifty5m). */
    private static final int CANDLE_MINUTES = 5;

    /**
     * {@code exitPrice}/{@code closeReason}/{@code realizedPnl} are null when the position is still
     * open (intraday check, no exit yet). {@code trail} is the stop state as of the last walked
     * candle (null for NOT_FILLED); {@code exitCandleStart} is null unless a level was hit.
     */
    public record ReplayResult(BigDecimal exitPrice, String closeReason, BigDecimal realizedPnl,
                               TrailState trail, OffsetDateTime exitCandleStart) {
        public boolean exited() {
            return closeReason != null;
        }
    }

    private final FuturesExitEngine exitEngine;

    public FuturesCandleReplay(FuturesExitEngine exitEngine) {
        this.exitEngine = exitEngine;
    }

    /** End-of-day replay: squares off at the last close when no level was hit. */
    public ReplayResult replay(List<IntradayCandle> dayCandles, BigDecimal entry, BigDecimal target,
                               BigDecimal stop, TradeDirection direction, OffsetDateTime fillTime, long quantity) {
        return replay(dayCandles, entry, target, stop, direction, fillTime, quantity, true);
    }

    public ReplayResult replay(List<IntradayCandle> dayCandles, BigDecimal entry, BigDecimal target,
                               BigDecimal stop, TradeDirection direction, OffsetDateTime fillTime,
                               long quantity, boolean squareOffIfOpen) {
        // Safety net: the position can only exist if the fill price actually traded around the fill
        // time. If candles exist for that window and none of them spans the fill price, the fill was
        // phantom — book nothing rather than replay a trade that could not have happened.
        if (!fillPriceTraded(dayCandles, entry, fillTime)) {
            return new ReplayResult(entry, NOT_FILLED, BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP), null, null);
        }

        Walk walk = exitEngine.walk(dayCandles,
                new Position(direction, entry, fillTime, target, stop), CANDLE_MINUTES);

        BigDecimal exit;
        String reason;
        OffsetDateTime exitAt = null;
        if (walk.exit() != null) {
            exit = walk.exit().price();
            reason = walk.exit().reason();
            exitAt = walk.exit().candleStart();
        } else if (!squareOffIfOpen) {
            return new ReplayResult(null, null, null, walk.trail(), null);
        } else {
            // No level touched all day → square off at the last available close.
            List<IntradayCandle> after = dayCandles.stream()
                    .filter(c -> !c.time().isBefore(fillTime))
                    .toList();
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

        return new ReplayResult(exit, reason, pnl, walk.trail(), exitAt);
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
