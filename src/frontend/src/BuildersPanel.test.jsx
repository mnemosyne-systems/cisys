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
import BuildersPanel from "./BuildersPanel";

afterEach(cleanup);

const builders = [
  {
    id: 1,
    name: "builder-a",
    status: "ONLINE",
    slots: 2,
    runningBuilds: 1,
    version: "1.2.3",
    lastSeenAt: "2026-01-02T03:04:05Z",
    createdAt: "2026-01-01T03:04:05Z",
    revokedAt: null,
  },
  {
    id: 2,
    name: "builder-b",
    status: "OFFLINE",
    slots: 1,
    runningBuilds: 0,
    version: null,
    lastSeenAt: "2026-01-01T03:04:05Z",
    createdAt: "2026-01-01T03:04:05Z",
    revokedAt: null,
  },
];

function panelApi(overrides = {}) {
  return vi.fn(async (path, opts = {}) => {
    if (overrides[path]) return overrides[path](opts);
    if (path === "/builders" && !opts.method) return builders;
    throw new Error(`unexpected ${opts.method || "GET"} ${path}`);
  });
}

describe("BuildersPanel", () => {
  it("lists builders with their status and used slots", async () => {
    render(<BuildersPanel api={panelApi()} />);

    expect(await screen.findByText("builder-a")).toBeTruthy();
    expect(screen.getByText("builder-b")).toBeTruthy();
    expect(screen.getByText("ONLINE")).toBeTruthy();
    expect(screen.getByText("1 / 2")).toBeTruthy();
  });

  it("creates a builder and shows its enrolment token once", async () => {
    const api = panelApi({
      "/builders": (opts) =>
        opts.method === "POST"
          ? {
              id: 3,
              name: "builder-c",
              status: "PENDING",
              slots: 1,
              enrolmentToken: "tok-123",
            }
          : builders,
    });
    render(<BuildersPanel api={api} />);
    await screen.findByText("builder-a");

    fireEvent.click(screen.getByRole("button", { name: "Add builder" }));
    fireEvent.change(screen.getByLabelText("Name"), {
      target: { value: "builder-c" },
    });
    fireEvent.change(screen.getByLabelText("Slots"), {
      target: { value: "1" },
    });
    fireEvent.click(screen.getByRole("button", { name: "Create builder" }));

    expect(await screen.findByText("tok-123")).toBeTruthy();
    expect(api).toHaveBeenCalledWith("/builders", {
      method: "POST",
      body: JSON.stringify({ name: "builder-c", slots: 1 }),
    });

    fireEvent.click(screen.getByRole("button", { name: "Done" }));
    await waitFor(() => expect(screen.queryByText("tok-123")).toBeNull());
  });

  it("drains a builder after confirmation", async () => {
    const api = panelApi({
      "/builders/1/drain": () => ({ ...builders[0], status: "DRAINING" }),
    });
    render(<BuildersPanel api={api} />);
    fireEvent.click(await screen.findByLabelText("Drain builder-a"));
    fireEvent.click(await screen.findByRole("button", { name: "Drain" }));

    await waitFor(() =>
      expect(api).toHaveBeenCalledWith("/builders/1/drain", {
        method: "POST",
      }),
    );
  });

  it("deletes a builder after confirmation", async () => {
    const api = panelApi({
      "/builders/2": () => null,
    });
    render(<BuildersPanel api={api} />);
    fireEvent.click(await screen.findByLabelText("Delete builder-b"));
    fireEvent.click(await screen.findByRole("button", { name: "Delete" }));

    await waitFor(() =>
      expect(api).toHaveBeenCalledWith("/builders/2", { method: "DELETE" }),
    );
  });

  it("shows the server error when creation fails", async () => {
    const api = panelApi({
      "/builders": (opts) => {
        if (opts.method === "POST")
          throw Object.assign(new Error("A builder with this name exists"), {
            status: 409,
          });
        return builders;
      },
    });
    render(<BuildersPanel api={api} />);
    await screen.findByText("builder-a");

    fireEvent.click(screen.getByRole("button", { name: "Add builder" }));
    fireEvent.change(screen.getByLabelText("Name"), {
      target: { value: "builder-a" },
    });
    fireEvent.click(screen.getByRole("button", { name: "Create builder" }));

    expect(
      await screen.findByText("A builder with this name exists"),
    ).toBeTruthy();
  });
});
