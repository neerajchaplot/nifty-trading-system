package com.the3Cgrp.zupptrade.agent2.engine.futures;

import com.the3Cgrp.zupptrade.shared.enums.ArmReachability;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;

/**
 * Live, on-read overlay judging whether an arm's trade is still on at the current Nifty level.
 *
 * Rule (30-Dec-2026): an arm is MISSED only once the live level has already gone PAST ITS TARGET —
 * the move the trade was after has happened without it. Every other level is REACHABLE, because the
 * entry is a condition the market may still meet:
 * <ul>
 *   <li>price before the entry is simply "waiting" — e.g. a breakout long (stop H3, target H5) while
 *       Nifty is still inside the range below H3. The old stop↔target band test called that MISSED,
 *       which made both breakout arms unselectable on every range day;</li>
 *   <li>price beyond the stop is no reason either: a rotation plan is no longer cancelled by reaching
 *       its stop while waiting (it needs a fresh touch of its level).</li>
 * </ul>
 * Direction comes from the arm's geometry: target above the stop = long (missed above the target),
 * target below the stop = short (missed below the target). Pure, no Spring/DB/I-O.
 */
@Component
public class ArmReachabilityCalculator {

    /**
     * @param currentLevel live Nifty index level; null when the live level is unavailable
     * @return REACHABLE / MISSED, or null when the level (or the arm's levels) are unknown
     */
    public ArmReachability evaluate(BigDecimal currentLevel, BigDecimal stop, BigDecimal target) {
        if (currentLevel == null || stop == null || target == null) {
            return null;
        }
        boolean longArm = target.compareTo(stop) > 0;
        boolean pastTarget = longArm
                ? currentLevel.compareTo(target) > 0
                : currentLevel.compareTo(target) < 0;
        return pastTarget ? ArmReachability.MISSED : ArmReachability.REACHABLE;
    }
}
