package com.the3Cgrp.zupptrade.agent3.service;

import com.the3Cgrp.zupptrade.agent3.client.Agent5FuturesCloseClient;
import com.the3Cgrp.zupptrade.agent3.config.FuturesEntryProperties;
import com.the3Cgrp.zupptrade.agent3.service.FuturesPlanReader.OpenPositionRow;
import com.the3Cgrp.zupptrade.core.alert.AlertService;
import com.the3Cgrp.zupptrade.core.futures.FuturesExitEngine;
import com.the3Cgrp.zupptrade.core.futures.FuturesExitEngine.Milestone;
import com.the3Cgrp.zupptrade.core.futures.FuturesExitEngine.Position;
import com.the3Cgrp.zupptrade.core.futures.FuturesExitEngine.StopMove;
import com.the3Cgrp.zupptrade.core.futures.FuturesExitEngine.TrailState;
import com.the3Cgrp.zupptrade.core.futures.FuturesExitEngine.Walk;
import com.the3Cgrp.zupptrade.core.upstox.client.UpstoxIntradayCandleClient;
import com.the3Cgrp.zupptrade.core.upstox.client.UpstoxIntradayCandleClient.IntradayCandle;
import com.the3Cgrp.zupptrade.shared.enums.FutureArmType;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Objects;

/**
 * Watches today's FILLED futures positions every 5 minutes (after each candle closes) with the
 * shared {@link FuturesExitEngine}:
 * <ol>
 *   <li>recomputes the trailing stop from the fill on the completed closes and records it (ledger
 *       columns + one audit row per move);</li>
 *   <li>emails when the stop reaches breakeven, half the cap and the cap (25% / 50% of the expected
 *       profit by default) — once each, and only the highest when one candle passes several;</li>
 *   <li>SIMULATION positions: when the target or stop is hit, asks Agent 5 to book the close now
 *       (Agent 5 replays the same candles with the same rule, books it and emails the exit).</li>
 * </ol>
 * LIVE positions are skipped for now (phase 2: move the stop on the broker GTT); their exits stay
 * with the broker's OCO and the 15:45 settlement.
 */
@Service
public class FuturesExitScheduler {

    private static final Logger log = LoggerFactory.getLogger(FuturesExitScheduler.class);

    private final FuturesPlanReader reader;
    private final FuturesExitEngine engine;
    private final UpstoxIntradayCandleClient intradayClient;
    private final Agent5FuturesCloseClient closeClient;
    private final AlertService alertService;
    private final FuturesEntryProperties props;
    private final Clock clock;
    private final boolean autoRunScheduler;

    public FuturesExitScheduler(FuturesPlanReader reader,
                                FuturesExitEngine engine,
                                UpstoxIntradayCandleClient intradayClient,
                                Agent5FuturesCloseClient closeClient,
                                AlertService alertService,
                                FuturesEntryProperties props,
                                Clock clock,
                                Environment environment) {
        this.reader = reader;
        this.engine = engine;
        this.intradayClient = intradayClient;
        this.closeClient = closeClient;
        this.alertService = alertService;
        this.props = props;
        this.clock = clock;
        // Simulation drives cycles deterministically; disable the wall-clock trigger there.
        this.autoRunScheduler = !environment.acceptsProfiles(Profiles.of("simulation"));
    }

    @Scheduled(cron = "${agent3.futures.exit-scheduler-cron:30 */5 9-15 * * MON-FRI}",
               zone = "${agent3.futures.scheduler-zone:Asia/Kolkata}")
    @SchedulerLock(name = "agent3_futures_exit_cycle",
                   lockAtMostFor = "PT4M30S", lockAtLeastFor = "PT30S")
    public void runExitCycle() {
        if (!props.isEnabled() || !autoRunScheduler || pastWatchEnd()) return;
        runCycleOnce();
    }

    /** One exit-watch pass. Public so the simulation conductor / tests can drive it directly. */
    public void runCycleOnce() {
        List<OpenPositionRow> rows = reader.findOpenPositions();
        if (rows.isEmpty()) {
            log.debug("agent3.futures.exit.none_open");
            return;
        }
        List<IntradayCandle> candles = fetchCompletedCandles();
        if (candles.isEmpty()) {
            log.warn("agent3.futures.exit.no_candles open={} — skipping cycle", rows.size());
            return;
        }
        for (OpenPositionRow row : rows) {
            try {
                evaluate(row, candles);
            } catch (Exception e) {
                log.error("agent3.futures.exit.eval_error planCode={} error={}", row.planCode(), e.getMessage(), e);
            }
        }
    }

    private void evaluate(OpenPositionRow row, List<IntradayCandle> candles) {
        if (!"SIMULATION".equalsIgnoreCase(row.accountMode())) {
            log.debug("agent3.futures.exit.live_skipped planCode={} — broker GTT owns the exit", row.planCode());
            return;
        }
        if (row.primaryArm() == null || row.fillPrice() == null || row.fillTime() == null
                || row.target() == null || row.initialStop() == null) {
            log.warn("agent3.futures.exit.incomplete planCode={} — missing arm/fill/target/stop", row.planCode());
            return;
        }

        FutureArmType arm = FutureArmType.valueOf(row.primaryArm());
        Position p = new Position(arm.direction(), row.fillPrice(), row.fillTime(), row.target(), row.initialStop());
        Walk w = engine.walk(candles, p, props.getCandleIntervalMinutes());
        TrailState trail = w.trail();

        // Email before recording: if recording fails the next tick re-detects the milestone and the
        // dedupe key keeps it to one email; the reverse order could lose the email for good.
        Milestone previous = engine.milestoneFor(p, row.bestClose());
        if (trail.milestone().ordinal() > previous.ordinal()) {
            notifyMilestone(row, arm, p, trail);
        }

        if (changed(row, trail)) {
            List<StopMove> newMoves = w.moves().stream()
                    .filter(m -> row.stopMovedAt() == null || m.at().isAfter(row.stopMovedAt()))
                    .toList();
            reader.saveTrail(row.id(), trail, newMoves);
            newMoves.forEach(m -> log.info("agent3.futures.stop_moved planCode={} arm={} candleEnd={} "
                            + "bestClose={} stop={}->{} phase={} lockedPts={}",
                    row.planCode(), arm, m.at(), m.bestClose(), m.oldStop(), m.newStop(), m.phase(), m.lockedPoints()));
        }

        if (w.exit() != null) {
            log.info("agent3.futures.exit_detected planCode={} arm={} kind={} price={} reason={} candle={}",
                    row.planCode(), arm, w.exit().kind(), w.exit().price(), w.exit().reason(), w.exit().candleStart());
            closeClient.closeIfExited(row.id());   // Agent 5 books it and emails the exit
        }
    }

    /** Anything new to record: a better close or a moved stop. */
    private static boolean changed(OpenPositionRow row, TrailState trail) {
        BigDecimal recordedStop = row.currentStop() != null ? row.currentStop() : row.initialStop();
        return trail.stop().compareTo(recordedStop) != 0
                || row.currentStop() == null
                || !sameNumber(trail.bestClose(), row.bestClose());
    }

    private static boolean sameNumber(BigDecimal a, BigDecimal b) {
        if (a == null || b == null) return Objects.equals(a, b);
        return a.compareTo(b) == 0;
    }

    /** One email per milestone reached (breakeven / half the cap / the cap), highest only. */
    private void notifyMilestone(OpenPositionRow row, FutureArmType arm, Position p, TrailState t) {
        BigDecimal was = row.currentStop() != null ? row.currentStop() : row.initialStop();
        BigDecimal reward = p.target().subtract(p.fill()).abs();
        String at = t.movedAt() == null ? "" : " at the "
                + t.movedAt().atZoneSameInstant(ZoneId.of(props.getZone())).toLocalTime() + " close";
        String head = "Futures plan " + row.planCode() + " (" + arm + "): ";
        String message = switch (t.milestone()) {
            case BREAKEVEN -> head + "stop moved to breakeven " + t.stop() + " (was " + was + "). Best close "
                    + t.bestClose() + at + " is " + pct(engine.properties().getStartFraction())
                    + " of the way to the target " + p.target() + ", so this trade can no longer lose.";
            case HALF_LOCK -> head + "stop moved to " + t.stop() + " (was " + was + "), locking +"
                    + t.lockedPoints() + " pts, " + pct(fraction(t.lockedPoints(), reward))
                    + " of the expected profit of " + reward + " pts. Best close " + t.bestClose() + at + ".";
            case FULL_LOCK -> head + "stop locked at " + t.stop() + " (was " + was + "): +" + t.lockedPoints()
                    + " pts, " + pct(engine.properties().getCapFraction()) + " of the expected profit. It stays "
                    + "here until the target " + p.target() + ", this stop, or the square-off. Best close "
                    + t.bestClose() + at + ".";
            case NONE -> null;
        };
        if (message == null) return;
        alertService.info(row.id(), "futures_stop_moved", message,
                "fut_trail:" + row.id() + ":" + t.milestone().name());
        log.info("agent3.futures.stop_milestone planCode={} milestone={} stop={} lockedPts={}",
                row.planCode(), t.milestone(), t.stop(), t.lockedPoints());
    }

    private static BigDecimal fraction(BigDecimal part, BigDecimal whole) {
        if (part == null || whole == null || whole.signum() == 0) return BigDecimal.ZERO;
        return part.divide(whole, 4, RoundingMode.HALF_UP);
    }

    private static String pct(BigDecimal fraction) {
        return fraction.movePointRight(2).setScale(0, RoundingMode.HALF_UP).toPlainString() + "%";
    }

    /** Today's completed 5-min candles — the in-progress candle is dropped. */
    private List<IntradayCandle> fetchCompletedCandles() {
        int interval = props.getCandleIntervalMinutes();
        OffsetDateTime now = OffsetDateTime.now(clock);
        return intradayClient.fetchNiftyIntradayCandles(interval).stream()
                .filter(c -> !c.time().plusMinutes(interval).isAfter(now))
                .toList();
    }

    private boolean pastWatchEnd() {
        return OffsetDateTime.now(clock).atZoneSameInstant(ZoneId.of(props.getZone())).toLocalTime()
                .isAfter(props.getExitWatchEndTime());
    }
}
