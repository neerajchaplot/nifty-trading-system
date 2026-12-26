import { FutureArmType, FuturePlanStatus } from '../../core/models/enums';

/**
 * Plain-language entry rules for the four futures arms. Shared by the recommendation screen and
 * the monitor so the wording never drifts. MUST mirror Agent 3's FuturesEntryStateMachine:
 *   - Sell the rise / Buy the dip: price must first reach the level, then close back inside
 *     on 2 five-minute candles.
 *   - Breakout / breakdown: one five-minute close past the level.
 *   - Either way, a close too far past the level is not chased.
 */
export function activationText(armType: FutureArmType | null | undefined, entry: string): string {
  switch (armType) {
    case 'SHORT_ROTATION':
      return `Activates when price rises to ${entry}, then closes back below it on two 5-min candles.`;
    case 'LONG_ROTATION':
      return `Activates when price dips to ${entry}, then closes back above it on two 5-min candles.`;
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
