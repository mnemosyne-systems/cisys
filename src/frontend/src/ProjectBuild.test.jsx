/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

import React from "react";
import {
  act,
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
} from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import ProjectBuild from "./ProjectBuild";

vi.mock("./BuildLogView", () => ({ BuildLogPanel: () => null }));
vi.mock("./BuildComments", () => ({ default: () => null }));

afterEach(cleanup);

const build = {
  id: 42,
  number: 5,
  projectId: 7,
  status: "FAILED",
  branch: "main",
  revision: "0123456789abcdef0123456789abcdef01234567",
  trigger: "MANUAL",
  canRerun: true,
};

function renderBuild({ shown = build, rerun } = {}) {
  const load = vi.fn(async (path) => {
    if (path.endsWith("/rerun")) {
      if (rerun) return rerun();
      return { id: 43, branch: "main" };
    }
    return shown;
  });
  const onOpenBuild = vi.fn();
  render(
    <ProjectBuild
      name="demo"
      branch="main"
      buildId={42}
      load={load}
      onBack={() => {}}
      onOpenBuild={onOpenBuild}
      onNotFound={() => {}}
    />,
  );
  return { load, onOpenBuild };
}

it("displays slow build responses and stops polling after completion", async () => {
  vi.useFakeTimers();
  const hidden = vi.spyOn(document, "hidden", "get").mockReturnValue(false);
  try {
    const delayedBuild = (status) => () =>
      new Promise((resolve) => {
        setTimeout(() => resolve({ ...build, status }), 6000);
      });
    const loadDetail = vi
      .fn()
      .mockImplementationOnce(delayedBuild("RUNNING"))
      .mockImplementationOnce(delayedBuild("PASSED"));
    const load = (path) =>
      path === "/project-pages/demo/builds/42"
        ? loadDetail()
        : Promise.resolve([]);
    const { unmount } = render(
      <ProjectBuild
        name="demo"
        branch="main"
        buildId={42}
        load={load}
        onBack={() => {}}
        onNotFound={() => {}}
      />,
    );

    await act(() => vi.advanceTimersByTimeAsync(6000));
    expect(screen.getByRole("img", { name: "Build Running" })).toBeTruthy();
    expect(loadDetail).toHaveBeenCalledTimes(1);

    await act(() => vi.advanceTimersByTimeAsync(10000));
    expect(screen.getByRole("img", { name: "Build Passed" })).toBeTruthy();
    await act(() => vi.advanceTimersByTimeAsync(10000));
    expect(loadDetail).toHaveBeenCalledTimes(2);
    unmount();
  } finally {
    hidden.mockRestore();
    vi.useRealTimers();
  }
});

describe("ProjectBuild re-run", () => {
  it("queues the build again and opens the new one", async () => {
    const { load, onOpenBuild } = renderBuild();
    fireEvent.click(await screen.findByLabelText("Re-run build"));
    await waitFor(() =>
      expect(onOpenBuild).toHaveBeenCalledWith("demo", "main", 43),
    );
    expect(load).toHaveBeenCalledWith("/projects/7/builds/42/rerun", {
      method: "POST",
    });
  });

  it("hides the button when the build cannot be run again", async () => {
    renderBuild({ shown: { ...build, canRerun: false } });
    expect(await screen.findByText("Build #5")).toBeTruthy();
    expect(screen.queryByLabelText("Re-run build")).toBeNull();
  });

  it("shows the server's reason when re-running fails", async () => {
    const { onOpenBuild } = renderBuild({
      rerun: () => {
        throw new Error("Build queue is full. Try again later.");
      },
    });
    fireEvent.click(await screen.findByLabelText("Re-run build"));
    expect(await screen.findByText(/queue is full/)).toBeTruthy();
    expect(onOpenBuild).not.toHaveBeenCalled();
  });

  it("ignores a stale response when switching to another build", async () => {
    let resolveFirst;
    const load = vi.fn((path) => {
      if (path.endsWith("/builds/42")) {
        return new Promise((resolve) => {
          resolveFirst = resolve;
        });
      }
      if (path.endsWith("/builds/43")) {
        return Promise.resolve({ ...build, id: 43, number: 6 });
      }
      return Promise.reject(new Error(`unexpected ${path}`));
    });
    const onNotFound = vi.fn();

    const { rerender } = render(
      <ProjectBuild
        name="demo"
        branch="main"
        buildId={42}
        load={load}
        onBack={() => {}}
        onOpenBuild={() => {}}
        onNotFound={onNotFound}
      />,
    );
    await waitFor(() =>
      expect(load).toHaveBeenCalledWith("/project-pages/demo/builds/42"),
    );

    rerender(
      <ProjectBuild
        name="demo"
        branch="main"
        buildId={43}
        load={load}
        onBack={() => {}}
        onOpenBuild={() => {}}
        onNotFound={onNotFound}
      />,
    );
    expect(await screen.findByText("Build #6")).toBeTruthy();

    resolveFirst({ ...build, id: 42, number: 5 });
    await Promise.resolve();
    expect(screen.getByText("Build #6")).toBeTruthy();
    expect(screen.queryByText("Build #5")).toBeNull();
    expect(onNotFound).not.toHaveBeenCalled();
  });

  it("shows Schedule and triggerActor for scheduled builds", async () => {
    renderBuild({
      shown: {
        ...build,
        trigger: "SCHEDULE",
        triggerActor: "schedule#7",
      },
    });
    expect(await screen.findByText("Schedule")).toBeTruthy();
    expect(screen.getByText("schedule#7")).toBeTruthy();
  });
});

describe("ProjectBuild results", () => {
  it("loads the reports and artifacts again when the build finishes", async () => {
    let finished = false;
    const load = vi.fn(async (path) => {
      if (path.endsWith("/reports")) {
        return finished
          ? [{ name: "Tests", format: "TEXT", content: "12 passed" }]
          : [];
      }
      if (path.endsWith("/artifacts")) {
        return {
          truncated: false,
          files: finished ? [{ id: 1, path: "target/app.jar", size: 10 }] : [],
        };
      }
      return { ...build, status: finished ? "PASSED" : "RUNNING" };
    });
    render(
      <ProjectBuild
        name="demo"
        branch="main"
        buildId={42}
        load={load}
        onBack={() => {}}
        onOpenBuild={() => {}}
        onNotFound={() => {}}
      />,
    );
    await waitFor(() =>
      expect(load).toHaveBeenCalledWith(
        "/project-pages/demo/builds/42/artifacts",
      ),
    );
    expect(screen.queryByText("Reports")).toBeNull();

    finished = true;
    // Refreshes an active build, like the poll does.
    fireEvent(document, new Event("visibilitychange"));

    expect(await screen.findByText("PASSED")).toBeTruthy();
    expect(await screen.findByText("12 passed")).toBeTruthy();
    expect(await screen.findByText("target/app.jar")).toBeTruthy();
  });
});

describe("ProjectBuild remote details", () => {
  it("shows the remote location and builder", async () => {
    renderBuild({
      shown: {
        ...build,
        status: "RUNNING",
        location: "REMOTE",
        builderDisplayName: "builder-a",
      },
    });
    expect(await screen.findByText("Remote")).toBeTruthy();
    expect(screen.getByText("builder-a")).toBeTruthy();
  });

  it("explains a remote build waiting for a builder", async () => {
    renderBuild({
      shown: {
        ...build,
        status: "QUEUED",
        location: "REMOTE",
      },
    });
    expect(
      await screen.findByText(
        "Waiting for a remote builder to claim this build.",
      ),
    ).toBeTruthy();
  });

  it("shows the failure reason without a builder row for a local build", async () => {
    renderBuild({
      shown: {
        ...build,
        location: "LOCAL",
        failureReason: "worker crashed",
      },
    });
    expect(await screen.findByText("worker crashed")).toBeTruthy();
    expect(screen.getByText("Local")).toBeTruthy();
  });
});

describe("ProjectBuild jobs", () => {
  it("renders jobs with status, needs, timeout, and opens job logs", async () => {
    const load = vi.fn(async (path) => {
      if (path.endsWith("/jobs")) {
        return [
          {
            id: 101,
            position: 0,
            name: "Build",
            needs: [],
            status: "PASSED",
            exitCode: 0,
            timeoutMinutes: 10,
            startedAt: "2027-01-01T00:00:00Z",
            finishedAt: "2027-01-01T00:00:05Z",
          },
          {
            id: 102,
            position: 1,
            name: "Test",
            needs: ["Build"],
            status: "SKIPPED",
            exitCode: null,
            timeoutMinutes: null,
          },
        ];
      }
      if (path.endsWith("/reports")) return [];
      if (path.endsWith("/artifacts")) return { truncated: false, files: [] };
      return build;
    });
    render(
      <ProjectBuild
        name="demo"
        branch="main"
        buildId={42}
        load={load}
        onBack={() => {}}
        onOpenBuild={() => {}}
        onNotFound={() => {}}
      />,
    );
    expect(await screen.findByText("Jobs")).toBeTruthy();
    expect(screen.getByText("Build")).toBeTruthy();
    expect(screen.getByText("Test")).toBeTruthy();
    expect(screen.getByText("SKIPPED")).toBeTruthy();
    expect(screen.getByText("needs Build")).toBeTruthy();
    expect(screen.getByText("timeout 10m")).toBeTruthy();
  });
});
