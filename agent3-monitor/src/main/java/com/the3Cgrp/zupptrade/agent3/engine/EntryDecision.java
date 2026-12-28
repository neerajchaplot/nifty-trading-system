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
 *
 * {@code lastMiss} is the most recent rotation setup (after arming) that completed beyond the entry
 * zone — the move ran away without the plan, so the setup was dropped and needs a fresh touch.
 * Null when there was none. It can accompany any state (a later fresh touch may already be in
 * progress), so the caller notifies on it independently of the state change.
 */
public record EntryDecision(
        FuturePlanStatus state,
        boolean fire,
        String reason,
        BigDecimal triggerPrice,
        OffsetDateTime triggerAt,
        Miss lastMiss
) {
    /**
     * A missed rotation setup: the candle that completed the required closes ({@code at} = its end),
     * its close, and the entry-zone limit that close was beyond.
     */
    public record Miss(OffsetDateTime at, BigDecimal close, BigDecimal zoneLimit) {}

    static EntryDecision of(FuturePlanStatus state, String reason) {
        return of(state, reason, null);
    }

    static EntryDecision of(FuturePlanStatus state, String reason, Miss lastMiss) {
        return new EntryDecision(state, false, reason, null, null, lastMiss);
    }

    static EntryDecision confirmed(BigDecimal triggerPrice, OffsetDateTime triggerAt, String reason) {
        return confirmed(triggerPrice, triggerAt, reason, null);
    }

    static EntryDecision confirmed(BigDecimal triggerPrice, OffsetDateTime triggerAt, String reason, Miss lastMiss) {
        return new EntryDecision(FuturePlanStatus.CONFIRMED, true, reason, triggerPrice, triggerAt, lastMiss);
    }
}
