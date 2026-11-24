package com.the3Cgrp.zupptrade.agent1.composer;

import com.the3Cgrp.zupptrade.agent1.config.TradingProperties;
import com.the3Cgrp.zupptrade.agent1.domain.entity.Agent1SignalEntity;
import com.the3Cgrp.zupptrade.agent1.domain.model.MarketInputs;
import com.the3Cgrp.zupptrade.agent1.domain.model.PrecomputedIndicators;
import com.the3Cgrp.zupptrade.agent1.domain.model.TierScore;
import com.the3Cgrp.zupptrade.shared.enums.MomentumShift;
import com.the3Cgrp.zupptrade.shared.enums.VixRegime;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies SignalComposer carries the momentum pair from PrecomputedIndicators onto the persisted
 * entity (SPEC_MOMENTUM_RVIV_REGIME_FEATURE §A3), and defaults to NONE when absent.
 */
class SignalComposerMomentumTest {

    private final SignalComposer composer = new SignalComposer(new TradingProperties());

    private TierScore tier(String name, String weight, String avg) {
        return new TierScore(name, new BigDecimal(weight), Map.of(),
                new BigDecimal(avg), new BigDecimal(avg).multiply(new BigDecimal(weight)));
    }

    private List<TierScore> flatTiers() {
        return List.of(
                tier("TIER_1A_PRICE_STRUCTURE", "0.30", "0.00"),
                tier("TIER_1B_TECHNICAL", "0.20", "0.00"),
                tier("TIER_2_INSTITUTIONAL_FLOW", "0.30", "0.00"),
                tier("TIER_3_VOLATILITY_MACRO", "0.10", "0.00"),
                tier("TIER_4_COMMENTARY_SENTIMENT", "0.10", "0.00"));
    }

    @Test
    void momentumPairCarriedOntoEntity() {
        PrecomputedIndicators ind = new PrecomputedIndicators(
                null, null, null, null, null, null, null, false, false, null, null,
                MomentumShift.SHIFT_UP, new BigDecimal("0.14230"));
        MarketInputs inputs = MarketInputs.builder()
                .vixRegime(VixRegime.NORMAL).indicators(ind).build();

        Agent1SignalEntity e = composer.compose(flatTiers(), inputs, LocalDateTime.now());

        assertThat(e.getMomentumShift()).isEqualTo(MomentumShift.SHIFT_UP);
        assertThat(e.getRealizedVol5dParkinson()).isEqualByComparingTo("0.14230");
    }

    @Test
    void defaultsToNoneWhenIndicatorsEmpty() {
        MarketInputs inputs = MarketInputs.builder()
                .vixRegime(VixRegime.NORMAL).indicators(PrecomputedIndicators.empty()).build();

        Agent1SignalEntity e = composer.compose(flatTiers(), inputs, LocalDateTime.now());

        assertThat(e.getMomentumShift()).isEqualTo(MomentumShift.NONE);
        assertThat(e.getRealizedVol5dParkinson()).isNull();
    }
}
