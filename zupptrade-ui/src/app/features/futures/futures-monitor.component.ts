import { Component, OnDestroy, OnInit } from '@angular/core';
import { CommonModule } from '@angular/common';
import { Subject, interval, of } from 'rxjs';
import { catchError, startWith, switchMap, takeUntil } from 'rxjs/operators';
import { environment } from '../../../environments/environment';
import { FuturesArmCard, FuturesPlanCard, FuturesPosition } from '../../core/models/futures.model';
import { FuturePlanStatus } from '../../core/models/enums';
import { FuturesService } from '../../core/services/futures.service';
import { activationText as entryRuleText, waitingStatusLabel } from './futures-entry-rules';

/**
 * Screen 2 — accepted futures plans. Dormant plans (ARMED / BREAK_DETECTED) render greyed
 * with their activation condition; once Agent 5 places the GTT (CONFIRMED / FILLED) the card
 * flips to active styling. Plans that ended today (cancelled, expired, closed) stay listed at the
 * bottom, greyed, with the reason — nothing silently disappears. Polls on the trades interval.
 */
@Component({
  selector: 'app-futures-monitor',
  standalone: true,
  imports: [CommonModule],
  templateUrl: './futures-monitor.component.html',
  styleUrls: ['./futures-monitor.component.scss'],
})
export class FuturesMonitorComponent implements OnInit, OnDestroy {
  plans: FuturesPlanCard[] = [];
  loaded = false;
  private readonly destroy$ = new Subject<void>();

  constructor(private readonly futures: FuturesService) {}

  ngOnInit(): void {
    interval(environment.tradesPollIntervalMs)
      .pipe(
        startWith(0),
        switchMap(() => this.futures.listActive().pipe(catchError(() => of([] as FuturesPlanCard[])))),
        takeUntil(this.destroy$),
      )
      .subscribe(plans => {
        // Live and waiting plans first, then the ones that ended (each group keeps the server's newest-first order).
        this.plans = [...plans.filter(p => !this.isEnded(p)), ...plans.filter(p => this.isEnded(p))];
        this.loaded = true;
      });
  }

  ngOnDestroy(): void {
    this.destroy$.next();
    this.destroy$.complete();
  }

  // ── View helpers ─────────────────────────────────────────────────────────

  chosenArm(plan: FuturesPlanCard): FuturesArmCard | null {
    if (!plan.primaryArm) return plan.arms?.[0] ?? null;
    return plan.arms?.find(a => a.armType === plan.primaryArm) ?? null;
  }

  isActive(status: FuturePlanStatus): boolean {
    return status === 'CONFIRMED' || status === 'FILLED';
  }

  /** Entry handoff failed — kept visible on the monitor so it never silently disappears. */
  isFailed(plan: FuturesPlanCard): boolean {
    return plan.status === 'EXECUTION_FAILED';
  }

  /** Finished for the day without a live position: cancelled, expired at the cutoff, or closed. */
  isEnded(plan: FuturesPlanCard): boolean {
    return plan.status === 'INVALIDATED' || plan.status === 'EXPIRED' || plan.status === 'CLOSED';
  }

  /** The line under an ended plan: why it ended (and the P&L once closed). */
  endedText(plan: FuturesPlanCard): string {
    switch (plan.status) {
      case 'INVALIDATED':
        return `Cancelled — ${plan.closeReason ?? 'the breakout failed'}. No order was placed.`;
      case 'EXPIRED':
        return `Expired — ${plan.closeReason ?? 'no confirmed entry before the cutoff'}. No order was placed.`;
      case 'CLOSED': {
        const pnl = plan.realizedPnl == null ? '' : ` P&L ${plan.realizedPnl < 0 ? '−' : '+'}${this.rupees(Math.abs(plan.realizedPnl))}.`;
        return `Closed — ${plan.closeReason ?? 'position closed'}.${pnl}`;
      }
      default:
        return '';
    }
  }

  cardClass(plan: FuturesPlanCard): string {
    if (this.isEnded(plan)) return 'fm-card fm-ended';
    if (this.isFailed(plan)) return 'fm-card fm-failed';
    return this.isActive(plan.status) ? 'fm-card fm-active' : 'fm-card fm-dormant';
  }

  statusLabel(plan: FuturesPlanCard): string {
    switch (plan.status) {
      case 'ARMED': return 'Waiting';
      case 'BREAK_DETECTED': return waitingStatusLabel(plan.status, this.chosenArm(plan)?.armType) ?? 'Waiting';
      case 'CONFIRMED': return 'Active';
      case 'FILLED': return 'Active';
      case 'EXECUTION_FAILED': return 'Failed';
      case 'INVALIDATED': return 'Cancelled';
      case 'EXPIRED': return 'Expired';
      case 'CLOSED': return 'Closed';
      default: return plan.status;
    }
  }

  /** The open position of a FILLED plan (null before the fill). */
  position(plan: FuturesPlanCard): FuturesPosition | null {
    return plan.status === 'FILLED' ? plan.position ?? null : null;
  }

  /** The stop to show: the trailing stop once filled, else the planned one. */
  stopLevel(plan: FuturesPlanCard, arm: FuturesArmCard): number {
    return this.position(plan)?.currentStop ?? arm.stop;
  }

  /** The original stop, when the trailing stop has moved away from it (shown struck through). */
  originalStop(plan: FuturesPlanCard): number | null {
    const p = this.position(plan);
    return p && p.currentStop !== p.initialStop ? p.initialStop : null;
  }

  /** Points of profit the current stop locks in (0 at breakeven). */
  lockedPoints(p: FuturesPosition, arm: FuturesArmCard): number {
    return arm.direction === 'LONG' ? p.currentStop - p.fillPrice : p.fillPrice - p.currentStop;
  }

  /** One line on where the stop is and what it means. */
  trailText(plan: FuturesPlanCard, arm: FuturesArmCard): string {
    const p = this.position(plan);
    if (!p) return 'Order placed — running with a hard stop.';
    const fill = `Filled at ${this.fmt(p.fillPrice)}.`;
    switch (p.stopPhase) {
      case 'BREAKEVEN':
        return `${fill} Stop moved to breakeven ${this.fmt(p.currentStop)} — this trade can no longer lose.`;
      case 'TRAILING':
        return `${fill} Stop trailing at ${this.fmt(p.currentStop)}, locking +${this.fmt(this.lockedPoints(p, arm))} pts.`;
      case 'LOCKED':
        return `${fill} Stop locked at ${this.fmt(p.currentStop)}: +${this.fmt(this.lockedPoints(p, arm))} pts (the most it locks). `
          + `Exits at the target or this stop.`;
      default:
        return p.breakevenAt != null
          ? `${fill} Stop ${this.fmt(p.currentStop)} — moves to breakeven ${this.fmt(p.fillPrice)} once a 5-min close reaches ${this.fmt(p.breakevenAt)}.`
          : `${fill} Stop ${this.fmt(p.currentStop)}.`;
    }
  }

  activationText(plan: FuturesPlanCard): string {
    const arm = this.chosenArm(plan);
    return arm ? entryRuleText(arm.armType, this.fmt(arm.entry)) : '';
  }

  fmt(n: number | null | undefined): string {
    return n == null ? '—' : n.toLocaleString('en-IN', { maximumFractionDigits: 2 });
  }

  rupees(n: number | null | undefined): string {
    return n == null ? '—' : '₹' + Math.round(n).toLocaleString('en-IN');
  }

  trackPlan = (_: number, plan: FuturesPlanCard): string => plan.planId;
}
