package com.the3Cgrp.zupptrade.shared.enums;

/**
 * Whether a futures arm's entry is still catchable at the current Nifty level.
 * Computed live on read (never persisted): an arm is MISSED only once the live level has gone past
 * its target — the move ran without the trade (30-Dec-2026; before, leaving the stop↔target band
 * either way counted, which wrongly blocked breakout arms on every range day).
 */
public enum ArmReachability {
    REACHABLE,
    MISSED
}
