package com.the3Cgrp.zupptrade.agent1.domain.entity;

import com.the3Cgrp.zupptrade.shared.enums.Bias;
import com.the3Cgrp.zupptrade.shared.enums.Confidence;
import com.the3Cgrp.zupptrade.shared.enums.SignalSource;
import com.the3Cgrp.zupptrade.shared.enums.Strength;
import com.the3Cgrp.zupptrade.shared.enums.VixRegime;
import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

@Entity
@Table(name = "agent1_signals")
public class Agent1SignalEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(nullable = false)
    private LocalDateTime timestamp;

    @Column(name = "expiry_date", nullable = false)
    private LocalDate expiryDate;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 10)
    private Bias bias;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 10)
    private Strength strength;

    @Column(name = "composite_score", nullable = false, precision = 6, scale = 4)
    private BigDecimal compositeScore;

    /** Numeric confidence 0–1, stored in `confidence` column. */
    @Column(name = "confidence", nullable = false, precision = 4, scale = 2)
    private BigDecimal confidenceScore;

    /** Enum label stored in `confidence_label` column — read by Agent 2 StrategySelector. */
    @Enumerated(EnumType.STRING)
    @Column(name = "confidence_label", nullable = false, length = 10)
    private Confidence confidence;

    /** Nifty 50 spot at scoring time — promoted from raw_inputs to a queryable column (V108). */
    @Column(name = "spot", precision = 10, scale = 2)
    private BigDecimal spot;

    @Column(name = "vix_level", precision = 6, scale = 2)
    private BigDecimal vixLevel;

    @Enumerated(EnumType.STRING)
    @Column(name = "vix_regime", length = 10)
    private VixRegime vixRegime;

    @Column(name = "vix_direction", length = 10)
    private String vixDirection;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "score_breakdown", columnDefinition = "jsonb")
    private String scoreBreakdown;

    @Column(name = "commentary_divergence", nullable = false)
    private Boolean commentaryDivergence = false;

    // Momentum-shift + realized vol (SPEC_MOMENTUM_RVIV_REGIME_FEATURE §A3).
    @Enumerated(EnumType.STRING)
    @Column(name = "momentum_shift", nullable = false, length = 12)
    private com.the3Cgrp.zupptrade.shared.enums.MomentumShift momentumShift =
            com.the3Cgrp.zupptrade.shared.enums.MomentumShift.NONE;

    @Column(name = "realized_vol_5d_parkinson", precision = 8, scale = 5)
    private BigDecimal realizedVol5dParkinson;

    /** Plain-English "why" for this signal (deterministic; shown behind the UI help icon). */
    @Column(name = "explanation", columnDefinition = "text")
    private String explanation;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "key_levels", columnDefinition = "jsonb")
    private String keyLevels;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "raw_inputs", columnDefinition = "jsonb")
    private String rawInputs;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "data_gaps", columnDefinition = "jsonb")
    private String dataGaps;

    @Column(nullable = false, length = 10)
    private String status = "ACTIVE";

    /** UI channel this signal was generated for — TRADING (per-user) vs FUTURES (global/shared). */
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 10)
    private SignalSource source = SignalSource.TRADING;

    /** Owner of this signal (multi-user Phase 5). Null for scheduled/house runs with no acting user. */
    @Column(name = "user_profile_id")
    private UUID userProfileId;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt = LocalDateTime.now(ZoneOffset.UTC);

    public UUID getId() { return id; }
    public LocalDateTime getTimestamp() { return timestamp; }
    public void setTimestamp(LocalDateTime v) { this.timestamp = v; }
    public LocalDate getExpiryDate() { return expiryDate; }
    public void setExpiryDate(LocalDate v) { this.expiryDate = v; }
    public Bias getBias() { return bias; }
    public void setBias(Bias v) { this.bias = v; }
    public Strength getStrength() { return strength; }
    public void setStrength(Strength v) { this.strength = v; }
    public BigDecimal getCompositeScore() { return compositeScore; }
    public void setCompositeScore(BigDecimal v) { this.compositeScore = v; }
    public BigDecimal getConfidenceScore() { return confidenceScore; }
    public void setConfidenceScore(BigDecimal v) { this.confidenceScore = v; }
    public Confidence getConfidence() { return confidence; }
    public void setConfidence(Confidence v) { this.confidence = v; }
    public BigDecimal getSpot() { return spot; }
    public void setSpot(BigDecimal v) { this.spot = v; }
    public BigDecimal getVixLevel() { return vixLevel; }
    public void setVixLevel(BigDecimal v) { this.vixLevel = v; }
    public VixRegime getVixRegime() { return vixRegime; }
    public void setVixRegime(VixRegime v) { this.vixRegime = v; }
    public String getVixDirection() { return vixDirection; }
    public void setVixDirection(String v) { this.vixDirection = v; }
    public String getScoreBreakdown() { return scoreBreakdown; }
    public void setScoreBreakdown(String v) { this.scoreBreakdown = v; }
    public Boolean getCommentaryDivergence() { return commentaryDivergence; }
    public void setCommentaryDivergence(Boolean v) { this.commentaryDivergence = v; }
    public com.the3Cgrp.zupptrade.shared.enums.MomentumShift getMomentumShift() { return momentumShift; }
    public void setMomentumShift(com.the3Cgrp.zupptrade.shared.enums.MomentumShift v) { this.momentumShift = v; }
    public BigDecimal getRealizedVol5dParkinson() { return realizedVol5dParkinson; }
    public void setRealizedVol5dParkinson(BigDecimal v) { this.realizedVol5dParkinson = v; }
    public String getExplanation() { return explanation; }
    public void setExplanation(String v) { this.explanation = v; }
    public String getKeyLevels() { return keyLevels; }
    public void setKeyLevels(String v) { this.keyLevels = v; }
    public String getRawInputs() { return rawInputs; }
    public void setRawInputs(String v) { this.rawInputs = v; }
    public String getDataGaps() { return dataGaps; }
    public void setDataGaps(String v) { this.dataGaps = v; }
    public String getStatus() { return status; }
    public void setStatus(String v) { this.status = v; }
    public SignalSource getSource() { return source; }
    public void setSource(SignalSource v) { this.source = v; }
    public UUID getUserProfileId() { return userProfileId; }
    public void setUserProfileId(UUID v) { this.userProfileId = v; }
    public LocalDateTime getCreatedAt() { return createdAt; }
}
