package com.the3Cgrp.zupptrade.agent3.service;

import com.the3Cgrp.zupptrade.shared.enums.MomentumShift;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;

/**
 * Reads Agent 1 signal fields from the agent1_signals table via JdbcTemplate (Agent 3 has no JPA
 * entity for it). Used only by the 3:10 regime guard (SPEC_MOMENTUM_RVIV_REGIME_FEATURE Part C):
 *   - {@link #latestForExpiry} gives TODAY'S momentum read (NOT the trade's pre-turn entry signal),
 *   - {@link #entryComposite} gives the trade's entry composite for the C5 deviation flag.
 */
@Service
public class Agent1SignalReader {

    /** Today's / most-recent ACTIVE signal for an expiry — carries the current regime read. */
    private static final String SELECT_LATEST_FOR_EXPIRY =
            "SELECT momentum_shift, realized_vol_5d_parkinson, composite_score " +
            "FROM agent1_signals WHERE expiry_date = ? AND status = 'ACTIVE' " +
            "ORDER BY timestamp DESC LIMIT 1";

    private static final String SELECT_COMPOSITE_BY_ID =
            "SELECT composite_score FROM agent1_signals WHERE id = ?";

    private final JdbcTemplate jdbc;

    public Agent1SignalReader(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<RegimeSignal> latestForExpiry(LocalDate expiry) {
        if (expiry == null) return Optional.empty();
        try {
            return Optional.ofNullable(jdbc.queryForObject(SELECT_LATEST_FOR_EXPIRY, (rs, n) -> {
                String shift = rs.getString("momentum_shift");
                return new RegimeSignal(
                        shift != null ? MomentumShift.valueOf(shift) : MomentumShift.NONE,
                        rs.getBigDecimal("realized_vol_5d_parkinson"),
                        rs.getBigDecimal("composite_score"));
            }, expiry));
        } catch (EmptyResultDataAccessException e) {
            return Optional.empty();
        }
    }

    public Optional<BigDecimal> entryComposite(UUID agent1SignalId) {
        if (agent1SignalId == null) return Optional.empty();
        try {
            return Optional.ofNullable(
                    jdbc.queryForObject(SELECT_COMPOSITE_BY_ID, BigDecimal.class, agent1SignalId));
        } catch (EmptyResultDataAccessException e) {
            return Optional.empty();
        }
    }

    /** Current regime read for an expiry. realizedVol/compositeScore may be null on older rows. */
    public record RegimeSignal(MomentumShift momentumShift, BigDecimal realizedVol, BigDecimal compositeScore) {}
}
