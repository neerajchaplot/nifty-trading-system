package com.the3Cgrp.zupptrade.shared.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;
import java.time.OffsetDateTime;

/**
 * A filled futures plan's live position: the fill and its trailing stop (V131).
 *
 * @param fillPrice   the (simulated or broker) fill
 * @param initialStop the stop at entry — slippage-shifted when recorded, else the planned stop
 * @param currentStop the stop in force now (moves only in the trade's favour)
 * @param stopPhase   INITIAL / BREAKEVEN / TRAILING / LOCKED
 * @param bestClose   best completed 5-min close since the fill (null before the first one)
 * @param stopMovedAt end of the candle that last moved the stop (null while it hasn't moved)
 * @param breakevenAt  the 5-min close that moves the stop to breakeven (half the risk or halfway to
 *                     the target, whichever comes first); null when trailing is off
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record FuturesPositionDto(
        BigDecimal fillPrice,
        BigDecimal initialStop,
        BigDecimal currentStop,
        String stopPhase,
        BigDecimal bestClose,
        OffsetDateTime stopMovedAt,
        BigDecimal breakevenAt
) {}
