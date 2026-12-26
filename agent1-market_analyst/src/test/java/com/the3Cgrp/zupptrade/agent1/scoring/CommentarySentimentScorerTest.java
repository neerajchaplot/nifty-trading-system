package com.the3Cgrp.zupptrade.agent1.scoring;

import com.the3Cgrp.zupptrade.agent1.config.TradingProperties;
import com.the3Cgrp.zupptrade.agent1.domain.model.MarketInputs;
import com.the3Cgrp.zupptrade.agent1.domain.model.TierScore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

class CommentarySentimentScorerTest {

    private CommentarySentimentScorer scorer;

    @BeforeEach
    void setUp() {
        scorer = new CommentarySentimentScorer(new TradingProperties());
    }

    // --- voteMarketaux (bullish > 0.30, bearish < -0.30) ---

    @Test
    void sentimentAbove030_returnsBullish() {
        assertThat(scorer.voteMarketaux(bd("0.31"))).isEqualTo(1);
        assertThat(scorer.voteMarketaux(bd("0.80"))).isEqualTo(1);
    }

    @Test
    void sentimentBelow030Negative_returnsBearish() {
        assertThat(scorer.voteMarketaux(bd("-0.31"))).isEqualTo(-1);
        assertThat(scorer.voteMarketaux(bd("-0.335"))).isEqualTo(-1);  // backtest scenario
    }

    @Test
    void sentimentInRange_returnsNeutral() {
        assertThat(scorer.voteMarketaux(bd("0.30"))).isEqualTo(0);
        assertThat(scorer.voteMarketaux(bd("0.00"))).isEqualTo(0);
        assertThat(scorer.voteMarketaux(bd("-0.30"))).isEqualTo(0);
        assertThat(scorer.voteMarketaux(bd("0.15"))).isEqualTo(0);
    }

    @Test
    void sentimentNull_returnsNeutral() {
        assertThat(scorer.voteMarketaux(null)).isEqualTo(0);
    }

    // --- voteCommentary ---

    @Test
    void bullishCommentary_returnsBullish() {
        assertThat(scorer.voteCommentary("bullish")).isEqualTo(1);
        assertThat(scorer.voteCommentary("BULLISH")).isEqualTo(1);
        assertThat(scorer.voteCommentary("  Bullish  ")).isEqualTo(1);
    }

    @Test
    void bearishCommentary_returnsBearish() {
        assertThat(scorer.voteCommentary("bearish")).isEqualTo(-1);
        assertThat(scorer.voteCommentary("BEARISH")).isEqualTo(-1);
    }

    @Test
    void neutralOrUnknownCommentary_returnsNeutral() {
        assertThat(scorer.voteCommentary("neutral")).isEqualTo(0);
        assertThat(scorer.voteCommentary("range-bound")).isEqualTo(0);
        assertThat(scorer.voteCommentary("mixed")).isEqualTo(0);
    }

    @Test
    void nullCommentary_returnsNeutral() {
        assertThat(scorer.voteCommentary(null)).isEqualTo(0);
    }

    // --- calculate(): Tier-4 average blending (default 80/20 commentary/news, continuous) ---

    @Test
    void noCommentary_usesRawMarketauxAtFaceValue() {
        // Branch A unchanged: Marketaux alone, continuous.
        TierScore s = scorer.calculate(inputs(bd("0.1856"), null));
        assertThat(s.average()).isEqualByComparingTo(bd("0.1856"));
    }

    @Test
    void bullishCommentaryWithMildPositiveNews_isCommentaryDominated() {
        // 0.80*(+1) + 0.20*(+0.1856) = 0.8371 — the real 2026-11-24 case.
        TierScore s = scorer.calculate(inputs(bd("0.1856"), "BULLISH"));
        assertThat(s.average()).isEqualByComparingTo(bd("0.8371"));
    }

    @Test
    void bullishCommentaryWithStrongOpposingNews_commentaryStillSurvives() {
        // 0.80*(+1) + 0.20*(-0.80) = 0.64 — news leans against but cannot nullify commentary.
        TierScore s = scorer.calculate(inputs(bd("-0.80"), "BULLISH"));
        assertThat(s.average()).isEqualByComparingTo(bd("0.6400"));
    }

    @Test
    void commentaryWithNoNews_usesCommentaryWeightOnly() {
        // 0.80*(+1) + 0.20*(0) = 0.80 — null Marketaux contributes nothing.
        TierScore s = scorer.calculate(inputs(null, "BULLISH"));
        assertThat(s.average()).isEqualByComparingTo(bd("0.8000"));
    }

    private MarketInputs inputs(BigDecimal marketaux, String commentaryBias) {
        return MarketInputs.builder()
                .marketauxSentiment(marketaux)
                .commentaryBias(commentaryBias)
                .build();
    }

    private BigDecimal bd(String val) {
        return new BigDecimal(val);
    }
}
