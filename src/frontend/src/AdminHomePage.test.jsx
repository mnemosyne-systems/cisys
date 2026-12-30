/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

import React from "react";
import "./i18n";
import { cleanup, fireEvent, render, screen } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import AdminHomePage from "./AdminHomePage";

afterEach(cleanup);

const summary = {
  projects: 3,
  teams: 1,
  users: 12,
  images: 2,
  running: 1,
  queued: 4,
  builds: 120,
  auditEvents: 57,
  articles: 5,
  builders: 2,
};

const chapters = [{ slug: "intro" }, { slug: "builds" }];

function renderPage(api = vi.fn().mockResolvedValue(summary), handlers = {}) {
  render(
    <AdminHomePage
      api={api}
      onGo={handlers.onGo ?? vi.fn()}
      onOpenManual={handlers.onOpenManual ?? vi.fn()}
      onOpenArticles={handlers.onOpenArticles ?? vi.fn()}
      chapters={chapters}
    />,
  );
  return api;
}

describe("AdminHomePage", () => {
  it("shows one tile per administration area with its figure", async () => {
    const api = renderPage();

    expect(
      screen.getByRole("heading", { name: "Administration" }),
    ).toBeTruthy();
    expect(await screen.findByText("12 users · 1 team")).toBeTruthy();
    expect(api).toHaveBeenCalledWith("/home/admin");
    for (const name of [
      "Projects",
      "Images",
      "Users",
      "Audit",
      "Queue",
      "Builders",
      "Reports",
      "Settings",
      "Articles",
      "Manual",
    ])
      expect(
        screen.getByRole("link", { name: new RegExp(`^${name}`) }),
      ).toBeTruthy();
    expect(screen.getByText("1 running · 4 queued")).toBeTruthy();
    expect(screen.getByText("120 builds")).toBeTruthy();
    expect(screen.getByText("3 projects")).toBeTruthy();
    expect(screen.getByText("2 images")).toBeTruthy();
    expect(screen.getByText("57 events")).toBeTruthy();
    expect(screen.getByText("2 builders")).toBeTruthy();
    expect(screen.getByText("5 articles")).toBeTruthy();
    expect(screen.getByRole("link", { name: /^Settings/ }).textContent).toBe(
      "Settings",
    );
    expect(screen.getByText("2 chapters")).toBeTruthy();
  });

  it("uses the singular for one and keeps a zero", async () => {
    renderPage(
      vi.fn().mockResolvedValue({ ...summary, builders: 1, articles: 0 }),
    );
    expect(await screen.findByText("1 builder")).toBeTruthy();
    expect(screen.getByText("0 articles")).toBeTruthy();
  });

  it("leaves out the user count when the directory is down", async () => {
    renderPage(vi.fn().mockResolvedValue({ ...summary, users: null }));
    expect(await screen.findByText("1 team")).toBeTruthy();
  });

  it("opens the areas in the app", async () => {
    const onGo = vi.fn();
    const onOpenManual = vi.fn();
    const onOpenArticles = vi.fn();
    renderPage(undefined, { onGo, onOpenManual, onOpenArticles });
    await screen.findByText("120 builds");

    fireEvent.click(screen.getByRole("link", { name: /^Queue/ }));
    expect(onGo).toHaveBeenCalledWith("queue");
    fireEvent.click(screen.getByRole("link", { name: /^Builders/ }));
    expect(onGo).toHaveBeenCalledWith("builders");
    fireEvent.click(screen.getByRole("link", { name: /^Manual/ }));
    expect(onOpenManual).toHaveBeenCalledWith("intro");
    fireEvent.click(screen.getByRole("link", { name: /^Articles/ }));
    expect(onOpenArticles).toHaveBeenCalled();
  });

  it.each([{ ctrlKey: true }, { metaKey: true }])(
    "lets the browser handle a modified activation (%j)",
    async (modifier) => {
      const onGo = vi.fn();
      renderPage(undefined, { onGo });
      const queue = await screen.findByRole("link", { name: /^Queue/ });

      expect(fireEvent.click(queue, modifier)).toBe(true);
      expect(onGo).not.toHaveBeenCalled();
    },
  );

  it("still links every area when the figures cannot be loaded", async () => {
    renderPage(vi.fn().mockRejectedValue(new Error("Request failed")));
    expect((await screen.findByRole("alert")).textContent).toBe(
      "Request failed",
    );
    expect(screen.getAllByRole("link").length).toBe(10);
  });
});
