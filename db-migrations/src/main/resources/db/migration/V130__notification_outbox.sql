-- ============================================================
-- V130 — Email trade alerts: transactional outbox (Dec 2026)
--
-- Every alert row in `notifications` now gets a matching `notification_outbox` row, written in the
-- SAME statement by AlertService. A relay in Agent 3 and Agent 5 claims due rows with
-- FOR UPDATE SKIP LOCKED (each row goes to exactly one relay), sends the email outside any DB
-- transaction, and records the outcome here. Nothing on the trading path ever talks to SMTP.
--
--   user_profiles.notify_email_enabled  per-user switch (default ON: users get mail about their own trades)
--   user_profiles.notify_email          optional override; else the login email (user_profiles.email)
--   notifications.dedupe_key            one-shot events (first T1 WATCH, once-per-hour exit failure, ...):
--                                       a second insert with the same key is ignored
-- ============================================================

ALTER TABLE user_profiles ADD COLUMN notify_email_enabled BOOLEAN NOT NULL DEFAULT TRUE;
ALTER TABLE user_profiles ADD COLUMN notify_email         VARCHAR(255);

ALTER TABLE notifications ADD COLUMN dedupe_key VARCHAR(150);
CREATE UNIQUE INDEX uq_notifications_dedupe ON notifications (dedupe_key) WHERE dedupe_key IS NOT NULL;

CREATE TABLE notification_outbox (
    id              UUID         PRIMARY KEY DEFAULT gen_random_uuid(),
    notification_id UUID         NOT NULL REFERENCES notifications(id),
    channel         VARCHAR(20)  NOT NULL,                       -- EMAIL
    status          VARCHAR(12)  NOT NULL DEFAULT 'PENDING'
                    CHECK (status IN ('PENDING', 'SENDING', 'SENT', 'FAILED', 'SKIPPED')),
    attempts        INT          NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    claimed_by      VARCHAR(100),                                -- relay instance, e.g. agent3-monitor@host
    claimed_until   TIMESTAMPTZ,                                 -- lease expiry; an expired claim is re-picked
    recipient       VARCHAR(500),                                -- audit: who it went to
    last_error      TEXT,
    sent_at         TIMESTAMPTZ,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    UNIQUE (notification_id, channel)
);

-- Due-row scan used by the relay claim.
CREATE INDEX idx_outbox_due ON notification_outbox (next_attempt_at)
    WHERE status IN ('PENDING', 'SENDING');
