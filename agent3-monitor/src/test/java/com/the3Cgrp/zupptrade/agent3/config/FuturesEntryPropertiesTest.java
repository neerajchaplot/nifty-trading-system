package com.the3Cgrp.zupptrade.agent3.config;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Close tolerance defaults to 0.10 of the band gap and must stay inside [0, 0.5). */
class FuturesEntryPropertiesTest {

    @Test
    void closeTolerance_defaultsToATenth() {
        assertThat(new FuturesEntryProperties().getCloseToleranceGapFraction()).isEqualByComparingTo("0.10");
    }

    @Test
    void closeTolerance_zeroAllowed_negativeOrHalfRejected() {
        FuturesEntryProperties p = new FuturesEntryProperties();
        p.setCloseToleranceGapFraction(BigDecimal.ZERO);
        assertThat(p.getCloseToleranceGapFraction()).isZero();

        assertThatThrownBy(() -> p.setCloseToleranceGapFraction(new BigDecimal("-0.01")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> p.setCloseToleranceGapFraction(new BigDecimal("0.5")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> p.setCloseToleranceGapFraction(null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
