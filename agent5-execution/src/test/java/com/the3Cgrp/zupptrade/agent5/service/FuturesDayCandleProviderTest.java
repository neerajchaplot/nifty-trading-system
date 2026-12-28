package com.the3Cgrp.zupptrade.agent5.service;

import com.the3Cgrp.zupptrade.core.upstox.client.UpstoxIntradayCandleClient;
import com.the3Cgrp.zupptrade.core.upstox.client.UpstoxIntradayCandleClient.IntradayCandle;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/** Intraday calls must see fresh, completed candles; only the post-close full day is cached. */
class FuturesDayCandleProviderTest {

    private static final ZoneOffset IST = ZoneOffset.ofHoursMinutes(5, 30);

    private UpstoxIntradayCandleClient client;
    private FuturesDayCandleProvider provider;

    @BeforeEach
    void setUp() {
        client = mock(UpstoxIntradayCandleClient.class);
        provider = new FuturesDayCandleProvider(client);
        when(client.fetchNiftyIntradayCandles(5)).thenReturn(List.of(
                candle(10, 0), candle(10, 5), candle(10, 10)));    // 10:10 is in progress at 10:13
    }

    @Test
    void duringMarketHours_dropsTheInProgressCandle_andFetchesAfreshEachCall() {
        provider.setClock(clockAt(10, 13));

        List<IntradayCandle> first = provider.todayNifty5m();
        provider.todayNifty5m();

        assertThat(first).extracting(c -> c.time().getMinute()).containsExactly(0, 5);
        verify(client, times(2)).fetchNiftyIntradayCandles(5);
    }

    @Test
    void afterTheClose_fetchesTheDayOnce() {
        provider.setClock(clockAt(15, 45));

        provider.todayNifty5m();
        List<IntradayCandle> second = provider.todayNifty5m();

        assertThat(second).hasSize(3);
        verify(client, times(1)).fetchNiftyIntradayCandles(5);
    }

    private static Clock clockAt(int h, int m) {
        return Clock.fixed(OffsetDateTime.of(2026, 12, 28, h, m, 0, 0, IST).toInstant(), ZoneId.of("UTC"));
    }

    private static IntradayCandle candle(int h, int m) {
        BigDecimal p = new BigDecimal("25000");
        return new IntradayCandle(OffsetDateTime.of(2026, 12, 28, h, m, 0, 0, IST), p, p, p, p, 0L);
    }
}
