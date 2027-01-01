package com.the3Cgrp.zupptrade.core.futures;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.math.BigDecimal;

/**
 * Futures trailing-stop settings, bound from {@code zupptrade.futures.trailing.*}. Shared by Agent 3
 * (intraday stop moves + exit detection) and Agent 5 (the close replay) so both always apply the
 * same rule. The fractions are of the expected profit (|target − fill|), except
 * {@code breakevenRiskFraction}, which is of the risk (R = |fill − stop|).
 *
 * <pre>
 *   gain &lt; min(startFraction × reward, breakevenRiskFraction × R)   → original stop
 *   gain ≥ either of the two                → breakeven (fill)  — whichever comes first
 *   progress = startFraction                 → still breakeven (trailing starts here)
 *   startFraction → fullLockFraction         → lock rises linearly 0 → capFraction
 *   progress ≥ fullLockFraction              → lock = capFraction, held until target/stop/square-off
 * </pre>
 * Defaults 0.50 / 0.75 / 0.50 / 0.50: breakeven at half the risk or halfway to the target (whichever
 * first), +50% of the expected profit locked at 75% of the way.
 * The risk trigger (31-Dec-2026, owner-approved "option B"): on a wide day the target can sit far
 * beyond any realistic move (FUT-20261231-001: 270-pt target, best close +75, squared off at a loss),
 * so breakeven also fires once a close is half the risk in profit.
 */
@ConfigurationProperties(prefix = "zupptrade.futures.trailing")
public class TrailingStopProperties {

    /** Off = the original stop for the whole trade (the pre-trailing behaviour). */
    private boolean enabled = true;
    /** Progress (of expected profit) at which the stop moves to breakeven. */
    private BigDecimal startFraction = new BigDecimal("0.50");
    /** Progress at which the lock reaches the cap. Must be &gt; startFraction and &lt; 1. */
    private BigDecimal fullLockFraction = new BigDecimal("0.75");
    /** Maximum profit locked by the stop, as a fraction of the expected profit. 0 &lt; cap &lt; 1. */
    private BigDecimal capFraction = new BigDecimal("0.50");
    /**
     * Breakeven also fires once a close is this fraction of the risk (R) in profit. 0 = off (reward
     * trigger only, the pre-31-Dec behaviour). 0 ≤ value ≤ 1.
     */
    private BigDecimal breakevenRiskFraction = new BigDecimal("0.50");

    /** Fails fast on a nonsensical combination rather than trading on it. */
    public void validate() {
        if (startFraction == null || fullLockFraction == null || capFraction == null
                || startFraction.signum() <= 0
                || fullLockFraction.compareTo(startFraction) <= 0
                || fullLockFraction.compareTo(BigDecimal.ONE) >= 0
                || capFraction.signum() <= 0
                || capFraction.compareTo(BigDecimal.ONE) >= 0
                || breakevenRiskFraction == null
                || breakevenRiskFraction.signum() < 0
                || breakevenRiskFraction.compareTo(BigDecimal.ONE) > 0) {
            throw new IllegalArgumentException("zupptrade.futures.trailing needs 0 < start-fraction < "
                    + "full-lock-fraction < 1, 0 < cap-fraction < 1 and 0 <= breakeven-risk-fraction <= 1, got start="
                    + startFraction + " full-lock=" + fullLockFraction + " cap=" + capFraction
                    + " breakeven-risk=" + breakevenRiskFraction);
        }
    }

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public BigDecimal getStartFraction() { return startFraction; }
    public void setStartFraction(BigDecimal v) { this.startFraction = v; }
    public BigDecimal getFullLockFraction() { return fullLockFraction; }
    public void setFullLockFraction(BigDecimal v) { this.fullLockFraction = v; }
    public BigDecimal getCapFraction() { return capFraction; }
    public void setCapFraction(BigDecimal v) { this.capFraction = v; }
    public BigDecimal getBreakevenRiskFraction() { return breakevenRiskFraction; }
    public void setBreakevenRiskFraction(BigDecimal v) { this.breakevenRiskFraction = v; }
}
