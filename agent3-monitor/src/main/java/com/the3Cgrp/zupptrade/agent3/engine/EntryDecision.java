package com.the3Cgrp.zupptrade.agent3.engine;

import com.the3Cgrp.zupptrade.shared.enums.FuturePlanStatus;

import java.math.BigDecimal;
import java.time.OffsetDateTime;

/**
 * Outcome of one entry-FSM evaluation for a futures plan (spec §3).
 * {@code state} is the coarse status to persist; {@code fire} is true only on a fresh CONFIRMED
 * (entry trigger just met → hand to Agent 5).
 *
 * On CONFIRMED, {@code triggerPrice}/{@code triggerAt} describe the candle that confirmed the
 * entry: its close (the realistic fill price) and its end time (the moment of the fill).
 * Both are null for every other state.
 */
public record EntryDecision(
        FuturePlanStatus state,
        boolean fire,
        String reason,
        BigDecimal triggerPrice,
        OffsetDateTime triggerAt
) {
    static EntryDecision of(FuturePlanStatus state, String reason) {
        return new EntryDecision(state, false, reason, null, null);
    }

    static EntryDecision confirmed(BigDecimal triggerPrice, OffsetDateTime triggerAt, String reason) {
        return new EntryDecision(FuturePlanStatus.CONFIRMED, true, reason, triggerPrice, triggerAt);
    }
}
