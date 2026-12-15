/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

import React from "react";
import "./i18n";
import {
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
} from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import HomePage from "./HomePage";

afterEach(cleanup);

const home = {
  counts: { projects: 2, running: 1, queued: 0, failing: 1 },
  projects: [
    {
      id: 1,
      name: "alpha",
      privateRepository: false,
      effectiveRole: "LEAD",
      lastBuild: {
        id: 10,
        number: 3,
        status: "FAILED",
        branch: "main",
        finishedAt: "2026-12-01T10:00:30Z",
      },
      running: 1,
      queued: 0,
    },
    {
      id: 2,
      name: "beta",
      privateRepository: true,
      effectiveRole: null,
      lastBuild: null,
      running: 0,
      queued: 0,
    },
  ],
  builds: [
    {
      id: 10,
      number: 3,
      projectId: 1,
      projectName: "alpha",
      status: "FAILED",
      branch: "main",
      trigger: "MANUAL",
      revision: "0123456789abcdef",
      startedAt: "2026-12-01T10:00:00Z",
      finishedAt: "2026-12-01T10:00:30Z",
    },
  ],
};

describe("HomePage", () => {
  it("renders the counts, the projects and the recent builds", async () => {
    const api = vi.fn(async () => home);
    render(<HomePage api={api} />);

    await waitFor(() =>
      expect(screen.getAllByRole("link", { name: "alpha" }).length).toBe(2),
    );
    expect(api).toHaveBeenCalledWith("/home");
    for (const link of screen.getAllByRole("link", { name: "alpha" })) {
      expect(link.getAttribute("href")).toBe("/alpha/");
    }
    expect(
      screen.getByRole("link", { name: "beta" }).getAttribute("href"),
    ).toBe("/beta/");

    // The project's last build and the recent build list both link to build 10.
    const buildLinks = screen.getAllByRole("link", { name: "#3" });
    expect(buildLinks).toHaveLength(2);
    expect(buildLinks[0].getAttribute("href")).toBe("/alpha/main/build/10");

    expect(screen.getByText("My projects")).toBeTruthy();
    expect(screen.getByText("Recent builds")).toBeTruthy();
    expect(screen.getByText("Lead")).toBeTruthy();
    expect(screen.getAllByLabelText("Build Failed")).toHaveLength(2);
    expect(screen.getByText("No builds")).toBeTruthy();
    // beta is private and alpha is public, so the badge follows the project.
    expect(screen.getByText("Private")).toBeTruthy();
  });

  it("navigates inside the app instead of reloading the page", async () => {
    const api = vi.fn(async () => home);
    const onOpenProject = vi.fn();
    const onOpenBuild = vi.fn();
    render(
      <HomePage
        api={api}
        onOpenProject={onOpenProject}
        onOpenBuild={onOpenBuild}
      />,
    );

    await waitFor(() =>
      expect(screen.getAllByRole("link", { name: "alpha" }).length).toBe(2),
    );

    const [projectsTableLink, buildsTableLink] = screen.getAllByRole("link", {
      name: "alpha",
    });
    fireEvent.click(projectsTableLink);
    fireEvent.click(buildsTableLink);
    expect(onOpenProject).toHaveBeenCalledTimes(2);
    expect(onOpenProject).toHaveBeenCalledWith("alpha");

    const [lastBuildLink, recentBuildLink] = screen.getAllByRole("link", {
      name: "#3",
    });
    fireEvent.click(lastBuildLink);
    fireEvent.click(recentBuildLink);
    expect(onOpenBuild).toHaveBeenCalledTimes(2);
    expect(onOpenBuild).toHaveBeenCalledWith("alpha", "main", 10);
  });

  it("shows the empty state when the user has no projects", async () => {
    const api = vi.fn(async () => ({
      counts: { projects: 0, running: 0, queued: 0, failing: 0 },
      projects: [],
      builds: [],
    }));
    render(<HomePage api={api} />);

    await waitFor(() =>
      expect(
        screen.getByText("You are not a member of any project yet."),
      ).toBeTruthy(),
    );
    expect(screen.getByText("No builds yet.")).toBeTruthy();
  });

  it("shows the error when the request fails", async () => {
    const api = vi.fn(async () => {
      throw new Error("Unable to load");
    });
    render(<HomePage api={api} />);

    await waitFor(() =>
      expect(screen.getByRole("alert").textContent).toBe("Unable to load"),
    );
  });
});
