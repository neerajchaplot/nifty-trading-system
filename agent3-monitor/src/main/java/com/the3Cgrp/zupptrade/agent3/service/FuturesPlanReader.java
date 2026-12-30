package com.the3Cgrp.zupptrade.agent3.service;

import com.the3Cgrp.zupptrade.core.futures.FuturesExitEngine.StopMove;
import com.the3Cgrp.zupptrade.core.futures.FuturesExitEngine.TrailState;
import com.the3Cgrp.zupptrade.shared.enums.FuturePlanStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Reads/updates {@code trade_future_ledger} via JdbcTemplate — Agent 3 does not own the table
 * (Agent 2 does), mirroring {@link TradeMonitorReader}'s no-JPA approach for the trades table.
 *
 * Only watchable rows (ARMED / BREAK_DETECTED) for today are returned; CONFIRMED/FILLED and the
 * terminal states drop out of the entry loop automatically, so a fired plan is never re-fired.
 */
@Service
public class FuturesPlanReader {

    /** Columns the entry FSM needs: planned levels, arm time (approved_at) and the Camarilla band. */
    private static final String COLUMNS = """
            SELECT id, plan_code, primary_arm, entry_price, stop_price, status, approved_at,
                   (camarilla->>'h3')::numeric AS h3, (camarilla->>'h4')::numeric AS h4,
                   (camarilla->>'l3')::numeric AS l3, (camarilla->>'l4')::numeric AS l4
            FROM trade_future_ledger
            """;

    private static final String SELECT_WATCHABLE = COLUMNS + """
            WHERE trade_date = CURRENT_DATE
              AND status IN ('ARMED', 'BREAK_DETECTED')
              AND primary_arm IS NOT NULL
              AND entry_price IS NOT NULL
            """;

    private static final String SELECT_FILLED_TODAY = COLUMNS + """
            WHERE trade_date = CURRENT_DATE AND status = 'FILLED'
            """;

    private static final RowMapper<FuturesPlanRow> ROW_MAPPER = (rs, n) -> new FuturesPlanRow(
            rs.getObject("id", UUID.class),
            rs.getString("plan_code"),
            rs.getString("primary_arm"),
            rs.getBigDecimal("entry_price"),
            rs.getBigDecimal("stop_price"),
            FuturePlanStatus.valueOf(rs.getString("status")),
            rs.getObject("approved_at", OffsetDateTime.class),
            rs.getBigDecimal("h3"),
            rs.getBigDecimal("h4"),
            rs.getBigDecimal("l3"),
            rs.getBigDecimal("l4"));

    private final JdbcTemplate jdbc;

    public FuturesPlanReader(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<FuturesPlanRow> findWatchable() {
        return jdbc.query(SELECT_WATCHABLE, ROW_MAPPER);
    }

    /** EOD close scope: today's live (FILLED) plans awaiting realized-P&L settlement. */
    public List<FuturesPlanRow> findFilledToday() {
        return jdbc.query(SELECT_FILLED_TODAY, ROW_MAPPER);
    }

    /**
     * Exit-watch scope: today's FILLED plans with what the exit rule needs — the fill, the target,
     * the starting stop (slippage-shifted when recorded) and the trailing state recorded so far.
     */
    private static final String SELECT_OPEN_POSITIONS = """
            SELECT t.id, t.plan_code, t.primary_arm, t.fill_price, t.activated_at, t.target_price,
                   COALESCE(t.effective_stop_price, t.stop_price) AS initial_stop,
                   t.current_stop_price, t.best_close, t.stop_moved_at, up.account_mode
            FROM trade_future_ledger t JOIN user_profiles up ON up.id = t.user_profile_id
            WHERE t.trade_date = CURRENT_DATE AND t.status = 'FILLED'
            """;

    public List<OpenPositionRow> findOpenPositions() {
        return jdbc.query(SELECT_OPEN_POSITIONS, (rs, n) -> new OpenPositionRow(
                rs.getObject("id", UUID.class),
                rs.getString("plan_code"),
                rs.getString("primary_arm"),
                rs.getBigDecimal("fill_price"),
                rs.getObject("activated_at", OffsetDateTime.class),
                rs.getBigDecimal("target_price"),
                rs.getBigDecimal("initial_stop"),
                rs.getBigDecimal("current_stop_price"),
                rs.getBigDecimal("best_close"),
                rs.getObject("stop_moved_at", OffsetDateTime.class),
                rs.getString("account_mode")));
    }

    /**
     * Records the trailing state and the new stop moves in one transaction. Guarded to FILLED so a
     * position Agent 5 has just closed is never rewritten; the (plan, candle) key makes re-recording
     * a move a no-op.
     */
    @Transactional
    public void saveTrail(UUID id, TrailState trail, List<StopMove> newMoves) {
        jdbc.update("""
                UPDATE trade_future_ledger
                SET current_stop_price = ?, stop_phase = ?, best_close = ?, stop_moved_at = ?, updated_at = NOW()
                WHERE id = ? AND status = 'FILLED'
                """, trail.stop(), trail.phase().name(), trail.bestClose(), trail.movedAt(), id);
        for (StopMove m : newMoves) {
            jdbc.update("""
                    INSERT INTO trade_future_stop_events
                        (plan_id, candle_at, best_close, old_stop, new_stop, phase, locked_pts)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (plan_id, candle_at) DO NOTHING
                    """, id, m.at(), m.bestClose(), m.oldStop(), m.newStop(), m.phase().name(), m.lockedPoints());
        }
    }

    /** Advance coarse status (e.g. ARMED → BREAK_DETECTED, → INVALIDATED, → EXPIRED). */
    public void updateStatus(UUID id, FuturePlanStatus status) {
        jdbc.update("UPDATE trade_future_ledger SET status = ?, updated_at = NOW() WHERE id = ?",
                status.name(), id);
    }

    /**
     * A plan that ended without entering (INVALIDATED / EXPIRED): records the status AND why, in
     * {@code close_reason} (capped at the column's 100 chars), so the monitor can keep showing it
     * with its reason instead of it silently disappearing. Guarded to the waiting states.
     */
    public void markEnded(UUID id, FuturePlanStatus status, String reason) {
        jdbc.update("""
                UPDATE trade_future_ledger
                SET status = ?, close_reason = LEFT(?, 100), updated_at = NOW()
                WHERE id = ? AND status IN ('ARMED', 'BREAK_DETECTED')
                """, status.name(), reason, id);
    }

    /**
     * Entry trigger fired — advance ARMED/BREAK_DETECTED → CONFIRMED BEFORE the Agent 5 handoff, and
     * record what actually confirmed it:
     * <ul>
     *   <li>{@code trigger_price} — close of the confirming candle (the realistic fill price)</li>
     *   <li>{@code trigger_at} — end of that candle (the moment of the fill)</li>
     *   <li>{@code effective_stop_price} — planned stop shifted by the entry slippage (same risk)</li>
     * </ul>
     * Agent 5's GTT placement requires the plan to already be CONFIRMED (its hard precondition), so
     * this MUST be persisted first. The WHERE guard scopes to the pre-handoff states so a concurrent
     * re-run can never overwrite a FILLED / failed plan. (activated_at = "submitted to Agent 5")
     */
    public void markConfirmed(UUID id, BigDecimal triggerPrice, OffsetDateTime triggerAt,
                              BigDecimal effectiveStop) {
        jdbc.update("""
                UPDATE trade_future_ledger
                SET status = 'CONFIRMED', activated_at = NOW(),
                    trigger_price = ?, trigger_at = ?, effective_stop_price = ?, updated_at = NOW()
                WHERE id = ? AND status IN ('ARMED', 'BREAK_DETECTED')
                """, triggerPrice, triggerAt, effectiveStop, id);
    }

    /**
     * Handoff to Agent 5 was unreachable — fail the plan fast (no retry). The user acts on the
     * critical alert. On a successful handoff Agent 5 itself advances the plan to FILLED, so Agent 3
     * never writes the status in that case.
     */
    public void markExecutionFailed(UUID id) {
        jdbc.update("""
                UPDATE trade_future_ledger
                SET status = 'EXECUTION_FAILED', activated_at = NOW(), updated_at = NOW()
                WHERE id = ?
                """, id);
    }

    /** Projection needed to run the exit rule for one FILLED plan. */
    public record OpenPositionRow(
            UUID id,
            String planCode,
            String primaryArm,
            BigDecimal fillPrice,
            OffsetDateTime fillTime,
            BigDecimal target,
            BigDecimal initialStop,
            BigDecimal currentStop,
            BigDecimal bestClose,
            OffsetDateTime stopMovedAt,
            String accountMode
    ) {}

    /** Projection needed to run the entry FSM for one plan. */
    public record FuturesPlanRow(
            UUID id,
            String planCode,
            String primaryArm,
            BigDecimal entryPrice,
            BigDecimal stopPrice,
            FuturePlanStatus status,
            OffsetDateTime approvedAt,
            BigDecimal h3,
            BigDecimal h4,
            BigDecimal l3,
            BigDecimal l4
    ) {}
}
