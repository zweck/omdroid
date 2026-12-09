/**
 * The voice-to-voice ASCII level meter, as pure functions.
 *
 * The contract's only signal is the bridge's `level{db}` event (the recogniser's `onRmsChanged`,
 * clamped to [-2, 10], at most every 80 ms). The meter keeps the recent samples and prints one
 * glyph per column from a fixed ASCII ramp, so the row moves with the voice and settles to a flat
 * line when the samples stop. Nothing here reads a clock or animates on its own: the same levels
 * always print the same frame, and no levels print the floor line.
 */

import { ASCII_RAMP } from './ascii.ts';

/** At least 12 columns are required; 16 fills a phone width in the bundled mono. */
export const METER_COLUMNS = 16;

/** How many recent samples the meter carries: about two seconds at the contract's 12 Hz. */
export const METER_HISTORY = 24;

/** The contract clamps `db` to this range on the bridge; the page clamps again, defensively. */
export const LEVEL_MIN_DB = -2;
export const LEVEL_MAX_DB = 10;

/** At or below this level is room noise, not speech: the meter prints its floor glyph. */
export const LEVEL_FLOOR_DB = 0;

/** The bridge emits at most every 80 ms; ignore anything faster than this. */
export const LEVEL_MIN_INTERVAL_MS = 60;

/** The floor glyph: a silent meter is a flat line of these. */
export const METER_FLOOR = ASCII_RAMP[0];

export function clampLevel(db: number): number {
  if (!Number.isFinite(db)) return LEVEL_MIN_DB;
  return Math.min(LEVEL_MAX_DB, Math.max(LEVEL_MIN_DB, db));
}

/**
 * Maps one level to a ramp index. At or below the room-noise floor the meter is flat; above it the
 * level scales across the ramp, so louder speech prints a denser column.
 */
export function levelIndex(db: number, rampLength: number = ASCII_RAMP.length): number {
  const last = Math.max(1, rampLength - 1);
  const level = clampLevel(db);
  if (level <= LEVEL_FLOOR_DB) return 0;
  const t = (level - LEVEL_FLOOR_DB) / (LEVEL_MAX_DB - LEVEL_FLOOR_DB);
  return Math.max(0, Math.min(last, Math.round(t * last)));
}

/**
 * One meter row: the last `columns` samples, oldest on the left, each printed as a ramp glyph.
 * A short history is left-padded with the floor glyph, so the row grows out of a flat line.
 */
export function meterFrame(levels: readonly number[], columns: number = METER_COLUMNS): string {
  const cols = Math.max(1, Math.floor(columns));
  const recent = levels.slice(-cols);
  const pad = cols - recent.length;
  let out = METER_FLOOR.repeat(Math.max(0, pad));
  for (const db of recent) {
    out += ASCII_RAMP[levelIndex(db)];
  }
  return out;
}

/** True when the frame is nothing but floor glyphs (a silent meter). */
export function isFlatFrame(frame: string): boolean {
  return frame.length > 0 && [...frame].every((ch) => ch === METER_FLOOR);
}
