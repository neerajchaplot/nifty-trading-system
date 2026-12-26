import { Component, OnDestroy, OnInit } from '@angular/core';
import { CommonModule } from '@angular/common';
import { Subject, interval, of } from 'rxjs';
import { catchError, startWith, switchMap, takeUntil } from 'rxjs/operators';
import { environment } from '../../../environments/environment';
import { FuturesArmCard, FuturesPlanCard } from '../../core/models/futures.model';
import { FuturePlanStatus } from '../../core/models/enums';
import { FuturesService } from '../../core/services/futures.service';
import { activationText as entryRuleText, waitingStatusLabel } from './futures-entry-rules';

/**
 * Screen 2 — accepted futures plans. Dormant plans (ARMED / BREAK_DETECTED) render greyed
 * with their activation condition; once Agent 5 places the GTT (CONFIRMED / FILLED) the card
 * flips to active styling. Polls the backend on the trades interval.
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
        this.plans = plans;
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

  cardClass(plan: FuturesPlanCard): string {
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
      default: return plan.status;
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
