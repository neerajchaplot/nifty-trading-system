package com.the3Cgrp.zupptrade.shared.enums;

/**
 * Directional trend-CHANGE read emitted by Agent 1 (SPEC_MOMENTUM_RVIV_REGIME_FEATURE §A1).
 *
 * Fires when a trend is being BORN or turning — NOT when a trend merely persists — hence a "shift"
 * detector. Consumed by Agent 2 at entry (neutralize a contrary directional credit; shape an
 * asymmetric condor) and by Agent 3's 3:10 PM guard (exit a held wing the regime has turned against).
 *
 *   SHIFT_UP   — up-trend being born/turning: threatens a short CALL wing
 *   SHIFT_DOWN — down-trend being born/turning: threatens a short PUT wing
 *   NONE       — no qualifying shift
 */
public enum MomentumShift {
    SHIFT_UP,
    SHIFT_DOWN,
    NONE
}
