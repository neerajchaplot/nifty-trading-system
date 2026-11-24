package com.the3Cgrp.zupptrade.agent3.service;

import com.the3Cgrp.zupptrade.agent3.dto.EvaluationResponse;
import com.the3Cgrp.zupptrade.agent3.model.LiveMarketSnapshot;
import com.the3Cgrp.zupptrade.agent3.model.TradeMonitorData;
import com.the3Cgrp.zupptrade.shared.dto.MonitorConfigDto;
import com.the3Cgrp.zupptrade.shared.dto.MonitorThresholdsDto;
import com.the3Cgrp.zupptrade.shared.dto.TradeLegDto;
import com.the3Cgrp.zupptrade.shared.enums.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Integration — the full 3:10 regime guard through {@link MonitorEvaluationService#evaluate} against
 * real Postgres. A fixed 15:12 IST clock opens the guard window; an Iron Condor with a live CE short
 * meets a seeded SHIFT_UP signal, so the guard turns a mid-range HOLD into a REGIME_GUARD_EXIT, and
 * the composite gap raises the C5 deviation flag. Only agent1_signals are seeded (the in-memory
 * evaluate overload needs no trades row; monitoring_evaluations has no FK to trades).
 *
 * HOW TO RUN (needs the local DB with V128 applied):
 *   mvn test -pl agent3-monitor "-Dexcluded.test.groups=" -Dgroups=integration "-Dtest=MonitorEvaluationRegimeGuardIT"
 */
@Tag("integration")
@SpringBootTest
@ActiveProfiles("local")
@Import(MonitorEvaluationRegimeGuardIT.FixedClockConfig.class)
class MonitorEvaluationRegimeGuardIT {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    // 2026-11-24 is a Tuesday; 15:12 IST sits inside the 15:10–15:15 guard window.
    private static final ZonedDateTime FIXED = ZonedDateTime.of(2026, 11, 24, 15, 12, 0, 0, IST);

    @TestConfiguration
    static class FixedClockConfig {
        @Bean @Primary
        Clock fixedIstClock() {
            return Clock.fixed(FIXED.toInstant(), IST);
        }
    }

    @Autowired private MonitorEvaluationService evaluationService;
    @Autowired private JdbcTemplate jdbc;

    private final LocalDate expiry = FIXED.toLocalDate().plusDays(4);   // DTE = 4
    private UUID entrySignalId;
    private UUID todaySignalId;
    private UUID tradeId;

    @AfterEach
    void cleanup() {
        if (tradeId != null) jdbc.update("DELETE FROM monitoring_evaluations WHERE trade_id = ?", tradeId);
        if (entrySignalId != null) jdbc.update("DELETE FROM agent1_signals WHERE id = ?", entrySignalId);
        if (todaySignalId != null) jdbc.update("DELETE FROM agent1_signals WHERE id = ?", todaySignalId);
    }

    @Test
    void shiftUp_vsLiveCallShort_at310_exitsWithRegimeGuard_andFlagsDeviation() {
        // Entry signal (pre-turn, NONE, composite 0.05) + today's signal (SHIFT_UP, composite 0.40).
        entrySignalId = insertSignal(FIXED.toLocalDateTime().minusDays(3),
                new BigDecimal("0.0500"), MomentumShift.NONE, null);
        todaySignalId = insertSignal(FIXED.toLocalDateTime(),
                new BigDecimal("0.4000"), MomentumShift.SHIFT_UP, new BigDecimal("0.20000"));

        tradeId = UUID.randomUUID();
        MonitorConfigDto config = ironCondorConfig();
        TradeMonitorData trade = new TradeMonitorData(
                tradeId, UUID.randomUUID(), TradeStatus.ACTIVE,
                null, "{\"vix\":11,\"readjustmentEntry\":false}", "RG-IT-001",
                expiry, null, entrySignalId);

        // Mid-range spot (23500) between the shorts → the IC base decision is not an EXIT.
        LiveMarketSnapshot snapshot = new LiveMarketSnapshot(
                new BigDecimal("23500"), new BigDecimal("11"),
                new BigDecimal("20"), new BigDecimal("12"), new BigDecimal("0.11"),
                new BigDecimal("18"), new BigDecimal("10"));

        EvaluationResponse resp = evaluationService.evaluate(trade, config, snapshot);

        // SHIFT_UP against the live CE short → guard READJUST, downgraded to EXIT (Phase 1).
        assertThat(resp.action()).isEqualTo(MonitorAction.EXIT);
        assertThat(resp.thresholdHit()).isEqualTo(ThresholdHit.REGIME_GUARD_EXIT);
        assertThat(resp.reason()).contains("regime guard").contains("call");
        // |0.40 − 0.05| = 0.35 ≥ 0.25 → C5 deviation flag set.
        assertThat(resp.regimeDeviationFlag()).isTrue();
    }

    private UUID insertSignal(LocalDateTime timestamp, BigDecimal composite,
                              MomentumShift shift, BigDecimal rv) {
        UUID id = UUID.randomUUID();
        jdbc.update(
                "INSERT INTO agent1_signals " +
                "(id, \"timestamp\", expiry_date, bias, strength, composite_score, confidence, " +
                " confidence_label, status, momentum_shift, realized_vol_5d_parkinson) " +
                "VALUES (?, ?, ?, 'NEUTRAL', 'WEAK', ?, 0.40, 'MEDIUM', 'ACTIVE', ?, ?)",
                id, timestamp, expiry, composite, shift.name(), rv);
        return id;
    }

    private MonitorConfigDto ironCondorConfig() {
        TradeLegDto peShort = leg(OptionType.PE, 23000, LegAction.SELL);
        TradeLegDto peLong  = leg(OptionType.PE, 22900, LegAction.BUY);
        TradeLegDto ceShort = leg(OptionType.CE, 24000, LegAction.SELL);
        TradeLegDto ceLong  = leg(OptionType.CE, 24100, LegAction.BUY);
        MonitorThresholdsDto thresholds = MonitorThresholdsDto.ironCondorCredit(
                new BigDecimal("23150"), new BigDecimal("23075"), new BigDecimal("23000"),  // PE side
                new BigDecimal("23850"), new BigDecimal("23925"), new BigDecimal("24000"),  // CE side
                new BigDecimal("5000"), new BigDecimal("10000"),
                new BigDecimal("0.85"), new BigDecimal("0.85"));
        return MonitorConfigDto.ironCondor(tradeId, Strategy.IRON_CONDOR, SpreadDirection.CREDIT,
                peShort, peLong, ceShort, ceLong,
                new BigDecimal("40"), 1, 65, new BigDecimal("2600"), new BigDecimal("3900"),
                false, BigDecimal.ZERO, thresholds, expiry, 4);
    }

    private TradeLegDto leg(OptionType type, int strike, LegAction action) {
        return new TradeLegDto(type, strike, new BigDecimal("20"), action,
                new BigDecimal("0.15"), new BigDecimal("0.15"), "NSE_FO|" + type + strike);
    }
}
