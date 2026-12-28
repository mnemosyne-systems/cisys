/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

import React, { useState } from "react";
import {
  act,
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
  within,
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
    expect(screen.getByText("Actions")).toBeTruthy();
    const verify = screen.getByRole("button", {
      name: "Validate workflow for dev",
    });
    expect(verify.getAttribute("title")).toBe("Validate workflow for dev");
    expect(verify.textContent).toBe("");
    fireEvent.click(verify);
    expect(await screen.findByText(diagnostic, {}, FIND)).toBeTruthy();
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

  it("hides validation and actions column when the caller cannot start builds", async () => {
    render(<Harness load={projectLoad()} />);
    expect(await screen.findByText("No builds", {}, FIND)).toBeTruthy();
    expect(screen.queryByText("Actions")).toBeNull();
    expect(
      screen.queryByRole("button", { name: /Validate workflow/ }),
    ).toBeNull();
  });
});

describe("ProjectBuilds tabs", () => {
  it("does not fetch commits until the Commits tab is opened", async () => {
    const load = projectLoad();
    render(<Harness load={load} />);

    expect(await screen.findByText("No builds", {}, FIND)).toBeTruthy();
    expect(commitCalls(load)).toHaveLength(0);

    fireEvent.mouseDown(screen.getByRole("tab", { name: "Commits" }));
    expect(await screen.findByText("main commit", {}, FIND)).toBeTruthy();
    expect(commitCalls(load)).toHaveLength(1);
    expect(screen.getByRole("tab", { name: "Commits" }).dataset.state).toBe(
      "active",
    );
  });

  it("switches between the Builds and Commits tabs", async () => {
    const load = projectLoad();
    render(<Harness load={load} />);

    expect(await screen.findByText("No builds", {}, FIND)).toBeTruthy();
    fireEvent.mouseDown(screen.getByRole("tab", { name: "Commits" }));
    expect(await screen.findByText("main commit", {}, FIND)).toBeTruthy();
    fireEvent.mouseDown(screen.getByRole("tab", { name: "Builds" }));
    expect(await screen.findByText("No builds", {}, FIND)).toBeTruthy();
    expect(screen.getByRole("tab", { name: "Builds" }).dataset.state).toBe(
      "active",
    );
  });

  it("keeps the Commits tab when the branch changes and reloads its commits", async () => {
    const load = projectLoad();
    render(<Harness load={load} />);

    expect(await screen.findByText("No builds", {}, FIND)).toBeTruthy();
    fireEvent.mouseDown(screen.getByRole("tab", { name: "Commits" }));
    expect(await screen.findByText("main commit", {}, FIND)).toBeTruthy();

    fireEvent.click(screen.getByRole("button", { name: "dev" }));

    expect(await screen.findByText("dev commit", {}, FIND)).toBeTruthy();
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

function build(number, branch = "main") {
  return { id: number, number, branch, status: "PASSED" };
}

describe("ProjectBuilds history", () => {
  it("applies dates to refresh and older requests and resets the cursor on changes", async () => {
    const baseLoad = projectLoad();
    const load = vi.fn(async (path) => {
      const data = await baseLoad(path);
      if (!data.project) return data;
      const params = new URL(path, "http://localhost").searchParams;
      if (!params.has("from")) return { ...data, builds: [build(90)] };
      const branch = params.get("branch");
      if (params.get("to")) return data;
      if (branch === "dev") return { ...data, builds: [build(10, "dev")] };
      return params.has("before")
        ? { ...data, builds: [build(2)], nextBefore: null }
        : { ...data, builds: [build(3)], nextBefore: 3 };
    });
    render(<Harness load={load} />);
    await screen.findByRole("link", { name: "#90" }, FIND);
    const from = screen.getByLabelText("From");
    const to = screen.getByLabelText("To");
    fireEvent.change(from, { target: { value: "2026-03-08" } });
    await screen.findByRole("link", { name: "#3" }, FIND);
    const calls = () =>
      load.mock.calls
        .map(([path]) => new URL(path, "http://localhost").searchParams)
        .filter((params) => params.get("from") === "2026-03-08");
    expect(calls()[0].get("timeZone")).toBe(
      Intl.DateTimeFormat().resolvedOptions().timeZone,
    );
    fireEvent.click(screen.getByRole("button", { name: "Load more" }));
    await screen.findByRole("link", { name: "#2" }, FIND);
    expect(calls().at(-1).get("before")).toBe("3");
    const count = calls().length;
    fireEvent(document, new Event("visibilitychange"));
    await waitFor(() => expect(calls()).toHaveLength(count + 1));
    expect(calls().at(-1).has("before")).toBe(false);
    expect(screen.getByRole("link", { name: "#2" })).toBeTruthy();

    fireEvent.click(screen.getByRole("button", { name: "dev" }));
    await screen.findByRole("link", { name: "#10" }, FIND);
    expect(screen.queryByRole("link", { name: "#2" })).toBeNull();
    expect(calls().at(-1).get("branch")).toBe("dev");
    expect(calls().at(-1).has("before")).toBe(false);

    fireEvent.change(to, { target: { value: "2026-03-07" } });
    expect(screen.getByRole("alert").textContent).toBe(
      "From must be on or before To.",
    );
    expect(calls().at(-1).has("to")).toBe(false);
    fireEvent.change(to, { target: { value: "2026-03-08" } });
    await screen.findByText("No builds match this date range.", {}, FIND);
    expect(calls().at(-1).get("to")).toBe("2026-03-08");
    fireEvent.click(screen.getByRole("button", { name: "Clear date filter" }));
    await screen.findByRole("link", { name: "#90" }, FIND);
    expect(from.value).toBe("");
    expect(to.value).toBe("");
  });

  it("makes a refresh gap pageable after the older history was exhausted", async () => {
    const baseLoad = projectLoad();
    let latest = Array.from({ length: 50 }, (_, i) => build(51 - i));
    const load = vi.fn(async (path) => {
      const page = await baseLoad(path);
      if (path === "/project-pages/demo?branch=main") {
        return { ...page, builds: latest, nextBefore: latest.at(-1).number };
      }
      if (path === "/project-pages/demo?branch=main&before=2") {
        return { ...page, builds: [build(1)], nextBefore: null };
      }
      if (path === "/project-pages/demo?branch=main&before=53") {
        return {
          ...page,
          builds: Array.from({ length: 50 }, (_, i) => build(52 - i)),
          nextBefore: 3,
        };
      }
      return page;
    });
    render(<Harness load={load} />);

    const button = { name: "Load more" };
    const chevron = await screen.findByRole("button", button, FIND);
    expect(chevron.getAttribute("title")).toBe("Load more");
    fireEvent.click(chevron);
    expect(await screen.findByRole("link", { name: "#1" }, FIND)).toBeTruthy();
    expect(screen.queryByRole("button", button)).toBeNull();

    latest = Array.from({ length: 50 }, (_, i) => build(102 - i));
    fireEvent(document, new Event("visibilitychange"));
    expect(
      await screen.findByRole("link", { name: "#102" }, FIND),
    ).toBeTruthy();
    expect(screen.getByRole("link", { name: "#1" })).toBeTruthy();
    fireEvent.click(screen.getByRole("button", button));
    expect(await screen.findByRole("link", { name: "#52" }, FIND)).toBeTruthy();
    expect(screen.getAllByRole("link", { name: "#51" })).toHaveLength(1);
    expect(screen.getByRole("link", { name: "#1" })).toBeTruthy();
    expect(screen.queryByRole("button", button)).toBeNull();
  });

  it("keeps a refreshed build status after the build leaves the latest page", async () => {
    const baseLoad = projectLoad();
    let latest = [{ ...build(51), status: "RUNNING" }, build(2)];
    const load = vi.fn(async (path) => {
      const page = await baseLoad(path);
      if (path === "/project-pages/demo?branch=main") {
        return { ...page, builds: latest, nextBefore: latest.at(-1).number };
      }
      if (path === "/project-pages/demo?branch=main&before=2") {
        return { ...page, builds: [build(1)], nextBefore: null };
      }
      return page;
    });
    render(<Harness load={load} />);
    const row = () => within(screen.getByRole("row", { name: /#51\b/ }));

    fireEvent.click(
      await screen.findByRole("button", { name: "Load more" }, FIND),
    );
    expect(await screen.findByRole("link", { name: "#1" }, FIND)).toBeTruthy();
    expect(row().getByRole("img", { name: "Build Running" })).toBeTruthy();

    latest = [build(52), build(51)];
    fireEvent(document, new Event("visibilitychange"));
    expect(await screen.findByRole("link", { name: "#52" }, FIND)).toBeTruthy();
    expect(row().getByRole("img", { name: "Build Passed" })).toBeTruthy();

    latest = [build(53), build(52)];
    fireEvent(document, new Event("visibilitychange"));
    expect(await screen.findByRole("link", { name: "#53" }, FIND)).toBeTruthy();
    expect(row().getByRole("img", { name: "Build Passed" })).toBeTruthy();
  });

  it("opens an older pinned build after refreshing the latest page", async () => {
    const baseLoad = projectLoad();
    let latest = [build(51), build(50), build(2)];
    const load = vi.fn(async (path) => {
      const page = await baseLoad(path);
      if (path === "/project-pages/demo?branch=main") {
        return { ...page, builds: latest, nextBefore: latest.at(-1).number };
      }
      if (path === "/project-pages/demo?branch=main&before=2") {
        return {
          ...page,
          builds: [{ ...build(1), pinned: true }],
          nextBefore: null,
        };
      }
      return page;
    });
    const onOpenBuild = vi.fn();
    render(<Harness load={load} onOpenBuild={onOpenBuild} />);

    fireEvent.click(
      await screen.findByRole("button", { name: "Load more" }, FIND),
    );
    expect(await screen.findByRole("link", { name: "#1" }, FIND)).toBeTruthy();
    expect(screen.getByRole("img", { name: "Pinned" })).toBeTruthy();

    latest = [build(52), build(51), build(50)];
    fireEvent(document, new Event("visibilitychange"));
    expect(await screen.findByRole("link", { name: "#52" }, FIND)).toBeTruthy();
    expect(screen.getAllByRole("link", { name: "#51" })).toHaveLength(1);
    expect(screen.getByRole("link", { name: "#2" })).toBeTruthy();
    expect(screen.queryByRole("button", { name: "Load more" })).toBeNull();

    fireEvent.click(screen.getByRole("link", { name: "#1" }));
    expect(onOpenBuild).toHaveBeenCalledWith("demo", "main", 1);
  });

  it("removes retained-history rows omitted by a complete refresh and keeps the pinned link", async () => {
    const baseLoad = projectLoad();
    const pinned = { ...build(1), pinned: true };
    let latest = { builds: [build(51), build(3)], nextBefore: 3 };
    const load = vi.fn(async (path) => {
      const page = await baseLoad(path);
      if (path === "/project-pages/demo?branch=main")
        return { ...page, ...latest };
      if (path === "/project-pages/demo?branch=main&before=3")
        return { ...page, builds: [build(2), pinned], nextBefore: null };
      return page;
    });
    const onOpenBuild = vi.fn();
    render(<Harness load={load} onOpenBuild={onOpenBuild} />);
    fireEvent.click(
      await screen.findByRole("button", { name: "Load more" }, FIND),
    );
    await screen.findByRole("link", { name: "#1" }, FIND);
    expect(screen.getByRole("link", { name: "#2" })).toBeTruthy();

    latest = { builds: [build(52), pinned], nextBefore: null };
    fireEvent(document, new Event("visibilitychange"));
    await screen.findByRole("link", { name: "#52" }, FIND);
    expect(screen.queryByRole("link", { name: "#2" })).toBeNull();
    expect(screen.queryByRole("link", { name: "#51" })).toBeNull();
    expect(screen.getByRole("img", { name: "Pinned" })).toBeTruthy();
    fireEvent.click(screen.getByRole("link", { name: "#1" }));
    expect(onOpenBuild).toHaveBeenCalledWith("demo", "main", 1);

    latest = { builds: [], nextBefore: null };
    fireEvent(document, new Event("visibilitychange"));
    await screen.findByText("No builds", {}, FIND);
    expect(screen.queryByRole("link", { name: "#1" })).toBeNull();
    expect(screen.queryByRole("button", { name: "Load more" })).toBeNull();
  });

  it.each([null, 2])(
    "reconciles a late older page after refreshing to cursor %s",
    async (nextBefore) => {
      const baseLoad = projectLoad();
      let finishOlderPage;
      const olderPage = new Promise((resolve) => {
        finishOlderPage = resolve;
      });
      let latest = { builds: [build(51), build(5)], nextBefore: 5 };
      const load = vi.fn(async (path) => {
        const page = await baseLoad(path);
        if (path === "/project-pages/demo?branch=main")
          return { ...page, ...latest };
        if (path === "/project-pages/demo?branch=main&before=5")
          return olderPage;
        return page;
      });
      render(<Harness load={load} />);
      fireEvent.click(
        await screen.findByRole("button", { name: "Load more" }, FIND),
      );

      latest = {
        builds: nextBefore ? [build(52), build(2)] : [build(52)],
        nextBefore,
      };
      fireEvent(document, new Event("visibilitychange"));
      await screen.findByRole("link", { name: "#52" }, FIND);
      await act(async () => {
        finishOlderPage({
          builds: [build(4), build(2), build(1)],
          nextBefore: null,
        });
      });
      expect(screen.queryByRole("link", { name: "#4" })).toBeNull();
      if (nextBefore) {
        expect(screen.getByRole("link", { name: "#2" })).toBeTruthy();
        expect(screen.getByRole("link", { name: "#1" })).toBeTruthy();
      } else {
        expect(screen.queryByRole("link", { name: "#1" })).toBeNull();
      }
      expect(screen.queryByRole("button", { name: "Load more" })).toBeNull();
    },
  );

  it("resets the cursor and discards a late page when switching branches", async () => {
    const baseLoad = projectLoad();
    let finishOlderPage;
    const olderPage = new Promise((resolve) => {
      finishOlderPage = resolve;
    });
    const load = vi.fn(async (path) => {
      const page = await baseLoad(path);
      if (path === "/project-pages/demo?branch=main") {
        return { ...page, builds: [build(51)], nextBefore: 51 };
      }
      if (path === "/project-pages/demo?branch=main&before=51") {
        return olderPage;
      }
      if (path === "/project-pages/demo?branch=dev") {
        return { ...page, builds: [build(52, "dev")], nextBefore: null };
      }
      return page;
    });
    render(<Harness load={load} />);

    fireEvent.click(
      await screen.findByRole("button", { name: "Load more" }, FIND),
    );
    await waitFor(() =>
      expect(load).toHaveBeenCalledWith(
        "/project-pages/demo?branch=main&before=51",
      ),
    );
    fireEvent.click(screen.getByRole("button", { name: "dev" }));
    expect(await screen.findByRole("link", { name: "#52" }, FIND)).toBeTruthy();

    await act(async () => {
      finishOlderPage({ builds: [build(1)], nextBefore: 1 });
    });
    expect(screen.queryByRole("link", { name: "#1" })).toBeNull();
    expect(screen.queryByRole("button", { name: "Load more" })).toBeNull();
  });
});
