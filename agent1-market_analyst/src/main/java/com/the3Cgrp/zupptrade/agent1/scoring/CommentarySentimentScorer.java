package com.the3Cgrp.zupptrade.agent1.scoring;

import com.the3Cgrp.zupptrade.agent1.config.TradingProperties;
import com.the3Cgrp.zupptrade.agent1.domain.model.MarketInputs;
import com.the3Cgrp.zupptrade.agent1.domain.model.TierScore;
import org.springframework.stereotype.Component;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Tier 4 — Commentary and News Sentiment (weight: 10%).
 * <ul>
 *   <li><b>No user commentary</b> → Marketaux ^NSEI sentiment alone, at its raw continuous face value.</li>
 *   <li><b>User commentary present</b> → commentary-weighted CONTINUOUS blend of the LLM commentary
 *       vote (±1) and the raw Marketaux sentiment (default 80/20 — commentary trusted most). Marketaux
 *       is never bucketed here, so news leans against commentary only in proportion to its strength and
 *       can never nullify it.</li>
 * </ul>
 * LLM failure or missing input → treated as 0/absent. Never propagates exceptions.
 */
@Component
public class CommentarySentimentScorer implements TierScorer {

    private static final Logger log = LoggerFactory.getLogger(CommentarySentimentScorer.class);

    private final TradingProperties props;

    public CommentarySentimentScorer(TradingProperties props) {
        this.props = props;
    }

    @Override
    public String getTierName() { return "TIER_4_COMMENTARY_SENTIMENT"; }

    @Override
    public BigDecimal getWeight() { return props.getScoring().getTier4Weight(); }

    @Override
    public TierScore calculate(MarketInputs inputs) {
        BigDecimal sentiment = inputs.getMarketauxSentiment();
        String commentaryBias = inputs.getCommentaryBias();   // null = no user commentary provided
        int vMktx = voteMarketaux(sentiment);

        log.info("agent1.tier4 marketaux_sentiment: score={} (>{}=bull, <{}=bear)  → {}",
                sentiment, props.getScoring().getMarketauxBullish(), props.getScoring().getMarketauxBearish(),
                vLabel(vMktx));

        // No user commentary → do NOT dilute Marketaux with a 0 LLM vote.
        // Take the Marketaux sentiment at face value as the tier average (already in [-1, 1]).
        // The bucketed vote is still recorded in signals for audit/display.
        if (commentaryBias == null) {
            BigDecimal average = sentiment != null
                    ? clampToUnit(sentiment).setScale(4, RoundingMode.HALF_UP)
                    : BigDecimal.ZERO.setScale(4, RoundingMode.HALF_UP);
            BigDecimal contribution = average.multiply(getWeight()).setScale(4, RoundingMode.HALF_UP);
            log.info("agent1.tier4 llm_commentary:      bias=null (not provided) → Marketaux at face value, tier_avg={}", average);

            Map<String, Integer> signals = new LinkedHashMap<>();
            signals.put("marketaux_sentiment", vMktx);   // informational bucket vote
            return new TierScore(getTierName(), getWeight(), signals, average, contribution);
        }

        // Commentary provided → CONTINUOUS, commentary-weighted blend (default 80/20).
        // The LLM commentary vote is ±1; Marketaux is taken at its raw continuous value (NOT bucketed),
        // so news can only ever lean against commentary in proportion to its strength — never nullify it,
        // and a sub-threshold reading is no longer amplified to a full ±1. Commentary is trusted most.
        int vLlm = voteCommentary(commentaryBias);
        BigDecimal commentaryWeight = props.getScoring().getTier4CommentaryWeight();
        BigDecimal newsWeight       = props.getScoring().getTier4NewsWeight();
        BigDecimal marketauxContinuous = sentiment != null ? clampToUnit(sentiment) : BigDecimal.ZERO;

        BigDecimal average = BigDecimal.valueOf(vLlm).multiply(commentaryWeight)
                .add(marketauxContinuous.multiply(newsWeight))
                .setScale(4, RoundingMode.HALF_UP);
        BigDecimal contribution = average.multiply(getWeight()).setScale(4, RoundingMode.HALF_UP);

        log.info("agent1.tier4 blend: commentary_vote={} ({} wt) + marketaux_continuous={} ({} wt) → tier_avg={}",
                vLlm, commentaryWeight, marketauxContinuous, newsWeight, average);

        // Record the component votes for audit/display. As in the no-commentary branch, these are the
        // informational bucket views; the tier average above is the continuous source of truth.
        Map<String, Integer> signals = new LinkedHashMap<>();
        signals.put("marketaux_sentiment", vMktx);
        signals.put("llm_commentary",      vLlm);

        return new TierScore(getTierName(), getWeight(), signals, average, contribution);
    }

    /** Clamp a value into [-1, 1]; Marketaux scores are already in range but guard against bad data. */
    private static BigDecimal clampToUnit(BigDecimal v) {
        if (v.compareTo(BigDecimal.ONE) > 0) return BigDecimal.ONE;
        if (v.compareTo(BigDecimal.ONE.negate()) < 0) return BigDecimal.ONE.negate();
        return v;
    }

    private static String vLabel(int v) {
        return v == 1 ? "+1 (BULLISH)" : v == -1 ? "-1 (BEARISH)" : "0 (NEUTRAL)";
    }

    // --- package-private vote methods ---

    int voteMarketaux(BigDecimal sentiment) {
        if (sentiment == null) return 0;
        if (sentiment.compareTo(props.getScoring().getMarketauxBullish()) > 0) return 1;
        if (sentiment.compareTo(props.getScoring().getMarketauxBearish()) < 0) return -1;
        return 0;
    }

    int voteCommentary(String bias) {
        if (bias == null) return 0;
        return switch (bias.trim().toLowerCase()) {
            case "bullish" -> 1;
            case "bearish" -> -1;
            default -> 0;
        };
    }

}
