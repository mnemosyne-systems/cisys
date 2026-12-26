/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

import React from "react";
import {
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
} from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import QueuePanel from "./QueuePanel";

afterEach(cleanup);

const entries = [
  {
    id: 1,
    number: 4,
    projectId: 7,
    projectName: "demo",
    status: "RUNNING",
    position: null,
    trigger: "MANUAL",
    requestedAt: "2026-01-02T03:04:05Z",
    startedAt: "2026-01-02T03:04:06Z",
    branch: "main",
    location: "REMOTE",
    builderDisplayName: "builder-a",
  },
  {
    id: 2,
    number: 5,
    projectId: 7,
    projectName: "demo",
    status: "QUEUED",
    position: 1,
    trigger: "MANUAL",
    requestedAt: "2026-01-02T03:04:07Z",
    startedAt: null,
    branch: "main",
    location: "REMOTE",
  },
  {
    id: 3,
    number: 6,
    projectId: 7,
    projectName: "demo",
    status: "RUNNING",
    position: null,
    trigger: "MANUAL",
    requestedAt: "2026-01-02T03:04:08Z",
    startedAt: "2026-01-02T03:04:09Z",
    branch: "main",
    location: "LOCAL",
  },
];

describe("QueuePanel remote builds", () => {
  it("labels local, running remote and waiting remote builds", async () => {
    const api = vi.fn(async () => entries);
    render(<QueuePanel api={api} />);

    expect(await screen.findByText(/remote · builder-a/)).toBeTruthy();
    expect(screen.getByText(/remote · waiting for a builder/)).toBeTruthy();
    expect(screen.getByText(/local/)).toBeTruthy();
  });

  it("still cancels a build through the project endpoint", async () => {
    const api = vi.fn(async (path) => {
      if (path === "/queue") return entries;
      return {};
    });
    vi.spyOn(window, "confirm").mockReturnValue(true);
    render(<QueuePanel api={api} />);

    fireEvent.click(await screen.findByLabelText("Cancel demo #4"));
    await waitFor(() =>
      expect(api).toHaveBeenCalledWith("/projects/7/builds/1/cancel", {
        method: "POST",
      }),
    );
  });
});
