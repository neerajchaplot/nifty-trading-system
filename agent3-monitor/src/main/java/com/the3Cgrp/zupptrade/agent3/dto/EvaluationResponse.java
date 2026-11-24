package com.the3Cgrp.zupptrade.agent3.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.the3Cgrp.zupptrade.shared.enums.MonitorAction;
import com.the3Cgrp.zupptrade.shared.enums.ThresholdHit;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record EvaluationResponse(
        UUID evaluationId,
        UUID tradeId,
        MonitorAction action,
        ThresholdHit thresholdHit,
        String reason,
        BigDecimal spotPrice,
        BigDecimal vixLevel,
        BigDecimal currentPop,
        BigDecimal markToMarketPnl,
        BigDecimal currentNetPremium,
        BigDecimal shortLegLtp,
        BigDecimal longLegLtp,
        Instant evaluatedAt,
        /** C5: true when today's Agent 1 composite has moved ≥ threshold from the trade's entry composite. */
        boolean regimeDeviationFlag
) {
    /** Back-compat constructor (pre-Part-C callers) — no deviation flag. */
    public EvaluationResponse(UUID evaluationId, UUID tradeId, MonitorAction action, ThresholdHit thresholdHit,
                              String reason, BigDecimal spotPrice, BigDecimal vixLevel, BigDecimal currentPop,
                              BigDecimal markToMarketPnl, BigDecimal currentNetPremium, BigDecimal shortLegLtp,
                              BigDecimal longLegLtp, Instant evaluatedAt) {
        this(evaluationId, tradeId, action, thresholdHit, reason, spotPrice, vixLevel, currentPop,
                markToMarketPnl, currentNetPremium, shortLegLtp, longLegLtp, evaluatedAt, false);
    }
}
