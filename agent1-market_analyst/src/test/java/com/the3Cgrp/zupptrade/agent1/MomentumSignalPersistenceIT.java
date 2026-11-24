package com.the3Cgrp.zupptrade.agent1;

import com.the3Cgrp.zupptrade.agent1.domain.entity.Agent1SignalEntity;
import com.the3Cgrp.zupptrade.agent1.repository.Agent1SignalRepository;
import com.the3Cgrp.zupptrade.shared.enums.Bias;
import com.the3Cgrp.zupptrade.shared.enums.Confidence;
import com.the3Cgrp.zupptrade.shared.enums.MomentumShift;
import com.the3Cgrp.zupptrade.shared.enums.Strength;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Integration — round-trips the new momentum columns through Postgres (V128), proving the entity
 * mapping and column types match (the futures run_phase mismatch class of bug).
 *
 * HOW TO RUN (needs the local DB with V128 applied + Upstox token for context boot):
 *   mvn test -pl agent1-market_analyst "-Dgroups=integration" "-Dtest=MomentumSignalPersistenceIT"
 */
@Tag("integration")
@SpringBootTest
@ActiveProfiles("local")
class MomentumSignalPersistenceIT {

    @Autowired
    private Agent1SignalRepository repository;

    @Test
    void momentumShiftAndRealizedVolPersistAndReadBack() {
        Agent1SignalEntity e = new Agent1SignalEntity();
        e.setTimestamp(LocalDateTime.now());
        e.setExpiryDate(LocalDate.now().plusDays(7));
        e.setBias(Bias.NEUTRAL);
        e.setStrength(Strength.WEAK);
        e.setCompositeScore(new BigDecimal("0.0100"));
        e.setConfidenceScore(new BigDecimal("0.40"));
        e.setConfidence(Confidence.MEDIUM);
        e.setCommentaryDivergence(false);
        e.setStatus("ACTIVE");
        e.setMomentumShift(MomentumShift.SHIFT_DOWN);
        e.setRealizedVol5dParkinson(new BigDecimal("0.14230"));

        UUID id = repository.saveAndFlush(e).getId();

        Agent1SignalEntity read = repository.findById(id).orElseThrow();
        assertThat(read.getMomentumShift()).isEqualTo(MomentumShift.SHIFT_DOWN);
        assertThat(read.getRealizedVol5dParkinson()).isEqualByComparingTo("0.14230");

        repository.delete(read);
    }
}
