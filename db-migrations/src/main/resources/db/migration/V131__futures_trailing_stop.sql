-- ============================================================
-- V131 — Futures trailing stop (Dec 2026)
--
-- The stop of a FILLED futures plan now moves with completed 5-min closes (core FuturesExitEngine):
--   progress < 50% of the expected profit  → original stop
--   progress = 50%                         → breakeven (fill price)
--   progress 50% → 75%                     → 2 pts of stop per pt of progress
--   progress ≥ 75%                         → capped at fill ± 50% of the expected profit
-- It never moves back. Agent 3 recomputes it every 5 min and records it here; Agent 5 writes the
-- final state when it books the close.
--
--   current_stop_price  the stop in force now (NULL until the first evaluation = original stop)
--   stop_phase          INITIAL / BREAKEVEN / TRAILING / LOCKED
--   best_close          best completed 5-min close since the fill (highest long / lowest short)
--   stop_moved_at       end time of the candle that last moved the stop
--
-- trade_future_stop_events is the audit trail: one row per stop move, keyed by the candle that
-- caused it, so re-running an evaluation can never duplicate a move.
-- ============================================================

ALTER TABLE trade_future_ledger
    ADD COLUMN current_stop_price DECIMAL(10,2),
    ADD COLUMN stop_phase         VARCHAR(12),
    ADD COLUMN best_close         DECIMAL(10,2),
    ADD COLUMN stop_moved_at      TIMESTAMPTZ;

CREATE TABLE trade_future_stop_events (
    id          UUID          PRIMARY KEY DEFAULT gen_random_uuid(),
    plan_id     UUID          NOT NULL REFERENCES trade_future_ledger(id) ON DELETE CASCADE,
    candle_at   TIMESTAMPTZ   NOT NULL,          -- end of the 5-min candle whose close moved the stop
    best_close  DECIMAL(10,2) NOT NULL,
    old_stop    DECIMAL(10,2) NOT NULL,
    new_stop    DECIMAL(10,2) NOT NULL,
    phase       VARCHAR(12)   NOT NULL,
    locked_pts  DECIMAL(10,2) NOT NULL,          -- profit the new stop locks in (0 at breakeven)
    created_at  TIMESTAMPTZ   NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_tfse_plan_candle UNIQUE (plan_id, candle_at)
);

CREATE INDEX idx_tfse_plan ON trade_future_stop_events (plan_id, candle_at);
