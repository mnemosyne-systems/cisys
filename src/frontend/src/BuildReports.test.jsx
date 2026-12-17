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
import BuildReports from "./BuildReports";

afterEach(cleanup);

describe("BuildReports", () => {
  it("shows nothing when the build has no reports", async () => {
    const load = vi.fn().mockResolvedValue([]);
    const { container } = render(
      <BuildReports name="p" buildId={1} load={load} />,
    );
    await waitFor(() =>
      expect(load).toHaveBeenCalledWith("/project-pages/p/builds/1/reports"),
    );
    expect(container.innerHTML).toBe("");
  });

  it("shows a text report and puts an HTML report in a sandboxed frame", async () => {
    const load = vi.fn().mockResolvedValue([
      {
        type: "list",
        name: "List",
        format: "TEXT",
        content: "  README.md\n",
        truncated: false,
      },
      {
        type: "wile",
        name: "Wile",
        format: "HTML",
        content: "<video></video>",
        truncated: true,
      },
    ]);
    render(<BuildReports name="p" buildId={1} load={load} />);
    expect(await screen.findByRole("tab", { name: "List" })).toBeTruthy();
    expect(screen.getByText("README.md")).toBeTruthy();
    fireEvent.mouseDown(screen.getByRole("tab", { name: "Wile" }));
    fireEvent.click(screen.getByRole("tab", { name: "Wile" }));
    const frame = await screen.findByTitle("Wile");
    expect(frame.getAttribute("sandbox")).toBe("");
    expect(frame.getAttribute("srcdoc")).toBe("<video></video>");
    expect(
      screen.getByText("The report was cut at its size limit."),
    ).toBeTruthy();
  });

  it("shows the exit code of an advisory report", async () => {
    const load = vi.fn().mockResolvedValue([
      {
        type: "orangu",
        name: "Review",
        format: "TEXT",
        content: "## Review\nrejected\n",
        truncated: false,
        exitCode: 1,
      },
    ]);
    render(<BuildReports name="p" buildId={1} load={load} />);
    expect(await screen.findByText("## Review rejected")).toBeTruthy();
    expect(
      screen.getByText("The report program exited with code 1."),
    ).toBeTruthy();
  });

  it("does not show an exit code for a successful report", async () => {
    const load = vi.fn().mockResolvedValue([
      {
        type: "list",
        name: "List",
        format: "TEXT",
        content: "README.md",
        truncated: false,
        exitCode: 0,
      },
    ]);
    render(<BuildReports name="p" buildId={1} load={load} />);
    expect(await screen.findByText("README.md")).toBeTruthy();
    expect(
      screen.queryByText(/The report program exited with code/),
    ).toBeNull();
  });

  it("clears previous reports and errors when switching builds", async () => {
    const list = [
      {
        type: "list",
        name: "List",
        format: "TEXT",
        content: "README.md",
        truncated: false,
      },
    ];
    let resolveSecond;
    const load = vi.fn((path) => {
      if (path === "/project-pages/p/builds/1/reports") {
        return Promise.resolve(list);
      }
      if (path === "/project-pages/p/builds/2/reports") {
        return new Promise((resolve) => {
          resolveSecond = resolve;
        });
      }
      if (path === "/project-pages/p/builds/3/reports") {
        return Promise.reject(
          Object.assign(new Error("Server error"), { status: 500 }),
        );
      }
      return Promise.resolve([]);
    });

    const { rerender } = render(
      <BuildReports name="p" buildId={1} load={load} />,
    );
    expect(await screen.findByRole("tab", { name: "List" })).toBeTruthy();

    rerender(<BuildReports name="p" buildId={2} load={load} />);
    expect(screen.queryByRole("tab", { name: "List" })).toBeNull();

    resolveSecond([]);
    await waitFor(() =>
      expect(load).toHaveBeenCalledWith("/project-pages/p/builds/2/reports"),
    );
    expect(screen.queryByRole("tab", { name: "List" })).toBeNull();

    rerender(<BuildReports name="p" buildId={3} load={load} />);
    expect(await screen.findByRole("alert")).toBeTruthy();

    rerender(<BuildReports name="p" buildId={4} load={load} />);
    await waitFor(() =>
      expect(load).toHaveBeenCalledWith("/project-pages/p/builds/4/reports"),
    );
    expect(screen.queryByRole("alert")).toBeNull();
  });
});
