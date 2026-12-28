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
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record FuturesPositionDto(
        BigDecimal fillPrice,
        BigDecimal initialStop,
        BigDecimal currentStop,
        String stopPhase,
        BigDecimal bestClose,
        OffsetDateTime stopMovedAt
) {}
