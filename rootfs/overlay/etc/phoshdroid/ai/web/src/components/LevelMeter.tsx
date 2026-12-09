import React, { useEffect, useRef, useState } from 'react';
import {
  LEVEL_MIN_INTERVAL_MS,
  METER_HISTORY,
  clampLevel,
  isFlatFrame,
  meterFrame,
} from '../lib/meter.ts';
import { subscribeVoice } from '../lib/voice.ts';

/**
 * The voice-to-voice level meter: a row of ASCII columns driven only by the bridge's `level{db}`
 * events. It subscribes to the voice channel itself, so 12 Hz of microphone data re-renders this
 * row and nothing else in the app.
 *
 * When the samples stop it settles to the floor line once. There is no idle animation: with no
 * level events the frame is static, which is what the screens harness asserts.
 */

/** Silence after this many ms flattens the row (one settle, not a loop). */
const SETTLE_MS = 520;

interface LevelMeterProps {
  /** Accessible name only shows while the meter is the live voice surface. */
  active: boolean;
}

export const LevelMeter: React.FC<LevelMeterProps> = ({ active }) => {
  const [levels, setLevels] = useState<readonly number[]>([]);
  const lastAtRef = useRef(0);

  useEffect(() => {
    const off = subscribeVoice((event) => {
      if (event.type !== 'level' || typeof event.db !== 'number') return;
      const now = Date.now();
      if (now - lastAtRef.current < LEVEL_MIN_INTERVAL_MS) return;
      lastAtRef.current = now;
      const clamped = clampLevel(event.db);
      setLevels((prev) => [...prev.slice(-(METER_HISTORY - 1)), clamped]);
    });
    return off;
  }, []);

  useEffect(() => {
    if (levels.length === 0) return;
    const timer = window.setTimeout(() => setLevels([]), SETTLE_MS);
    return () => window.clearTimeout(timer);
  }, [levels]);

  const frame = meterFrame(levels);
  return (
    <div
      className={`level-meter${isFlatFrame(frame) ? ' level-meter--flat' : ''}`}
      role="img"
      aria-label="Microphone level"
      aria-hidden={active ? undefined : true}
      data-columns={frame.length}
    >
      {frame}
    </div>
  );
};
