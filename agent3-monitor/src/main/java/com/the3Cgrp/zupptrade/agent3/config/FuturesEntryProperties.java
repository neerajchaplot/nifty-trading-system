package com.the3Cgrp.zupptrade.agent3.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.math.BigDecimal;
import java.time.LocalTime;

/**
 * Futures entry-watcher settings (spec §3). Bound from {@code agent3.futures.*}. All calibratable.
 */
@ConfigurationProperties(prefix = "agent3.futures")
public class FuturesEntryProperties {

    /** Master switch for the futures entry scheduler. */
    private boolean enabled = true;

    /** Candle interval to evaluate closes on. */
    private int candleIntervalMinutes = 5;

    /** Rotation arms: consecutive closes back inside the level, after touching it, to confirm (spec: 2). */
    private int rotationRequiredCloses = 2;

    /** Breakout/breakdown arms: consecutive closes beyond the buffered trigger to confirm. */
    private int breakoutRequiredCloses = 1;

    /**
     * Entry zone width as a fraction of the band gap (H4−H3 or L3−L4). The confirming close must lie
     * within this distance of the planned entry; further out is "too late" (no chase) and the plan
     * keeps watching for a close back inside. 0.5 keeps the slippage-shifted stop at or below the
     * H3–H4 (or L3–L4) midpoint, clear of a normal retest of the broken level.
     */
    private BigDecimal entryZoneGapFraction = new BigDecimal("0.5");

    /**
     * Slack on every confirming close, as a fraction of the band gap. Upside arms (buy the dip,
     * breakout) count a close above level − tolerance; downside arms (sell the rise, breakdown) a
     * close below level + tolerance. 0 = closes must clear the level exactly. Must be 0 ≤ x &lt; 0.5
     * (the entry-zone half width), else a "confirmation" could sit further from the level than the zone.
     */
    private BigDecimal closeToleranceGapFraction = new BigDecimal("0.10");

    /**
     * Last entry check. A candle that completes at or before this time can still confirm an entry
     * (so the 14:45 check itself may enter); plans still unconfirmed after it EXPIRE. Intraday
     * positions are squared off before the close, so late entries have little room to work.
     */
    private LocalTime cutoffTime = LocalTime.of(14, 45);

    /**
     * The exit watcher stops after this time: the last 5-min candle (15:25) completes at 15:30, and the
     * 15:45 EOD settlement squares off anything still open.
     */
    private LocalTime exitWatchEndTime = LocalTime.of(15, 31);
    /** IST — the container runs UTC but the trading window is Asia/Kolkata. */
    private String zone = "Asia/Kolkata";

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public int getCandleIntervalMinutes() { return candleIntervalMinutes; }
    public void setCandleIntervalMinutes(int v) { this.candleIntervalMinutes = v; }
    public int getRotationRequiredCloses() { return rotationRequiredCloses; }
    public void setRotationRequiredCloses(int v) { this.rotationRequiredCloses = v; }
    public int getBreakoutRequiredCloses() { return breakoutRequiredCloses; }
    public void setBreakoutRequiredCloses(int v) { this.breakoutRequiredCloses = v; }
    public BigDecimal getEntryZoneGapFraction() { return entryZoneGapFraction; }
    public void setEntryZoneGapFraction(BigDecimal v) { this.entryZoneGapFraction = v; }
    public BigDecimal getCloseToleranceGapFraction() { return closeToleranceGapFraction; }
    public void setCloseToleranceGapFraction(BigDecimal v) {
        if (v == null || v.signum() < 0 || v.compareTo(new BigDecimal("0.5")) >= 0) {
            throw new IllegalArgumentException(
                    "agent3.futures.close-tolerance-gap-fraction must be >= 0 and < 0.5, got " + v);
        }
        this.closeToleranceGapFraction = v;
    }
    public LocalTime getCutoffTime() { return cutoffTime; }
    public void setCutoffTime(LocalTime cutoffTime) { this.cutoffTime = cutoffTime; }
    public LocalTime getExitWatchEndTime() { return exitWatchEndTime; }
    public void setExitWatchEndTime(LocalTime v) { this.exitWatchEndTime = v; }
    public String getZone() { return zone; }
    public void setZone(String zone) { this.zone = zone; }
}
