package com.the3Cgrp.zupptrade.agent3.service;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.the3Cgrp.zupptrade.agent3.config.MonitoringProperties;
import com.the3Cgrp.zupptrade.agent3.domain.entity.MonitoringEvaluationEntity;
import com.the3Cgrp.zupptrade.agent3.dto.EvaluationResponse;
import com.the3Cgrp.zupptrade.agent3.engine.MonitorStrategyFactory;
import com.the3Cgrp.zupptrade.agent3.engine.RegimeGuardEvaluator;
import com.the3Cgrp.zupptrade.agent3.model.EvaluationResult;
import com.the3Cgrp.zupptrade.agent3.model.LiveMarketSnapshot;
import com.the3Cgrp.zupptrade.agent3.model.MonitorEvaluationContext;
import com.the3Cgrp.zupptrade.agent3.model.TradeMonitorData;
import com.the3Cgrp.zupptrade.agent3.repository.MonitoringEvaluationRepository;
import com.the3Cgrp.zupptrade.agent3.util.JsonUtil;
import com.the3Cgrp.zupptrade.agent3.dto.EvaluateOverrideRequest;
import com.the3Cgrp.zupptrade.shared.dto.MonitorConfigDto;
import com.the3Cgrp.zupptrade.shared.enums.MomentumShift;
import com.the3Cgrp.zupptrade.shared.enums.MonitorAction;
import com.the3Cgrp.zupptrade.shared.enums.ThresholdHit;
import com.the3Cgrp.zupptrade.shared.enums.TradeStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

/**
 * Template Method Pattern — evaluation pipeline:
 *   1. Load trade from DB (via JdbcTemplate reader)
 *   2. Deserialize MonitorConfigDto
 *   3. Fetch live market snapshot from Upstox
 *   4. Look up previous evaluation VIX for spike detection
 *   5. Delegate to MonitorStrategy for decision
 *   6. Persist result to monitoring_evaluations
 *   7. Return response to caller (Orchestrator)
 *
 * TODO(orchestrator): Orchestrator polls this endpoint every 5 minutes per active trade.
 *   On READJUST: Orchestrator → Agent5.exit → Agent2.recommend → Agent5.execute
 *   On EXIT:     Orchestrator → Agent5.exitAll (market order)
 *   Agent 3 does NOT write to trade_ledger — that is Agent 5's responsibility after execution.
 *
 * TODO(notifications): Create notifications table; Orchestrator polls and delivers via
 *   configured channel (email / Telegram / Twilio). See task #19 follow-up.
 */
@Service
public class MonitorEvaluationService {

    private static final Logger log = LoggerFactory.getLogger(MonitorEvaluationService.class);

    private final TradeMonitorReader tradeReader;
    private final MarketDataService marketDataService;
    private final MonitorStrategyFactory strategyFactory;
    private final MonitoringEvaluationRepository evaluationRepository;
    private final JsonUtil jsonUtil;
    private final Clock clock;
    private final Agent1SignalReader signalReader;
    private final RegimeGuardEvaluator regimeGuard;
    private final MonitoringProperties props;

    public MonitorEvaluationService(TradeMonitorReader tradeReader,
                                     MarketDataService marketDataService,
                                     MonitorStrategyFactory strategyFactory,
                                     MonitoringEvaluationRepository evaluationRepository,
                                     JsonUtil jsonUtil,
                                     Clock clock,
                                     Agent1SignalReader signalReader,
                                     RegimeGuardEvaluator regimeGuard,
                                     MonitoringProperties props) {
        this.tradeReader = tradeReader;
        this.marketDataService = marketDataService;
        this.strategyFactory = strategyFactory;
        this.evaluationRepository = evaluationRepository;
        this.jsonUtil = jsonUtil;
        this.clock = clock;
        this.signalReader = signalReader;
        this.regimeGuard = regimeGuard;
        this.props = props;
    }

    /**
     * REST endpoint path — loads the trade, fetches its own live snapshot, then evaluates.
     * Throws ResponseStatusException on not-found or invalid state (HTTP-appropriate).
     */
    @Transactional
    public EvaluationResponse evaluate(UUID tradeId) {
        return evaluate(tradeId, null);
    }

    /**
     * REST endpoint path with optional override — used for offline/weekend testing.
     * When overrides is non-null and has niftySpot set, a synthetic snapshot is built
     * from the provided values instead of calling Upstox. All other fields in the
     * override that are null default to zero (LTPs) or null (IV, VIX).
     */
    @Transactional
    public EvaluationResponse evaluate(UUID tradeId, EvaluateOverrideRequest overrides) {
        TradeMonitorData trade = loadAndValidate(tradeId);
        MonitorConfigDto config = deserializeConfig(trade);
        LiveMarketSnapshot liveData;
        if (overrides != null && overrides.hasOverrides()) {
            log.warn("agent3.evaluation.override tradeId={} spot={} vix={} — OFFLINE/TEST MODE",
                    tradeId, overrides.niftySpot(), overrides.vix());
            liveData = new LiveMarketSnapshot(
                    overrides.niftySpot(),
                    overrides.vix(),
                    overrides.shortLegLtp(),
                    overrides.longLegLtp(),
                    overrides.shortLegIv());
        } else {
            liveData = marketDataService.fetchSnapshot(
                    config.shortLeg(), config.longLeg(),
                    config.shortLeg2(), config.longLeg2(), config.expiryDate());   // CE legs: Iron Condor only
        }
        return doEvaluate(trade, config, liveData);
    }

    /**
     * Scheduler path — trade data and snapshot already prepared by the monitoring cycle.
     * No DB load, no Upstox call — uses the pre-fetched batch data for the current cycle.
     */
    @Transactional
    public EvaluationResponse evaluate(TradeMonitorData trade, MonitorConfigDto config,
                                        LiveMarketSnapshot snapshot) {
        return doEvaluate(trade, config, snapshot);
    }

    /** Core evaluation logic shared by both paths. */
    private EvaluationResponse doEvaluate(TradeMonitorData trade, MonitorConfigDto config,
                                            LiveMarketSnapshot liveData) {
        UUID tradeId = trade.tradeId();

        BigDecimal previousVix = evaluationRepository.findLatestByTradeId(tradeId)
                .map(MonitoringEvaluationEntity::getVixLevel)
                .orElse(null);
        BigDecimal entryVix = extractEntryVix(trade.marketContextJson());
        boolean readjustmentEntry = extractReadjustmentEntry(trade.marketContextJson());
        int currentDte = (int) ChronoUnit.DAYS.between(LocalDate.now(clock), config.expiryDate());

        MonitorEvaluationContext ctx = new MonitorEvaluationContext(
                config, liveData, currentDte, previousVix, entryVix);

        EvaluationResult result = strategyFactory.resolve(config.strategy()).evaluate(ctx);

        // ── 3:10 PM Momentum-Shift + RV/IV regime guard (Part C) ──────────────────
        // Evaluated ONCE/day in the trigger window only — the single signal fetch here serves both
        // the regime guard (C2/C3) and the deviation flag (C5). Outside the window: zero overhead.
        boolean deviationFlag = false;
        LocalTime now = LocalTime.now(clock);
        if (regimeGuard.isGuardWindow(now)) {
            Agent1SignalReader.RegimeSignal sig = signalReader.latestForExpiry(config.expiryDate()).orElse(null);
            MomentumShift shift = (sig != null && sig.momentumShift() != null) ? sig.momentumShift() : MomentumShift.NONE;
            BigDecimal rv = sig != null ? sig.realizedVol() : null;
            BigDecimal ivrv = ivrv(liveData.shortLegIv(), rv);

            boolean adverse = regimeGuard.isAdverse(now, shift, config);
            // Precedence (C2): an already-EXIT result (breach / MTM / VIX-spike) keeps its own reason;
            // the guard only overrides a non-EXIT decision (HOLD/WATCH/READJUST/PAUSE).
            if (adverse && result.action() != MonitorAction.EXIT) {
                result = regimeGuard.propose(result, shift, ivrv);
            }
            // Phase 1: an adverse shift is EXIT-only — reuse the exit-guard downgrade (third condition).
            result = applyReadjustmentExitGuard(result, readjustmentEntry, currentDte, adverse);

            deviationFlag = deviationExceeded(sig, trade.agent1SignalId());
            log.info("agent3.regime_guard tradeId={} tradeCode={} shift={} ivrv={} adverse={} deviationFlag={} action={}",
                    tradeId, trade.tradeCode(), shift, ivrv, adverse, deviationFlag, result.action());
        } else {
            // A trade opened as a readjustment re-entry is EXIT-only — never readjusted again.
            // At DTE=0 no trade is ever readjusted (expiry day) — exit instead. Both downgrade READJUST → EXIT.
            result = applyReadjustmentExitGuard(result, readjustmentEntry, currentDte);
        }

        log.info("agent3.evaluation.complete tradeId={} tradeCode={} action={} threshold={} pop={} pnl={}",
                tradeId, trade.tradeCode(), result.action(), result.thresholdHit(),
                result.livePop(), result.markToMarketPnl());

        MonitoringEvaluationEntity entity = persist(tradeId, liveData, result);
        return toResponse(entity.getId(), tradeId, liveData, result, deviationFlag);
    }

    /** IV/RV using the live short-leg IV as the IV proxy; null when either input is missing/zero. */
    private BigDecimal ivrv(BigDecimal shortLegIv, BigDecimal rv) {
        if (rv == null || rv.signum() <= 0 || shortLegIv == null || shortLegIv.signum() <= 0) return null;
        return shortLegIv.divide(rv, 4, RoundingMode.HALF_UP);
    }

    /** C5 deviation flag: |today composite − entry composite| ≥ threshold. Missing data → false. */
    private boolean deviationExceeded(Agent1SignalReader.RegimeSignal todaySignal, UUID entrySignalId) {
        if (todaySignal == null || todaySignal.compositeScore() == null) return false;
        BigDecimal entry = signalReader.entryComposite(entrySignalId).orElse(null);
        if (entry == null) return false;
        return todaySignal.compositeScore().subtract(entry).abs()
                .compareTo(props.getRegimeDeviationThreshold()) >= 0;
    }

    private TradeMonitorData loadAndValidate(UUID tradeId) {
        TradeMonitorData trade = tradeReader.findById(tradeId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "Trade not found: " + tradeId));
        if (!isEligibleForMonitoring(trade.status())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Trade " + trade.tradeCode() + " is not in a monitorable state: " + trade.status());
        }
        if (trade.monitorConfigJson() == null) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "Trade " + trade.tradeCode() + " has no monitor_config — Agent 5 may not have confirmed fills yet.");
        }
        return trade;
    }

    private MonitorConfigDto deserializeConfig(TradeMonitorData trade) {
        return jsonUtil.fromJson(trade.monitorConfigJson(), MonitorConfigDto.class);
    }

    private boolean isEligibleForMonitoring(TradeStatus status) {
        // EXIT_FAILED: previous exit attempt failed — re-evaluate and retry exit
        return status == TradeStatus.ACTIVE
                || status == TradeStatus.CONFIRMED
                || status == TradeStatus.EXIT_FAILED;
    }

    /** Extract VIX at trade entry from market_context JSONB. */
    private BigDecimal extractEntryVix(String marketContextJson) {
        if (marketContextJson == null) return null;
        try {
            MarketContextSnapshot snap = jsonUtil.fromJson(marketContextJson, MarketContextSnapshot.class);
            return snap.vix();
        } catch (Exception e) {
            log.warn("agent3.market_context.parse_error error={}", e.getMessage());
            return null;
        }
    }

    /** True when the trade was opened as a readjustment re-entry (from market_context JSONB). */
    private boolean extractReadjustmentEntry(String marketContextJson) {
        if (marketContextJson == null) return false;
        try {
            MarketContextSnapshot snap = jsonUtil.fromJson(marketContextJson, MarketContextSnapshot.class);
            return snap.readjustmentEntry() != null && snap.readjustmentEntry();
        } catch (Exception e) {
            log.warn("agent3.market_context.parse_error error={}", e.getMessage());
            return false;
        }
    }

    /**
     * Downgrades a READJUST decision to EXIT when the trade must not be readjusted:
     *   - it was itself opened as a readjustment re-entry (one readjustment only), or
     *   - it is expiry day (DTE=0) — no trade is ever readjusted on expiry, only exited.
     * All other actions (HOLD/WATCH/EXIT/PAUSE) pass through unchanged. Pure and deterministic.
     */
    static EvaluationResult applyReadjustmentExitGuard(EvaluationResult result,
                                                       boolean readjustmentEntry, int currentDte) {
        return applyReadjustmentExitGuard(result, readjustmentEntry, currentDte, false);
    }

    /**
     * Downgrades a READJUST decision to EXIT when the trade must not be readjusted:
     *   - it was itself opened as a readjustment re-entry (one readjustment only), or
     *   - it is expiry day (DTE=0) — no trade is ever readjusted on expiry, only exited, or
     *   - a 3:10 regime-guard adverse shift fired (Phase 1 — EXIT-only, no auto re-entry at 3:10).
     * All other actions (HOLD/WATCH/EXIT/PAUSE) pass through unchanged. Pure and deterministic.
     */
    static EvaluationResult applyReadjustmentExitGuard(EvaluationResult result,
                                                       boolean readjustmentEntry, int currentDte,
                                                       boolean regimeGuardAdverse) {
        if (result == null || result.action() != MonitorAction.READJUST) {
            return result; // only READJUST is ever downgraded
        }
        if (!readjustmentEntry && currentDte != 0 && !regimeGuardAdverse) {
            return result; // normal trade, not expiry day, no adverse regime shift — readjustment allowed
        }
        String why = regimeGuardAdverse
                ? "3:10 regime guard adverse shift — EXIT-only (no auto re-entry at 3:10)"
                : readjustmentEntry
                        ? "readjustment re-entry is EXIT-only — not readjusted again"
                        : "expiry day (DTE=0) — exit instead of readjust";
        String reason = "[READJUST → EXIT: " + why + "] " + result.reason();
        return new EvaluationResult(MonitorAction.EXIT, result.thresholdHit(), reason,
                result.currentNetPremium(), result.markToMarketPnl(), result.livePop(), result.detail());
    }

    @Transactional
    protected MonitoringEvaluationEntity persist(UUID tradeId,
                                                  LiveMarketSnapshot liveData,
                                                  EvaluationResult result) {
        MonitoringEvaluationEntity entity = new MonitoringEvaluationEntity();
        entity.setTradeId(tradeId);
        entity.setEvaluatedAt(clock.instant());
        entity.setAction(result.action());
        entity.setThresholdHit(result.thresholdHit() != null ? result.thresholdHit() : ThresholdHit.NONE);
        entity.setReason(result.reason());
        entity.setSpotPrice(liveData.spot());
        entity.setVixLevel(liveData.vix());
        entity.setCurrentPop(result.livePop());
        entity.setCurrentNetPremium(result.currentNetPremium());
        entity.setMarkToMarketPnl(result.markToMarketPnl());
        entity.setShortLegLtp(liveData.shortLegLtp());
        entity.setLongLegLtp(liveData.longLegLtp());
        if (result.detail() != null) {
            entity.setEvaluationDetail(jsonUtil.toJson(result.detail()));
        }
        return evaluationRepository.save(entity);
    }

    private EvaluationResponse toResponse(UUID evalId, UUID tradeId,
                                           LiveMarketSnapshot liveData,
                                           EvaluationResult result,
                                           boolean regimeDeviationFlag) {
        return new EvaluationResponse(
                evalId,
                tradeId,
                result.action(),
                result.thresholdHit(),
                result.reason(),
                liveData.spot(),
                liveData.vix(),
                result.livePop(),
                result.markToMarketPnl(),
                result.currentNetPremium(),
                liveData.shortLegLtp(),
                liveData.longLegLtp(),
                clock.instant(),
                regimeDeviationFlag
        );
    }

    /** Minimal projection to extract VIX and the readjustment flag from market_context JSONB. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    private record MarketContextSnapshot(
            @JsonProperty("vix") BigDecimal vix,
            @JsonProperty("readjustmentEntry") Boolean readjustmentEntry
    ) {}
}
