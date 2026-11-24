package com.the3Cgrp.zupptrade.agent3.engine;

import com.the3Cgrp.zupptrade.agent3.config.MonitoringProperties;
import com.the3Cgrp.zupptrade.agent3.model.EvaluationResult;
import com.the3Cgrp.zupptrade.shared.dto.MonitorConfigDto;
import com.the3Cgrp.zupptrade.shared.dto.TradeLegDto;
import com.the3Cgrp.zupptrade.shared.enums.*;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 3:10 regime guard logic (SPEC_MOMENTUM_RVIV_REGIME_FEATURE Part C, §C2/§C3).
 * adverse = (SHIFT_UP ∧ live call short) ∨ (SHIFT_DOWN ∧ live put short), CREDIT only, in-window only.
 */
class RegimeGuardEvaluatorTest {

    private final RegimeGuardEvaluator guard = new RegimeGuardEvaluator(new MonitoringProperties());

    private static final LocalTime IN_WINDOW  = LocalTime.of(15, 12);   // [15:10, 15:15)
    private static final LocalTime BEFORE_WIN = LocalTime.of(15, 5);
    private static final LocalTime AFTER_WIN  = LocalTime.of(15, 16);

    // ── adverse matching ───────────────────────────────────────────────────────────

    @Test
    void ironCondor_shiftUp_callWing_isAdverse() {
        assertThat(guard.isAdverse(IN_WINDOW, MomentumShift.SHIFT_UP, ironCondor())).isTrue();
    }

    @Test
    void ironCondor_shiftDown_putWing_isAdverse() {
        assertThat(guard.isAdverse(IN_WINDOW, MomentumShift.SHIFT_DOWN, ironCondor())).isTrue();
    }

    @Test
    void bullPut_shiftDown_putWing_isAdverse() {
        assertThat(guard.isAdverse(IN_WINDOW, MomentumShift.SHIFT_DOWN, bullPut())).isTrue();
    }

    @Test
    void bullPut_shiftUp_agreeingSide_notAdverse() {
        // Bull put has only a PE short; an up-shift threatens the call side it does not hold.
        assertThat(guard.isAdverse(IN_WINDOW, MomentumShift.SHIFT_UP, bullPut())).isFalse();
    }

    @Test
    void bearCall_shiftUp_callWing_isAdverse() {
        assertThat(guard.isAdverse(IN_WINDOW, MomentumShift.SHIFT_UP, bearCall())).isTrue();
    }

    @Test
    void noneShift_neverAdverse() {
        assertThat(guard.isAdverse(IN_WINDOW, MomentumShift.NONE, ironCondor())).isFalse();
    }

    @Test
    void debitSpread_exempt() {
        // Bull call spread has a short CALL (a hedge cap), but it is not a sold wing → exempt.
        assertThat(guard.isAdverse(IN_WINDOW, MomentumShift.SHIFT_UP, bullCall())).isFalse();
    }

    @Test
    void outsideWindow_notAdverse() {
        assertThat(guard.isAdverse(BEFORE_WIN, MomentumShift.SHIFT_UP, ironCondor())).isFalse();
        assertThat(guard.isAdverse(AFTER_WIN,  MomentumShift.SHIFT_UP, ironCondor())).isFalse();
    }

    @Test
    void disabledConfig_notAdverse() {
        MonitoringProperties p = new MonitoringProperties();
        p.setRegimeGuardEnabled(false);
        RegimeGuardEvaluator disabled = new RegimeGuardEvaluator(p);
        assertThat(disabled.isAdverse(IN_WINDOW, MomentumShift.SHIFT_UP, ironCondor())).isFalse();
    }

    @Test
    void isGuardWindow_tracksWindowAndEnabled() {
        assertThat(guard.isGuardWindow(IN_WINDOW)).isTrue();
        assertThat(guard.isGuardWindow(BEFORE_WIN)).isFalse();
        assertThat(guard.isGuardWindow(AFTER_WIN)).isFalse();
    }

    // ── propose() ────────────────────────────────────────────────────────────────

    @Test
    void propose_shiftUp_readjustWithRegimeThreshold_callWing() {
        EvaluationResult out = guard.propose(hold(), MomentumShift.SHIFT_UP, new BigDecimal("1.20"));
        assertThat(out.action()).isEqualTo(MonitorAction.READJUST);
        assertThat(out.thresholdHit()).isEqualTo(ThresholdHit.REGIME_GUARD_EXIT);
        assertThat(out.reason()).contains("call").contains("exit flat");
        // base numbers preserved
        assertThat(out.markToMarketPnl()).isEqualByComparingTo("-1000.00");
    }

    @Test
    void propose_ivrvInverted_saysNothingSafeToReEnter() {
        EvaluationResult out = guard.propose(hold(), MomentumShift.SHIFT_DOWN, new BigDecimal("0.80"));
        assertThat(out.reason()).contains("put").contains("nothing safe to re-enter").contains("IV/RV 0.80");
    }

    @Test
    void propose_nullIvrv_exitFlat() {
        EvaluationResult out = guard.propose(hold(), MomentumShift.SHIFT_UP, null);
        assertThat(out.reason()).contains("exit flat");
    }

    // ── fixtures ─────────────────────────────────────────────────────────────────

    private static EvaluationResult hold() {
        return new EvaluationResult(MonitorAction.HOLD, ThresholdHit.NONE, "all good",
                new BigDecimal("20.00"), new BigDecimal("-1000.00"), new BigDecimal("0.82"),
                Map.of("spot", new BigDecimal("23400")));
    }

    private static TradeLegDto leg(OptionType type) {
        return new TradeLegDto(type, 23000, new BigDecimal("20"), LegAction.SELL,
                new BigDecimal("-0.15"), new BigDecimal("0.15"), "NFO|" + type);
    }

    private static MonitorConfigDto ironCondor() {
        return MonitorConfigDto.ironCondor(UUID.randomUUID(), Strategy.IRON_CONDOR, SpreadDirection.CREDIT,
                leg(OptionType.PE), leg(OptionType.PE), leg(OptionType.CE), leg(OptionType.CE),
                null, 1, 65, null, null, false, null, null, LocalDate.now(), 3);
    }

    private static MonitorConfigDto bullPut() {
        return MonitorConfigDto.twoLeg(UUID.randomUUID(), Strategy.BULL_PUT_SPREAD, SpreadDirection.CREDIT,
                leg(OptionType.PE), leg(OptionType.PE), null, 1, 65, null, null, false, null, null,
                LocalDate.now(), 3);
    }

    private static MonitorConfigDto bearCall() {
        return MonitorConfigDto.twoLeg(UUID.randomUUID(), Strategy.BEAR_CALL_SPREAD, SpreadDirection.CREDIT,
                leg(OptionType.CE), leg(OptionType.CE), null, 1, 65, null, null, false, null, null,
                LocalDate.now(), 3);
    }

    private static MonitorConfigDto bullCall() {
        return MonitorConfigDto.twoLeg(UUID.randomUUID(), Strategy.BULL_CALL_SPREAD, SpreadDirection.DEBIT,
                leg(OptionType.CE), leg(OptionType.CE), null, 1, 65, null, null, false, null, null,
                LocalDate.now(), 3);
    }
}
