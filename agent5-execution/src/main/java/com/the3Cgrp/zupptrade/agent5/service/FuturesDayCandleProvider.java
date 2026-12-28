package com.the3Cgrp.zupptrade.agent5.service;

import com.the3Cgrp.zupptrade.core.upstox.client.UpstoxIntradayCandleClient;
import com.the3Cgrp.zupptrade.core.upstox.client.UpstoxIntradayCandleClient.IntradayCandle;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;

/**
 * Supplies today's COMPLETED Nifty 5-min candles for the futures close replay (the in-progress
 * candle is dropped). Nothing is persisted — the candles are transient inputs to the replay.
 *
 * During market hours (Agent 3's intraday exit checks) every call fetches afresh, since the series
 * is still growing. Once the market has closed the full day is fetched ONCE and reused across every
 * close in the EOD cycle. Caching an intraday snapshot would hand the EOD square-off a stale "last
 * close", so a pre-close fetch is never cached.
 */
@Component
public class FuturesDayCandleProvider {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final LocalTime MARKET_CLOSE = LocalTime.of(15, 30);
    private static final int INTERVAL_MINUTES = 5;

    private final UpstoxIntradayCandleClient intradayClient;
    private Clock clock = Clock.system(IST);

    private volatile LocalDate cachedFor;
    private volatile List<IntradayCandle> cached;

    public FuturesDayCandleProvider(UpstoxIntradayCandleClient intradayClient) {
        this.intradayClient = intradayClient;
    }

    /** Test hook. */
    void setClock(Clock clock) {
        this.clock = clock;
    }

    /** Today's completed Nifty 5-min candles (oldest-first). */
    public synchronized List<IntradayCandle> todayNifty5m() {
        ZonedDateTime now = ZonedDateTime.now(clock).withZoneSameInstant(IST);
        LocalDate today = now.toLocalDate();
        if (today.equals(cachedFor) && cached != null) {
            return cached;
        }
        OffsetDateTime nowTs = now.toOffsetDateTime();
        List<IntradayCandle> completed = intradayClient.fetchNiftyIntradayCandles(INTERVAL_MINUTES).stream()
                .filter(c -> !c.time().plusMinutes(INTERVAL_MINUTES).isAfter(nowTs))
                .toList();
        if (!now.toLocalTime().isBefore(MARKET_CLOSE) && !completed.isEmpty()) {
            cached = completed;
            cachedFor = today;
        }
        return completed;
    }
}
