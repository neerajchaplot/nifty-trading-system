package com.the3Cgrp.zupptrade.agent3.config;

import org.junit.jupiter.api.Test;

import java.time.LocalTime;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Locks the futures entry defaults (Dec-2026 phantom-fill fix): last entry check 14:45 IST,
 * rotation confirms on 2 closes back inside after the touch, breakout on 1 close past the trigger,
 * entry zone = half the band gap.
 */
class FuturesEntryPropertiesTest {

    @Test
    void defaults_lastEntryCheck1445_rotation2_breakout1_halfGapZone() {
        FuturesEntryProperties p = new FuturesEntryProperties();

        assertThat(p.isEnabled()).isTrue();
        assertThat(p.getCutoffTime()).isEqualTo(LocalTime.of(14, 45));
        assertThat(p.getZone()).isEqualTo("Asia/Kolkata");
        assertThat(p.getRotationRequiredCloses()).isEqualTo(2);
        assertThat(p.getBreakoutRequiredCloses()).isEqualTo(1);
        assertThat(p.getEntryZoneGapFraction()).isEqualByComparingTo("0.5");
        assertThat(p.getCandleIntervalMinutes()).isEqualTo(5);
    }
}
