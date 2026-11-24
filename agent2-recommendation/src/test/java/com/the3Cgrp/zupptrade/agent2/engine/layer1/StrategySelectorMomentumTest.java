package com.the3Cgrp.zupptrade.agent2.engine.layer1;

import com.the3Cgrp.zupptrade.agent2.client.model.OptionChainData;
import com.the3Cgrp.zupptrade.agent2.client.model.StrikeData;
import com.the3Cgrp.zupptrade.agent2.config.TradingConfig;
import com.the3Cgrp.zupptrade.agent2.domain.entity.Agent1SignalEntity;
import com.the3Cgrp.zupptrade.agent2.engine.RecommendationContext;
import com.the3Cgrp.zupptrade.shared.enums.*;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Momentum entry shaping at Layer 1 (SPEC_MOMENTUM_RVIV_REGIME_FEATURE §B1/§B2, rules E1 + E2).
 *
 * E1 — IV/RV sell gate: a credit-SELL strategy with ivrv &lt; sellFloor is refused (skipDecision)
 *      while KEEPING the strategy so the card stays override-confirmable.
 * E2 — contrary momentum neutralizes a directional credit to an Iron Condor.
 *
 * IV/RV wiring: resolveIv reads the ATM call IV from the chain; ivrv = atmIv / rv. HV is fixed 0.13,
 * rich/cheap thresholds 1.05/0.85, so atmIv 0.159 = RICH (clean), 0.130 = FAIR.
 */
class StrategySelectorMomentumTest {

    private final StrategySelector selector = new StrategySelector(new TradingConfig());

    // ─── E1 — IV/RV sell gate ─────────────────────────────────────────────────────

    /** 30-Oct shape: neutral condor, options underpriced vs realized (ivrv 0.159/0.20 ≈ 0.80 < 1.0). */
    @Test
    void e1_blocksCredit_whenIvRvInverted_butKeepsStrategyForOverride() {
        RecommendationContext ctx = ctx(Bias.NEUTRAL, Strength.WEAK, VixRegime.NORMAL, Confidence.HIGH,
                IvRegime.RICH, MomentumShift.NONE, new BigDecimal("0.20"));
        selector.execute(ctx);

        assertThat(ctx.isSkipDecision()).isTrue();
        assertThat(ctx.getSkipReason()).contains("IV/RV").contains("underpriced");
        // Kept the real credit structure so the card renders legs and is override-confirmable.
        assertThat(ctx.getStrategy()).isEqualTo(Strategy.IRON_CONDOR);
        assertThat(ctx.getIvrv()).isLessThan(BigDecimal.ONE);
    }

    /** close_reason persists as "SKIP_DECISION:" + skipReason into VARCHAR(100) — must fit. */
    @Test
    void e1_reason_fitsCloseReasonColumn() {
        RecommendationContext ctx = ctx(Bias.NEUTRAL, Strength.WEAK, VixRegime.NORMAL, Confidence.HIGH,
                IvRegime.RICH, MomentumShift.NONE, new BigDecimal("0.20"));
        selector.execute(ctx);
        assertThat(("SKIP_DECISION:" + ctx.getSkipReason()).length()).isLessThanOrEqualTo(100);
    }

    @Test
    void e1_allowsCredit_whenIvRvHealthy() {
        RecommendationContext ctx = ctx(Bias.NEUTRAL, Strength.WEAK, VixRegime.NORMAL, Confidence.HIGH,
                IvRegime.RICH, MomentumShift.NONE, new BigDecimal("0.10")); // ivrv 1.59
        selector.execute(ctx);

        assertThat(ctx.isSkipDecision()).isFalse();
        assertThat(ctx.getStrategy()).isEqualTo(Strategy.IRON_CONDOR);
        assertThat(ctx.getIvrv()).isGreaterThanOrEqualTo(BigDecimal.ONE);
    }

    /** RV absent (Agent 1 had insufficient history) → ivrv null → E1 fails open, never blocks. */
    @Test
    void e1_failsOpen_whenRvNull() {
        RecommendationContext ctx = ctx(Bias.NEUTRAL, Strength.WEAK, VixRegime.NORMAL, Confidence.HIGH,
                IvRegime.RICH, MomentumShift.NONE, null);
        selector.execute(ctx);

        assertThat(ctx.isSkipDecision()).isFalse();
        assertThat(ctx.getIvrv()).isNull();
        assertThat(ctx.getStrategy()).isEqualTo(Strategy.IRON_CONDOR);
    }

    /** Debit strategies BUY premium — cheap vol favours them, so E1 never applies. */
    @Test
    void e1_exemptsDebit() {
        RecommendationContext ctx = ctx(Bias.BULLISH, Strength.EXTREME, VixRegime.NORMAL, Confidence.HIGH,
                IvRegime.RICH, MomentumShift.NONE, new BigDecimal("0.40")); // ivrv ≈ 0.40, but debit
        selector.execute(ctx);

        assertThat(ctx.getStrategy()).isEqualTo(Strategy.BULL_CALL_SPREAD);
        assertThat(ctx.isSkipDecision()).isFalse();
    }

    // ─── E2 — contrary momentum neutralizes a directional credit ───────────────────

    @Test
    void e2_bullPut_downShift_neutralizesToCondor() {
        RecommendationContext ctx = ctx(Bias.BULLISH, Strength.MILD, VixRegime.NORMAL, Confidence.HIGH,
                IvRegime.RICH, MomentumShift.SHIFT_DOWN, new BigDecimal("0.10")); // ivrv healthy
        selector.execute(ctx);

        assertThat(ctx.getStrategy()).isEqualTo(Strategy.IRON_CONDOR);
        assertThat(ctx.getSpreadDirection()).isEqualTo(SpreadDirection.CREDIT);
        assertThat(ctx.isSkipDecision()).isFalse();
    }

    @Test
    void e2_bearCall_upShift_neutralizesToCondor() {
        RecommendationContext ctx = ctx(Bias.BEARISH, Strength.MILD, VixRegime.NORMAL, Confidence.HIGH,
                IvRegime.RICH, MomentumShift.SHIFT_UP, new BigDecimal("0.10"));
        selector.execute(ctx);

        assertThat(ctx.getStrategy()).isEqualTo(Strategy.IRON_CONDOR);
        assertThat(ctx.getSpreadDirection()).isEqualTo(SpreadDirection.CREDIT);
    }

    /** A shift AGREEING with the directional credit leaves it untouched. */
    @Test
    void e2_agreeingShift_leavesDirectionalCredit() {
        RecommendationContext ctx = ctx(Bias.BULLISH, Strength.MILD, VixRegime.NORMAL, Confidence.HIGH,
                IvRegime.RICH, MomentumShift.SHIFT_UP, new BigDecimal("0.10"));
        selector.execute(ctx);

        assertThat(ctx.getStrategy()).isEqualTo(Strategy.BULL_PUT_SPREAD);
    }

    /** E2 neutralizes, then E1 re-checks the resulting condor and blocks when IV/RV is inverted. */
    @Test
    void e2_thenE1_neutralizedCondorStillGatedByIvRv() {
        RecommendationContext ctx = ctx(Bias.BULLISH, Strength.MILD, VixRegime.NORMAL, Confidence.HIGH,
                IvRegime.RICH, MomentumShift.SHIFT_DOWN, new BigDecimal("0.20")); // ivrv ≈ 0.80
        selector.execute(ctx);

        assertThat(ctx.getStrategy()).isEqualTo(Strategy.IRON_CONDOR); // E2 applied
        assertThat(ctx.isSkipDecision()).isTrue();                     // E1 then blocked
    }

    // ─── Stash + config switch ─────────────────────────────────────────────────────

    @Test
    void momentumStashedOnContext_evenWhenNone() {
        RecommendationContext ctx = ctx(Bias.NEUTRAL, Strength.WEAK, VixRegime.NORMAL, Confidence.HIGH,
                IvRegime.RICH, MomentumShift.NONE, new BigDecimal("0.10"));
        selector.execute(ctx);

        assertThat(ctx.getMomentumShift()).isEqualTo(MomentumShift.NONE);
        assertThat(ctx.getRealizedVol()).isEqualByComparingTo("0.10");
        assertThat(ctx.getIvrv()).isNotNull();
    }

    /** entryShapingEnabled=false: no E2, no E1 — but the momentum state is still stashed for audit. */
    @Test
    void disabledConfig_stashesButDoesNotShape() {
        TradingConfig cfg = new TradingConfig();
        cfg.getMomentum().setEntryShapingEnabled(false);
        StrategySelector disabled = new StrategySelector(cfg);

        RecommendationContext ctx = ctx(Bias.BULLISH, Strength.MILD, VixRegime.NORMAL, Confidence.HIGH,
                IvRegime.RICH, MomentumShift.SHIFT_DOWN, new BigDecimal("0.20")); // would E2+E1 if enabled
        disabled.execute(ctx);

        assertThat(ctx.getStrategy()).isEqualTo(Strategy.BULL_PUT_SPREAD); // not neutralized
        assertThat(ctx.isSkipDecision()).isFalse();                        // not blocked
        assertThat(ctx.getMomentumShift()).isEqualTo(MomentumShift.SHIFT_DOWN); // still stashed
    }

    // ─── Fixture (mirrors StrategySelectorTest, plus momentumShift + rv) ───────────

    private RecommendationContext ctx(Bias bias, Strength strength, VixRegime vixRegime,
                                      Confidence confidence, IvRegime ivRegime,
                                      MomentumShift shift, BigDecimal rv) {
        Agent1SignalEntity signal = new Agent1SignalEntity();
        signal.setBias(bias);
        signal.setStrength(strength);
        signal.setVixRegime(vixRegime);
        signal.setConfidence(confidence);
        signal.setMomentumShift(shift);
        signal.setRealizedVol5dParkinson(rv);

        BigDecimal atmIv = switch (ivRegime) {
            case RICH  -> new BigDecimal("0.159");
            case FAIR  -> new BigDecimal("0.130");
            case CHEAP -> new BigDecimal("0.100");
        };

        StrikeData atmCall = new StrikeData(24000, OptionType.CE, new BigDecimal("150"),
                atmIv, new BigDecimal("0.50"), new BigDecimal("0.50"),
                BigDecimal.valueOf(100000), new BigDecimal("149"), new BigDecimal("151"), null);
        StrikeData atmPut = new StrikeData(24000, OptionType.PE, new BigDecimal("148"),
                atmIv, new BigDecimal("-0.50"), new BigDecimal("0.50"),
                BigDecimal.valueOf(100000), new BigDecimal("147"), new BigDecimal("149"), null);

        OptionChainData chain = new OptionChainData(
                new BigDecimal("24000"), LocalDate.now().plusDays(5),
                List.of(atmCall), List.of(atmPut),
                24000, new BigDecimal("150"), new BigDecimal("148"));

        RecommendationContext ctx = new RecommendationContext();
        ctx.setSignal(signal);
        ctx.setVix(new BigDecimal("15"));
        ctx.setHistoricalVolatility(new BigDecimal("0.13"));
        ctx.setOptionChainData(chain);
        return ctx;
    }
}
