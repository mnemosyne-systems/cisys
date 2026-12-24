/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

import React, { useState } from "react";
import {
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
} from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import ProjectBuilds from "./ProjectBuilds";
import "./i18n";

afterEach(cleanup);

function commitsFor(branch) {
  return {
    commits: [
      {
        revision: branch.repeat(40),
        message: `${branch} commit`,
        author: "Ada",
        authoredAt: "2026-01-02T03:04:05Z",
        builds: [],
      },
    ],
    hasMore: false,
    reason: null,
  };
}

function projectLoad() {
  return vi.fn(async (path) => {
    if (path === "/project-pages/demo/branches")
      return { branches: ["main", "dev"] };
    if (path.includes("/commits?")) {
      const url = new URL(path, "http://localhost");
      return commitsFor(url.searchParams.get("branch"));
    }
    return {
      project: {
        id: 1,
        name: "demo",
        repositoryUrl: "https://example.test/demo.git",
        privateRepository: false,
      },
      builds: [],
    };
  });
}

function Harness({ load, onBuild, onOpenBuild = () => {} }) {
  const [tab, setTab] = useState("builds");
  return (
    <ProjectBuilds
      name="demo"
      load={load}
      onBuild={onBuild}
      onOpenBuild={onOpenBuild}
      onNotFound={() => {}}
      tab={tab}
      onTabChange={setTab}
    />
  );
}

const commitCalls = (load) =>
  load.mock.calls.filter(([path]) => path.includes("/commits?"));
const FIND = { timeout: 5000 };

describe("ProjectBuilds workflow validation", () => {
  it("validates the selected branch and shows its commit and diagnostic without starting a build", async () => {
    const baseLoad = projectLoad();
    const revision = "a".repeat(40);
    const diagnostic = "Unknown key 'jbos' at line 3, column 4";
    const load = vi.fn(async (path, options) => {
      if (path === "/projects/1/workflows/validate")
        return { valid: false, revision, diagnostic };
      return baseLoad(path, options);
    });
    const onBuild = vi.fn();
    render(<Harness load={load} onBuild={onBuild} />);

    fireEvent.click(await screen.findByRole("button", { name: "dev" }, FIND));
    fireEvent.click(
      screen.getByRole("button", { name: "Validate workflow for dev" }),
    );
    expect(await screen.findByText(diagnostic, FIND)).toBeTruthy();
    expect(screen.getByText(revision)).toBeTruthy();
    expect(load).toHaveBeenCalledWith("/projects/1/workflows/validate", {
      method: "POST",
      body: JSON.stringify({ branch: "dev" }),
    });
    expect(onBuild).not.toHaveBeenCalled();

    fireEvent.click(screen.getByRole("button", { name: "main" }));
    expect(screen.queryByText(diagnostic)).toBeNull();
    expect(screen.queryByText(revision)).toBeNull();
  });

  it("hides validation when the caller cannot start builds", async () => {
    render(<Harness load={projectLoad()} />);
    expect(await screen.findByText("No builds", FIND)).toBeTruthy();
    expect(
      screen.queryByRole("button", { name: /Validate workflow/ }),
    ).toBeNull();
  });
});

describe("ProjectBuilds tabs", () => {
  it("does not fetch commits until the Commits tab is opened", async () => {
    const load = projectLoad();
    render(<Harness load={load} />);

    expect(await screen.findByText("No builds", FIND)).toBeTruthy();
    expect(commitCalls(load)).toHaveLength(0);

    fireEvent.mouseDown(screen.getByRole("tab", { name: "Commits" }));
    expect(await screen.findByText("main commit", FIND)).toBeTruthy();
    expect(commitCalls(load)).toHaveLength(1);
    expect(screen.getByRole("tab", { name: "Commits" }).dataset.state).toBe(
      "active",
    );
  });

  it("switches between the Builds and Commits tabs", async () => {
    const load = projectLoad();
    render(<Harness load={load} />);

    expect(await screen.findByText("No builds", FIND)).toBeTruthy();
    fireEvent.mouseDown(screen.getByRole("tab", { name: "Commits" }));
    expect(await screen.findByText("main commit", FIND)).toBeTruthy();
    fireEvent.mouseDown(screen.getByRole("tab", { name: "Builds" }));
    expect(await screen.findByText("No builds", FIND)).toBeTruthy();
    expect(screen.getByRole("tab", { name: "Builds" }).dataset.state).toBe(
      "active",
    );
  });

  it("keeps the Commits tab when the branch changes and reloads its commits", async () => {
    const load = projectLoad();
    render(<Harness load={load} />);

    expect(await screen.findByText("No builds", FIND)).toBeTruthy();
    fireEvent.mouseDown(screen.getByRole("tab", { name: "Commits" }));
    expect(await screen.findByText("main commit", FIND)).toBeTruthy();

    fireEvent.click(screen.getByRole("button", { name: "dev" }));

    expect(await screen.findByText("dev commit", FIND)).toBeTruthy();
    expect(screen.queryByText("main commit")).toBeNull();
    expect(screen.getByRole("tab", { name: "Commits" }).dataset.state).toBe(
      "active",
    );
    await waitFor(() =>
      expect(
        commitCalls(load).some(([path]) => path.includes("branch=dev")),
      ).toBe(true),
    );
  });

  it("calls onNotFound without crashing when loading the project returns 404", async () => {
    const load = vi
      .fn()
      .mockRejectedValue(
        Object.assign(new Error("Not found"), { status: 404 }),
      );
    const onNotFound = vi.fn();

    render(
      <ProjectBuilds name="missing" load={load} onNotFound={onNotFound} />,
    );

    await waitFor(() => expect(onNotFound).toHaveBeenCalledTimes(1));
  });
});
