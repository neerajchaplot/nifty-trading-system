-- ============================================================
-- V129 — Futures entry realism (phantom-fill fix, Dec 2026)
--
-- Agent 3 now records the candle that actually confirmed the entry, and the stop shifted by
-- the entry slippage, so Agent 5 fills at a price that really traded and every trade risks
-- exactly the points it was sized for.
--
--   trigger_price        close of the 5-min candle that confirmed the entry (the realistic fill)
--   trigger_at           end time of that candle (= the moment of the fill)
--   effective_stop_price stop_price + (trigger_price − entry_price): same risk as planned
--
-- entry_price / stop_price stay as planned for audit. Arm time is the existing approved_at.
-- ============================================================

ALTER TABLE trade_future_ledger
    ADD COLUMN trigger_price        DECIMAL(10,2),
    ADD COLUMN trigger_at           TIMESTAMPTZ,
    ADD COLUMN effective_stop_price DECIMAL(10,2);
