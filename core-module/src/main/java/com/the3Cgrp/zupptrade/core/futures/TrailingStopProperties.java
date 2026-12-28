package com.the3Cgrp.zupptrade.core.futures;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.math.BigDecimal;

/**
 * Futures trailing-stop settings, bound from {@code zupptrade.futures.trailing.*}. Shared by Agent 3
 * (intraday stop moves + exit detection) and Agent 5 (the close replay) so both always apply the
 * same rule. All fractions are of the expected profit (|target − fill|).
 *
 * <pre>
 *   progress &lt; startFraction                 → original stop
 *   progress = startFraction                 → breakeven (fill)
 *   startFraction → fullLockFraction         → lock rises linearly 0 → capFraction
 *   progress ≥ fullLockFraction              → lock = capFraction, held until target/stop/square-off
 * </pre>
 * Defaults 0.50 / 0.75 / 0.50: breakeven halfway, +50% of the expected profit locked at 75% of the way.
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

    /** Fails fast on a nonsensical combination rather than trading on it. */
    public void validate() {
        if (startFraction == null || fullLockFraction == null || capFraction == null
                || startFraction.signum() <= 0
                || fullLockFraction.compareTo(startFraction) <= 0
                || fullLockFraction.compareTo(BigDecimal.ONE) >= 0
                || capFraction.signum() <= 0
                || capFraction.compareTo(BigDecimal.ONE) >= 0) {
            throw new IllegalArgumentException("zupptrade.futures.trailing needs 0 < start-fraction < "
                    + "full-lock-fraction < 1 and 0 < cap-fraction < 1, got start=" + startFraction
                    + " full-lock=" + fullLockFraction + " cap=" + capFraction);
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
}
