import { FutureArmType, FuturePlanStatus } from '../../core/models/enums';

/**
 * Plain-language entry rules for the four futures arms. Shared by the recommendation screen and
 * the monitor so the wording never drifts. MUST mirror Agent 3's FuturesEntryStateMachine:
 *   - Sell the rise / Buy the dip: price must first reach the level, then close back inside
 *     on 2 five-minute candles. Running through to the stop level first does NOT cancel the plan:
 *     it waits for a fresh touch (only breakout / breakdown plans are cancelled on a failed break).
 *   - Breakout / breakdown: one five-minute close past the level.
 *   - Either way, a close too far past the level is not chased. Sell the rise / buy the dip:
 *     that setup is then missed (emailed) and needs a fresh touch of the level.
 *   - A near-miss counts: a close within a tenth of the band gap short of the level
 *     (agent3.futures.close-tolerance-gap-fraction, default 0.10).
 */
export function activationText(armType: FutureArmType | null | undefined, entry: string): string {
  switch (armType) {
    case 'SHORT_ROTATION':
      return `Activates when price rises to ${entry}, then closes back below it on two 5-min candles (a close just above it still counts). If it falls too far first, or runs up to the stop first, it waits for a fresh touch.`;
    case 'LONG_ROTATION':
      return `Activates when price dips to ${entry}, then closes back above it on two 5-min candles (a close just below it still counts). If it rises too far first, or drops to the stop first, it waits for a fresh touch.`;
    case 'LONG_BREAKOUT':
      return `Activates on a 5-min close above ${entry} (not chased if it closes too far past).`;
    case 'SHORT_BREAKDOWN':
      return `Activates on a 5-min close below ${entry} (not chased if it closes too far past).`;
    default:
      return '';
  }
}

/** "Break detected" means different things per arm type: level touched vs. waiting for a pullback. */
export function waitingStatusLabel(status: FuturePlanStatus, armType: FutureArmType | null | undefined): string | null {
  if (status !== 'BREAK_DETECTED') return null;
  return armType === 'SHORT_ROTATION' || armType === 'LONG_ROTATION'
    ? 'Level touched'
    : 'Waiting for pullback';
}
