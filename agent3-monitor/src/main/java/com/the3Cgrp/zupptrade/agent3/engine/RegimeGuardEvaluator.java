package com.the3Cgrp.zupptrade.agent3.engine;

import com.the3Cgrp.zupptrade.agent3.config.MonitoringProperties;
import com.the3Cgrp.zupptrade.agent3.model.EvaluationResult;
import com.the3Cgrp.zupptrade.shared.dto.MonitorConfigDto;
import com.the3Cgrp.zupptrade.shared.dto.TradeLegDto;
import com.the3Cgrp.zupptrade.shared.enums.MomentumShift;
import com.the3Cgrp.zupptrade.shared.enums.MonitorAction;
import com.the3Cgrp.zupptrade.shared.enums.OptionType;
import com.the3Cgrp.zupptrade.shared.enums.ThresholdHit;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalTime;

import org.springframework.stereotype.Component;

/**
 * 3:10 PM Momentum-Shift + RV/IV regime guard (SPEC_MOMENTUM_RVIV_REGIME_FEATURE Part C, §C2–C3).
 *
 * Pure and deterministic. Fires ONCE/day in the trigger window, on CREDIT positions only, when the
 * day's momentum shift has turned against a held short wing:
 * <pre>
 *   adverse = (SHIFT_UP   AND live call short)  OR  (SHIFT_DOWN AND live put short)
 * </pre>
 * On an adverse match it proposes READJUST (tagged {@link ThresholdHit#REGIME_GUARD_EXIT}); the
 * caller's exit-guard downgrades that to a Phase-1 EXIT (no auto re-entry at 3:10). A shift agreeing
 * with the position, NONE, a debit position, or any time outside the window → no-op.
 */
@Component
public class RegimeGuardEvaluator {

    private final MonitoringProperties props;

    public RegimeGuardEvaluator(MonitoringProperties props) {
        this.props = props;
    }

    /**
     * True when the 3:10 window is open (guard enabled + now inside the trigger window), regardless
     * of adverse match. The caller uses this to decide whether to do the single per-cycle signal
     * fetch that serves both the guard and the C5 deviation flag.
     */
    public boolean isGuardWindow(LocalTime now) {
        return props.isRegimeGuardEnabled() && inWindow(now);
    }

    /**
     * True when the guard should fire: enabled, inside the 3:10 window, a CREDIT position, and the
     * day's shift has turned against a live short wing. Debit positions are exempt (their short leg
     * is a hedge cap, not a sold wing).
     */
    public boolean isAdverse(LocalTime now, MomentumShift shift, MonitorConfigDto config) {
        if (!props.isRegimeGuardEnabled()) return false;
        if (!inWindow(now)) return false;
        if (shift == null || shift == MomentumShift.NONE) return false;
        if (config == null || config.strategy() == null || !config.strategy().isCredit()) return false;

        return (shift == MomentumShift.SHIFT_UP && hasLiveCallShort(config))
                || (shift == MomentumShift.SHIFT_DOWN && hasLivePutShort(config));
    }

    /**
     * Rewrites an adverse decision to a READJUST proposal with the regime reason. Only call when
     * {@link #isAdverse} is true AND the base action is not already EXIT (a breach / MTM / VIX-spike
     * EXIT keeps its own, more specific, reason). The exit-guard then downgrades this to EXIT.
     */
    public EvaluationResult propose(EvaluationResult base, MomentumShift shift, BigDecimal ivrv) {
        String wing = (shift == MomentumShift.SHIFT_UP) ? "call" : "put";
        boolean inverted = ivrv != null && ivrv.compareTo(props.getRegimeGuardSellFloor()) < 0;
        String tail = inverted
                ? "IV/RV " + ivrv.setScale(2, RoundingMode.HALF_UP) + " < "
                        + props.getRegimeGuardSellFloor().setScale(2, RoundingMode.HALF_UP)
                        + " — nothing safe to re-enter"
                : "exit flat, review a fresh trade";
        String reason = "3:10 regime guard — momentum " + shift + " against live " + wing
                + " short; " + tail;
        return new EvaluationResult(MonitorAction.READJUST, ThresholdHit.REGIME_GUARD_EXIT, reason,
                base.currentNetPremium(), base.markToMarketPnl(), base.livePop(), base.detail());
    }

    private boolean inWindow(LocalTime now) {
        if (now == null) return false;
        LocalTime start = LocalTime.of(props.getRegimeGuardTriggerHour(), props.getRegimeGuardTriggerMinute());
        LocalTime end = start.plusMinutes(props.getRegimeGuardWindowMinutes());
        return !now.isBefore(start) && now.isBefore(end);
    }

    private boolean hasLivePutShort(MonitorConfigDto config) {
        return isShort(config.shortLeg(), OptionType.PE) || isShort(config.shortLeg2(), OptionType.PE);
    }

    private boolean hasLiveCallShort(MonitorConfigDto config) {
        return isShort(config.shortLeg(), OptionType.CE) || isShort(config.shortLeg2(), OptionType.CE);
    }

    private boolean isShort(TradeLegDto leg, OptionType type) {
        return leg != null && leg.optionType() == type;
    }
}
