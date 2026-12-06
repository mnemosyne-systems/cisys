/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

import { describe, expect, it } from "vitest";
import { diffSchedules, toDraft } from "./schedule-diff";

const a = { id: 1, branch: "main", cron: "0 2 * * *", timeZone: "UTC" };

describe("diffSchedules", () => {
  it("is unchanged for the server list", () => {
    expect(diffSchedules([a], toDraft([a])).changed).toBe(false);
  });

  it("ignores whitespace-only edits", () => {
    const draft = [{ ...toDraft([a])[0], cron: " 0  2 * * * " }];
    expect(diffSchedules([a], draft).changed).toBe(false);
  });

  it("treats a blank time zone as UTC", () => {
    const draft = [{ ...toDraft([a])[0], timeZone: "" }];
    expect(diffSchedules([a], draft).changed).toBe(false);
  });

  it("skips a created row the stale server list does not have yet", () => {
    const draft = [...toDraft([a]), { key: "new1", id: 9, branch: "x" }];
    expect(diffSchedules([a], draft).changed).toBe(false);
  });

  it("lists creates, updates and deletes", () => {
    const b = { ...a, id: 2, branch: "dev" };
    const draft = [
      { ...toDraft([a])[0], branch: "release" },
      { key: "new1", branch: "x", cron: "* * * * *", timeZone: "Asia/Dubai" },
    ];
    expect(diffSchedules([a, b], draft)).toEqual({
      creates: [
        { key: "new1", branch: "x", cron: "* * * * *", timeZone: "Asia/Dubai" },
      ],
      updates: [
        { id: 1, branch: "release", cron: "0 2 * * *", timeZone: "UTC" },
      ],
      deletes: [2],
      changed: true,
    });
  });
});
