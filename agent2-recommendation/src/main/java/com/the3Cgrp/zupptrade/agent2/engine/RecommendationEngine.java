package com.the3Cgrp.zupptrade.agent2.engine;

import com.the3Cgrp.zupptrade.agent2.engine.layer1.StrategySelector;
import com.the3Cgrp.zupptrade.agent2.engine.layer2.AsymmetricCondorShaper;
import com.the3Cgrp.zupptrade.agent2.engine.layer2.ExpectedMoveCalculator;
import com.the3Cgrp.zupptrade.agent2.engine.layer3.StrikeSelector;
import com.the3Cgrp.zupptrade.agent2.engine.layer4.GateValidator;
import com.the3Cgrp.zupptrade.agent2.engine.layer5.PositionSizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import static net.logstash.logback.argument.StructuredArguments.kv;

/**
 * Orchestrates the 5-layer recommendation algorithm.
 * Each layer reads from and writes into the shared RecommendationContext.
 * Halts early if strategy resolves to NO_TRADE or SKIP, or if hard gates fail.
 */
@Component
public class RecommendationEngine {

    private static final Logger log = LoggerFactory.getLogger(RecommendationEngine.class);

    private final StrategySelector strategySelector;
    private final ExpectedMoveCalculator expectedMoveCalculator;
    private final AsymmetricCondorShaper asymmetricCondorShaper;
    private final StrikeSelector strikeSelector;
    private final GateValidator gateValidator;
    private final PositionSizer positionSizer;

    public RecommendationEngine(StrategySelector strategySelector,
                                ExpectedMoveCalculator expectedMoveCalculator,
                                AsymmetricCondorShaper asymmetricCondorShaper,
                                StrikeSelector strikeSelector,
                                GateValidator gateValidator,
                                PositionSizer positionSizer) {
        this.strategySelector = strategySelector;
        this.expectedMoveCalculator = expectedMoveCalculator;
        this.asymmetricCondorShaper = asymmetricCondorShaper;
        this.strikeSelector = strikeSelector;
        this.gateValidator = gateValidator;
        this.positionSizer = positionSizer;
    }

    public RecommendationContext execute(RecommendationContext ctx) {
        log.info("engine.start",
                kv("expiryDate", ctx.getExpiryDate() != null ? ctx.getExpiryDate().toString() : null),
                kv("dte", ctx.getDte()),
                kv("spot", ctx.getSpot()),
                kv("vix", ctx.getVix()));

        strategySelector.execute(ctx);
        // StrategySelector always sets a real strategy — SKIP/NO_TRADE decisions are recorded
        // as skipDecision=true on the context, and a fallback strategy is used instead.
        // The service layer converts skipDecision → REJECTED (prod) or PENDING_CONFIRM (testing).

        expectedMoveCalculator.execute(ctx);
        // E3/E4 — shape the condor asymmetrically when a momentum shift is present (no-op otherwise).
        asymmetricCondorShaper.execute(ctx);
        strikeSelector.execute(ctx);
        gateValidator.execute(ctx);

        // In testing mode (hardGateEnabled=false) GateValidator forces allHardGatesPassed=true,
        // so this check is effectively bypassed and PositionSizer always runs.
        if (!ctx.isAllHardGatesPassed() && ctx.isHardGateEnabled()) {
            log.info("engine.early.exit", kv("reason", "HARD_GATE_FAILURE"));
            return ctx;
        }

        positionSizer.execute(ctx);

        log.info("engine.complete",
                kv("strategy", ctx.getStrategy()),
                kv("lots", ctx.getLots()),
                kv("roc", ctx.getRoc()),
                kv("allGatesPassed", ctx.isAllHardGatesPassed()));

        return ctx;
    }
}
