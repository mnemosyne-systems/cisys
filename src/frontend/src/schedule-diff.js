/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THIS PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

const norm = (s) => ({
  branch: (s.branch ?? "").trim(),
  cron: (s.cron ?? "").trim().replace(/\s+/g, " "),
  timeZone: (s.timeZone ?? "").trim() || "UTC",
});

/** Draft rows from the server list; each row keeps the server id, new rows have none. */
export function toDraft(schedules) {
  return (schedules ?? []).map((s) => ({ key: `s${s.id}`, ...s }));
}

/**
 * The requests that turn the server list into the draft. Each create keeps its draft row's key so
 * the caller can give that row the server id once it exists.
 */
export function diffSchedules(original, draft) {
  const byId = new Map((original ?? []).map((s) => [s.id, s]));
  const kept = new Set();
  const creates = [];
  const updates = [];
  for (const row of draft ?? []) {
    if (row.id == null) {
      creates.push({ key: row.key, ...norm(row) });
      continue;
    }
    kept.add(row.id);
    const before = byId.get(row.id);
    // Created by a save whose list refresh failed; the server already has it.
    if (!before) continue;
    const a = norm(before),
      b = norm(row);
    if (a.branch !== b.branch || a.cron !== b.cron || a.timeZone !== b.timeZone)
      updates.push({ id: row.id, ...b });
  }
  const deletes = (original ?? [])
    .filter((s) => !kept.has(s.id))
    .map((s) => s.id);
  return {
    creates,
    updates,
    deletes,
    changed: creates.length + updates.length + deletes.length > 0,
  };
}
