package com.the3Cgrp.zupptrade.agent3.service;

import com.the3Cgrp.zupptrade.shared.enums.MomentumShift;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Integration — exercises {@link Agent1SignalReader}'s SQL and enum/numeric mapping against real
 * Postgres (V128 applied), the class-of-bug that unit tests can't catch (column types, varchar→enum).
 *
 * HOW TO RUN (needs the local DB with V128 applied):
 *   mvn test -pl agent3-monitor "-Dexcluded.test.groups=" -Dgroups=integration "-Dtest=Agent1SignalReaderIT"
 */
@Tag("integration")
@SpringBootTest
@ActiveProfiles("local")
class Agent1SignalReaderIT {

    @Autowired private Agent1SignalReader reader;
    @Autowired private JdbcTemplate jdbc;

    private final List<UUID> insertedSignalIds = new ArrayList<>();

    @AfterEach
    void cleanup() {
        for (UUID id : insertedSignalIds) {
            jdbc.update("DELETE FROM agent1_signals WHERE id = ?", id);
        }
        insertedSignalIds.clear();
    }

    @Test
    void latestForExpiry_returnsNewestActiveWithMomentumAndRv() {
        LocalDate expiry = LocalDate.now().plusDays(90);   // a bucket no live data uses
        // Older row (pre-turn) and a newer row (today's regime read) for the SAME expiry.
        insertSignal(expiry, LocalDateTime.now().minusDays(2), new BigDecimal("0.0500"),
                MomentumShift.NONE, null, "ACTIVE");
        insertSignal(expiry, LocalDateTime.now(), new BigDecimal("0.4000"),
                MomentumShift.SHIFT_UP, new BigDecimal("0.20000"), "ACTIVE");

        Optional<Agent1SignalReader.RegimeSignal> latest = reader.latestForExpiry(expiry);

        assertThat(latest).isPresent();
        assertThat(latest.get().momentumShift()).isEqualTo(MomentumShift.SHIFT_UP);
        assertThat(latest.get().realizedVol()).isEqualByComparingTo("0.20000");
        assertThat(latest.get().compositeScore()).isEqualByComparingTo("0.4000");
    }

    @Test
    void latestForExpiry_ignoresExpiredStatus() {
        LocalDate expiry = LocalDate.now().plusDays(91);
        insertSignal(expiry, LocalDateTime.now().minusDays(1), new BigDecimal("0.1000"),
                MomentumShift.SHIFT_DOWN, new BigDecimal("0.15000"), "ACTIVE");
        // A newer row, but EXPIRED — must be skipped by the status filter.
        insertSignal(expiry, LocalDateTime.now(), new BigDecimal("0.9000"),
                MomentumShift.SHIFT_UP, new BigDecimal("0.30000"), "EXPIRED");

        Optional<Agent1SignalReader.RegimeSignal> latest = reader.latestForExpiry(expiry);

        assertThat(latest).isPresent();
        assertThat(latest.get().momentumShift()).isEqualTo(MomentumShift.SHIFT_DOWN); // the ACTIVE one
    }

    @Test
    void entryComposite_returnsCompositeById() {
        LocalDate expiry = LocalDate.now().plusDays(92);
        UUID id = insertSignal(expiry, LocalDateTime.now(), new BigDecimal("0.0670"),
                MomentumShift.NONE, null, "ACTIVE");

        assertThat(reader.entryComposite(id)).contains(new BigDecimal("0.0670"));
        assertThat(reader.entryComposite(UUID.randomUUID())).isEmpty();
    }

    @Test
    void latestForExpiry_emptyWhenNoneForExpiry() {
        assertThat(reader.latestForExpiry(LocalDate.now().plusDays(93))).isEmpty();
    }

    private UUID insertSignal(LocalDate expiry, LocalDateTime timestamp, BigDecimal composite,
                              MomentumShift shift, BigDecimal rv, String status) {
        UUID id = UUID.randomUUID();
        jdbc.update(
                "INSERT INTO agent1_signals " +
                "(id, \"timestamp\", expiry_date, bias, strength, composite_score, confidence, " +
                " confidence_label, status, momentum_shift, realized_vol_5d_parkinson) " +
                "VALUES (?, ?, ?, 'NEUTRAL', 'WEAK', ?, 0.40, 'MEDIUM', ?, ?, ?)",
                id, timestamp, expiry, composite, status, shift.name(), rv);
        insertedSignalIds.add(id);
        return id;
    }
}
