package com.the3Cgrp.zupptrade.agent2.engine.layer3;

import com.the3Cgrp.zupptrade.agent2.client.model.OptionChainData;
import com.the3Cgrp.zupptrade.agent2.client.model.StrikeData;
import com.the3Cgrp.zupptrade.agent2.config.TradingConfig;
import com.the3Cgrp.zupptrade.agent2.domain.entity.UserProfileEntity;
import com.the3Cgrp.zupptrade.agent2.engine.RecommendationContext;
import com.the3Cgrp.zupptrade.shared.enums.OptionType;
import com.the3Cgrp.zupptrade.shared.enums.Strategy;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Closes the E3 loop end-to-end through the REAL {@link StrikeSelector}: proves the per-wing
 * boundaries the AsymmetricCondorShaper writes actually move the chosen CE short strike further
 * from spot on a SHIFT_UP, while the PE wing is untouched (SPEC_MOMENTUM_RVIV_REGIME_FEATURE §B3).
 *
 * Symmetric vs widened is run on the SAME dense chain so only the boundary differs.
 */
class StrikeSelectorAsymmetricTest {

    private static final BigDecimal SPOT = new BigDecimal("24000");
    private static final BigDecimal BASE = new BigDecimal("483.00");   // ~1.2 SD symmetric boundary
    private static final BigDecimal RANGE_SHIFT = new BigDecimal("130.00");

    private final StrikeSelector strikeSelector = new StrikeSelector(new TradingConfig());

    @Test
    void shiftUp_wideCallBoundary_pushesCeShortOut_peShortUnchanged() {
        // Symmetric condor (NONE): both wings at BASE.
        RecommendationContext symmetric = condorCtx(BASE, BASE);
        strikeSelector.execute(symmetric);
        int symCeShort = symmetric.getShortLeg2().strike();   // CE short
        int symPeShort = symmetric.getShortLeg().strike();    // PE short

        // Asymmetric (SHIFT_UP): call wing widened by RangeShift, put wing unchanged.
        RecommendationContext widened = condorCtx(BASE.add(RANGE_SHIFT), BASE);
        strikeSelector.execute(widened);
        int wideCeShort = widened.getShortLeg2().strike();
        int widePeShort = widened.getShortLeg().strike();

        assertThat(wideCeShort)
                .as("SHIFT_UP must push the CE short strike further above spot")
                .isGreaterThan(symCeShort);
        assertThat(widePeShort)
                .as("PE wing is untouched on a SHIFT_UP")
                .isEqualTo(symPeShort);

        // Sanity: the widened CE short clears spot + widened boundary (24000 + 613 = 24613 → 24650).
        assertThat(wideCeShort).isGreaterThanOrEqualTo(24650);
        assertThat(symCeShort).isGreaterThanOrEqualTo(24500);
    }

    /** Falls back to the symmetric base boundary when the wings were never seeded (defensive path). */
    @Test
    void nullWingBoundaries_fallBackToSymmetricBase() {
        RecommendationContext ctx = condorCtx(null, null);
        ctx.setOneFourSdBoundary(BASE);
        strikeSelector.execute(ctx);

        assertThat(ctx.getShortLeg()).isNotNull();   // PE short
        assertThat(ctx.getShortLeg2()).isNotNull();  // CE short
    }

    private RecommendationContext condorCtx(BigDecimal callBoundary, BigDecimal putBoundary) {
        RecommendationContext ctx = new RecommendationContext();
        ctx.setStrategy(Strategy.IRON_CONDOR);
        ctx.setSpot(SPOT);
        ctx.setDte(3);                 // ≤ 4 → spreadWidthMin (50)
        ctx.setOneFourSdBoundary(BASE);
        ctx.setCallBoundary(callBoundary);
        ctx.setPutBoundary(putBoundary);
        ctx.setUserProfile(profile());
        ctx.setOptionChainData(denseChain());
        return ctx;
    }

    private UserProfileEntity profile() {
        UserProfileEntity p = new UserProfileEntity();
        p.setCapital(new BigDecimal("500000"));
        p.setSpreadWidthMin(50);
        p.setSpreadWidthMax(100);
        return p;
    }

    /** CE 24050..25200 and PE 22800..23950, all step 50, every OTM leg delta 0.15 (≤ 0.20 filter). */
    private OptionChainData denseChain() {
        List<StrikeData> calls = new ArrayList<>();
        for (int k = 24050; k <= 25200; k += 50) {
            calls.add(strike(k, OptionType.CE, new BigDecimal("0.15")));
        }
        List<StrikeData> puts = new ArrayList<>();
        for (int k = 23950; k >= 22800; k -= 50) {
            puts.add(strike(k, OptionType.PE, new BigDecimal("-0.15")));
        }
        return new OptionChainData(SPOT, LocalDate.now().plusDays(3), calls, puts,
                24000, new BigDecimal("150"), new BigDecimal("148"));
    }

    private StrikeData strike(int k, OptionType type, BigDecimal delta) {
        BigDecimal ltp = new BigDecimal("20");
        return new StrikeData(k, type, ltp, new BigDecimal("0.17"), delta, new BigDecimal("0.15"),
                BigDecimal.valueOf(1000), ltp.subtract(BigDecimal.ONE), ltp.add(BigDecimal.ONE),
                "NFO_OPT|NIFTY|" + k + "|" + type);
    }
}
