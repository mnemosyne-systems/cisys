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
import SchedulePanel from "./SchedulePanel";

afterEach(cleanup);

describe("SchedulePanel", () => {
  it("loads the schedule setting", async () => {
    const api = vi.fn(async () => ({ enabled: true }));
    render(<SchedulePanel api={api} />);

    await waitFor(() =>
      expect(screen.getByLabelText("Scheduled builds").checked).toBe(true),
    );
    expect(api).toHaveBeenCalledWith("/settings/schedules");
    expect(screen.getByText("Run project schedules")).toBeTruthy();
  });

  it("saves the toggle", async () => {
    const api = vi
      .fn()
      .mockResolvedValueOnce({ enabled: true })
      .mockResolvedValueOnce({ enabled: false });
    render(<SchedulePanel api={api} />);
    await waitFor(() =>
      expect(screen.getByLabelText("Scheduled builds").checked).toBe(true),
    );

    fireEvent.click(screen.getByLabelText("Scheduled builds"));
    fireEvent.submit(
      screen.getByLabelText("Save schedule settings").closest("form"),
    );

    await waitFor(() =>
      expect(api).toHaveBeenCalledWith(
        "/settings/schedules",
        expect.objectContaining({ method: "PUT" }),
      ),
    );
    expect(JSON.parse(api.mock.calls[1][1].body)).toEqual({ enabled: false });
    await screen.findByRole("status");
  });

  it("shows a server rejection", async () => {
    const api = vi
      .fn()
      .mockResolvedValueOnce({ enabled: false })
      .mockRejectedValueOnce(new Error("Only admins may change this setting"));
    render(<SchedulePanel api={api} />);
    await waitFor(() =>
      expect(screen.getByLabelText("Scheduled builds").checked).toBe(false),
    );

    fireEvent.submit(
      screen.getByLabelText("Save schedule settings").closest("form"),
    );

    await waitFor(() =>
      expect(screen.getByRole("alert").textContent).toContain(
        "Only admins may change this setting",
      ),
    );
  });
});
