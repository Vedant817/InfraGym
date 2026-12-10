"use client";

import { useMemo } from "react";

const DAYS = 7;
const WEEKS = 12;

/**
 * A GitHub-style activity grid: one square per day, filled when the day had a
 * scored run.
 *
 * Anchored on today in UTC and rendered only after the profile data arrives
 * (it is a client component behind a loaded resource), so the date arithmetic
 * never runs during a server render and cannot cause a hydration mismatch.
 */
export function StreakCalendar({ dates }: { dates: string[] }) {
  const { cells, activeInWindow } = useMemo(() => {
    const active = new Set(dates ?? []);
    const today = new Date();
    today.setUTCHours(0, 0, 0, 0);
    const end = new Date(today);
    end.setUTCDate(end.getUTCDate() + (6 - end.getUTCDay()));
    const cells: { key: string; active: boolean }[] = [];
    let count = 0;
    for (let offset = WEEKS * DAYS - 1; offset >= 0; offset--) {
      const day = new Date(end);
      day.setUTCDate(end.getUTCDate() - offset);
      const key = day.toISOString().slice(0, 10);
      const isActive = active.has(key);
      if (isActive) count++;
      cells.push({ key, active: isActive });
    }
    return { cells, activeInWindow: count };
  }, [dates]);

  return <section className="panel" aria-labelledby="streak-title">
    <div className="section-heading">
      <h2 id="streak-title">Solve activity</h2>
      <span className="muted">{activeInWindow} active day(s) in the last {WEEKS} weeks</span>
    </div>
    <div className="streak-grid" aria-hidden="true">
      {cells.map((cell) => <span key={cell.key} title={cell.key}
        className={cell.active ? "streak-cell active" : "streak-cell"} />)}
    </div>
    <p className="muted">One square per day, oldest on the left. A filled square is a day with a scored run.</p>
  </section>;
}
