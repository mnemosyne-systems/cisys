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
import ProfilePage from "./ProfilePage";

afterEach(cleanup);

const user = { username: "alice" };

describe("ProfilePage", () => {
  it("loads and renders account info and all three notification toggles", async () => {
    const api = vi.fn(async () => ({
      myBuilds: false,
      buildComments: false,
      otherBuilds: false,
      emailConfigured: true,
    }));
    render(<ProfilePage api={api} user={user} role="Member" />);

    expect(screen.getByText("Member")).toBeTruthy();
    expect(screen.getByText("Signed in as alice")).toBeTruthy();
    await waitFor(() =>
      expect(screen.getByLabelText("My builds").checked).toBe(false),
    );
    expect(screen.getByLabelText("Build comments").checked).toBe(false);
    expect(screen.getByLabelText("Other builds in my projects").checked).toBe(
      false,
    );
    expect(api).toHaveBeenCalledWith("/profile/notifications");
    expect(
      screen.getByText("Email me when a build I started passes or fails"),
    ).toBeTruthy();
    expect(
      screen.getByText(
        "Email me when someone comments on a build I started or commented on",
      ),
    ).toBeTruthy();
    expect(
      screen.getByText(
        "Email me when any other build in my projects passes or fails",
      ),
    ).toBeTruthy();
    expect(
      screen.queryByText(/Email delivery is not configured on this server/),
    ).toBeNull();
  });

  it("saves all three notification toggles", async () => {
    const api = vi
      .fn()
      .mockResolvedValueOnce({
        myBuilds: false,
        buildComments: false,
        otherBuilds: false,
        emailConfigured: true,
      })
      .mockResolvedValueOnce({
        myBuilds: true,
        buildComments: true,
        otherBuilds: true,
        emailConfigured: true,
      });
    render(<ProfilePage api={api} user={user} role="Lead" />);

    await waitFor(() =>
      expect(screen.getByLabelText("My builds").checked).toBe(false),
    );

    fireEvent.click(screen.getByLabelText("My builds"));
    fireEvent.click(screen.getByLabelText("Build comments"));
    fireEvent.click(screen.getByLabelText("Other builds in my projects"));
    fireEvent.submit(
      screen.getByLabelText("Save notification preferences").closest("form"),
    );

    await waitFor(() =>
      expect(api).toHaveBeenCalledWith(
        "/profile/notifications",
        expect.objectContaining({ method: "PUT" }),
      ),
    );
    expect(JSON.parse(api.mock.calls[1][1].body)).toEqual({
      myBuilds: true,
      buildComments: true,
      otherBuilds: true,
    });
    expect(screen.getByLabelText("My builds").checked).toBe(true);
    expect(screen.getByLabelText("Build comments").checked).toBe(true);
    expect(screen.getByLabelText("Other builds in my projects").checked).toBe(
      true,
    );
    expect((await screen.findByRole("status")).textContent).toContain(
      "Notification preferences saved.",
    );
  });

  it("toggles buildComments independently of the build toggles", async () => {
    const api = vi
      .fn()
      .mockResolvedValueOnce({
        myBuilds: false,
        buildComments: false,
        otherBuilds: false,
        emailConfigured: true,
      })
      .mockResolvedValueOnce({
        myBuilds: false,
        buildComments: true,
        otherBuilds: false,
        emailConfigured: true,
      });
    render(<ProfilePage api={api} user={user} role="Member" />);

    await waitFor(() =>
      expect(screen.getByLabelText("Build comments").checked).toBe(false),
    );

    fireEvent.click(screen.getByLabelText("Build comments"));
    fireEvent.submit(
      screen.getByLabelText("Save notification preferences").closest("form"),
    );

    await waitFor(() =>
      expect(api).toHaveBeenCalledWith(
        "/profile/notifications",
        expect.objectContaining({ method: "PUT" }),
      ),
    );
    expect(JSON.parse(api.mock.calls[1][1].body)).toEqual({
      myBuilds: false,
      buildComments: true,
      otherBuilds: false,
    });
    expect(screen.getByLabelText("My builds").checked).toBe(false);
    expect(screen.getByLabelText("Build comments").checked).toBe(true);
    expect(screen.getByLabelText("Other builds in my projects").checked).toBe(
      false,
    );
  });

  it("toggles otherBuilds independently of myBuilds", async () => {
    const api = vi
      .fn()
      .mockResolvedValueOnce({
        myBuilds: false,
        buildComments: false,
        otherBuilds: false,
        emailConfigured: true,
      })
      .mockResolvedValueOnce({
        myBuilds: false,
        buildComments: false,
        otherBuilds: true,
        emailConfigured: true,
      });
    render(<ProfilePage api={api} user={user} role="Member" />);

    await waitFor(() =>
      expect(screen.getByLabelText("Other builds in my projects").checked).toBe(
        false,
      ),
    );

    fireEvent.click(screen.getByLabelText("Other builds in my projects"));
    fireEvent.submit(
      screen.getByLabelText("Save notification preferences").closest("form"),
    );

    await waitFor(() =>
      expect(api).toHaveBeenCalledWith(
        "/profile/notifications",
        expect.objectContaining({ method: "PUT" }),
      ),
    );
    expect(JSON.parse(api.mock.calls[1][1].body)).toEqual({
      myBuilds: false,
      buildComments: false,
      otherBuilds: true,
    });
    expect(screen.getByLabelText("My builds").checked).toBe(false);
    expect(screen.getByLabelText("Build comments").checked).toBe(false);
    expect(screen.getByLabelText("Other builds in my projects").checked).toBe(
      true,
    );
  });

  it("shows a server error when saving fails", async () => {
    const api = vi
      .fn()
      .mockResolvedValueOnce({
        myBuilds: false,
        buildComments: false,
        otherBuilds: false,
        emailConfigured: true,
      })
      .mockRejectedValueOnce(new Error("Request failed (500)"));
    render(<ProfilePage api={api} user={user} role="Member" />);

    await waitFor(() =>
      expect(screen.getByLabelText("My builds").checked).toBe(false),
    );

    fireEvent.submit(
      screen.getByLabelText("Save notification preferences").closest("form"),
    );

    await waitFor(() =>
      expect(screen.getByRole("alert").textContent).toContain(
        "Request failed (500)",
      ),
    );
  });

  it("shows an informational note when email delivery is not configured", async () => {
    const api = vi.fn(async () => ({
      myBuilds: false,
      buildComments: false,
      otherBuilds: false,
      emailConfigured: false,
    }));
    render(<ProfilePage api={api} user={user} role="Member" />);

    await waitFor(() =>
      expect(screen.getByLabelText("My builds").checked).toBe(false),
    );
    expect(screen.getByLabelText("Build comments").checked).toBe(false);
    expect(screen.getByLabelText("Other builds in my projects").checked).toBe(
      false,
    );
    expect(
      screen.getByText(/Email delivery is not configured on this server/),
    ).toBeTruthy();
  });
});
