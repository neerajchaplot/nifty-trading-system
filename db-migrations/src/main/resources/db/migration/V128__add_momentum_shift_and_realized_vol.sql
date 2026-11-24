-- ============================================================
-- V128 — Momentum-shift + realized-vol on every Agent 1 signal
--        (SPEC_MOMENTUM_RVIV_REGIME_FEATURE §A3).
--
-- momentum_shift: directional trend-CHANGE read (SHIFT_UP|SHIFT_DOWN|NONE).
-- realized_vol_5d_parkinson: 5-day Parkinson realized vol, ANNUALIZED DECIMAL
--   (e.g. 0.09500 = 9.5%), same scale as Agent 2's ATM IV so iv/rv is meaningful.
--
-- Read by Agent 2 at entry (IV/RV sell gate + asymmetric condor) and by Agent 3's
-- 3:10 PM guard. ADX's existing confidence ×modifier role is unchanged.
-- ============================================================

ALTER TABLE agent1_signals
    ADD COLUMN momentum_shift             VARCHAR(12)   NOT NULL DEFAULT 'NONE',
    ADD COLUMN realized_vol_5d_parkinson  NUMERIC(8,5);
