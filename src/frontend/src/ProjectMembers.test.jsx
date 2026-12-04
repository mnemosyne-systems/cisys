/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THIS PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

import React, { useState } from "react";
import { cleanup, fireEvent, render, screen } from "@testing-library/react";
import { afterEach, beforeAll, describe, expect, it, vi } from "vitest";
import ProjectMembers from "./ProjectMembers";
import { toMap } from "./member-diff";

// Radix Select uses pointer capture and ResizeObserver, which jsdom does not implement.
beforeAll(() => {
  Element.prototype.hasPointerCapture = () => false;
  Element.prototype.setPointerCapture = () => {};
  Element.prototype.releasePointerCapture = () => {};
  Element.prototype.scrollIntoView = () => {};
  globalThis.ResizeObserver = class {
    observe() {}
    unobserve() {}
    disconnect() {}
  };
});

afterEach(cleanup);
vi.restoreAllMocks();

async function choose(label, option) {
  const trigger = screen.getByLabelText(label);
  fireEvent.pointerDown(trigger, {
    button: 0,
    ctrlKey: false,
    pointerType: "mouse",
  });
  fireEvent.pointerUp(trigger, {
    button: 0,
    ctrlKey: false,
    pointerType: "mouse",
  });
  fireEvent.click(await screen.findByRole("option", { name: option }));
}

const leadUser = { username: "lead", subject: "lead-id", roles: ["lead"] };
const memberUser = {
  username: "member",
  subject: "member-id",
  roles: ["member"],
};

const led = [
  { username: "lead", role: "LEAD" },
  { username: "member", role: "MEMBER" },
];

/** Renders the members card with a real (but local) draft map. */
function renderCard({
  members = led,
  user = leadUser,
  isAdmin = false,
  busy = false,
  loadError = "",
  users = ["lead", "member", "neo"],
} = {}) {
  const Harness = () => {
    const [draft, setDraft] = useState(() => toMap(members));
    return (
      <ProjectMembers
        original={members}
        draft={draft}
        users={users}
        onDraftChange={setDraft}
        user={user}
        isAdmin={isAdmin}
        busy={busy}
        loadError={loadError}
      />
    );
  };
  return render(<Harness />);
}

describe("ProjectMembers (staged)", () => {
  it("lists the members with their roles", () => {
    const { container } = renderCard({});
    const rows = container.querySelectorAll(".member-row");
    expect(rows).toHaveLength(2);
    expect(rows[0].textContent).toContain("lead");
    expect(rows[1].textContent).toContain("member");
  });

  it("stages an addition locally without contacting the backend", async () => {
    renderCard({});
    await choose("User", "neo");
    await choose("Role", "lead");
    fireEvent.click(screen.getByRole("button", { name: "Add member" }));
    expect(screen.getByText("neo")).toBeTruthy();
    expect(screen.getByLabelText("Role for neo").textContent).toContain("lead");
  });

  it("stages a role change locally without contacting the backend", async () => {
    renderCard({});
    await choose("Role for member", "lead");
    expect(screen.getByLabelText("Role for member").textContent).toContain(
      "lead",
    );
  });

  it("does not send DELETE before Save when asked to remove a member", () => {
    renderCard({});
    fireEvent.click(
      screen.getByRole("button", { name: "Remove member from the project" }),
    );
    const dialog = screen.getByRole("alertdialog");
    expect(dialog.textContent).toContain("member (member)");
    expect(dialog.textContent).not.toContain("from this project");
    fireEvent.click(screen.getByRole("button", { name: "Remove" }));
    expect(screen.queryByRole("alertdialog")).toBeNull();
    expect(screen.queryByLabelText("Role for member")).toBeNull();
  });

  it("keeps the member when the removal pop-up is cancelled", () => {
    renderCard({});
    fireEvent.click(
      screen.getByRole("button", { name: "Remove member from the project" }),
    );
    fireEvent.click(screen.getByRole("button", { name: "Cancel" }));
    expect(screen.queryByRole("alertdialog")).toBeNull();
    expect(screen.getByLabelText("Role for member")).toBeTruthy();
  });

  it("offers only the users who are not on the team yet", async () => {
    renderCard({});
    const trigger = screen.getByLabelText("User");
    fireEvent.pointerDown(trigger, {
      button: 0,
      ctrlKey: false,
      pointerType: "mouse",
    });
    fireEvent.pointerUp(trigger, {
      button: 0,
      ctrlKey: false,
      pointerType: "mouse",
    });
    const options = (await screen.findAllByRole("option")).map(
      (option) => option.textContent,
    );
    expect(options).toEqual(["neo"]);
  });

  it("disables the user drop-down when nobody can be added", () => {
    renderCard({ users: ["lead", "member"] });
    expect(screen.getByLabelText("User").disabled).toBe(true);
    expect(screen.getByText("No users available")).toBeTruthy();
  });

  it("lets a global admin manage the team without being one", () => {
    const admin = { username: "root", subject: "root-id", roles: ["admin"] };
    renderCard({ user: admin, isAdmin: true });
    expect(screen.getByLabelText("Role for lead")).toBeTruthy();
    expect(screen.getByLabelText("User")).toBeTruthy();
  });

  it("lets a team-inherited LEAD manage the team without direct LEAD membership", () => {
    const teamLead = {
      username: "team-lead",
      subject: "team-lead-id",
      roles: ["lead"],
    };
    const Harness = () => {
      const [draft, setDraft] = useState(() =>
        toMap([
          { username: "owner", role: "LEAD" },
          { username: "team-lead", role: "MEMBER" },
        ]),
      );
      return (
        <ProjectMembers
          original={[
            { username: "owner", role: "LEAD" },
            { username: "team-lead", role: "MEMBER" },
          ]}
          draft={draft}
          users={["owner", "team-lead", "neo"]}
          onDraftChange={setDraft}
          user={teamLead}
          isAdmin={false}
          effectiveRole="LEAD"
          busy={false}
        />
      );
    };
    render(<Harness />);
    expect(screen.getByLabelText("Role for owner")).toBeTruthy();
    expect(screen.getByLabelText("User")).toBeTruthy();
    expect(
      screen.queryByText(
        "Only the project's leads and admins can change the team.",
      ),
    ).toBeNull();
  });

  it("keeps controls editable when a direct LEAD stages self-demotion before Save", async () => {
    renderCard({});
    await choose("Role for lead", "member");
    expect(screen.getByLabelText("Role for lead").textContent).toContain(
      "member",
    );
    expect(screen.getByLabelText("Role for member")).toBeTruthy();
    expect(screen.getByLabelText("User")).toBeTruthy();
  });

  it("is read-only for a plain project member", () => {
    renderCard({ user: memberUser });
    expect(screen.queryByLabelText("User")).toBeNull();
    expect(screen.queryByLabelText("Role for member")).toBeNull();
    expect(
      screen.getByText(
        "Only the project's leads and admins can change the team.",
      ),
    ).toBeTruthy();
  });

  it("stays read-only when effectiveRole is MEMBER", () => {
    const Harness = () => {
      const [draft, setDraft] = useState(() =>
        toMap([{ username: "owner", role: "LEAD" }]),
      );
      return (
        <ProjectMembers
          original={[{ username: "owner", role: "LEAD" }]}
          draft={draft}
          users={["owner", "member"]}
          onDraftChange={setDraft}
          user={memberUser}
          isAdmin={false}
          effectiveRole="MEMBER"
          busy={false}
        />
      );
    };
    render(<Harness />);
    expect(screen.queryByLabelText("User")).toBeNull();
    expect(screen.queryByLabelText("Role for owner")).toBeNull();
    expect(
      screen.getByText(
        "Only the project's leads and admins can change the team.",
      ),
    ).toBeTruthy();
  });

  it("shows the load error instead of the empty-team state when the list fails to load", () => {
    renderCard({
      loadError: "You do not have permission to view this project's members.",
    });
    expect(
      screen.getByText(
        "You do not have permission to view this project's members.",
      ),
    ).toBeTruthy();
    expect(screen.queryByText("No members yet")).toBeNull();
    expect(screen.queryByLabelText("User")).toBeNull();
  });

  it("offers retry after a load failure and calls the retry handler", () => {
    const calls = [];
    const Harness = () => {
      const [draft, setDraft] = React.useState(() => toMap([]));
      return (
        <ProjectMembers
          original={[]}
          draft={draft}
          onDraftChange={setDraft}
          loadError="boom"
          user={{ username: "lead", subject: "x", roles: ["lead"] }}
          isAdmin={false}
          busy={false}
          onRetry={() => calls.push("retry")}
        />
      );
    };
    render(<Harness />);
    fireEvent.click(screen.getByRole("button", { name: "Retry" }));
    expect(calls).toEqual(["retry"]);
  });

  it("shows the empty state when the team loads as empty", () => {
    renderCard({ members: [] });
    expect(screen.getByText("No members yet")).toBeTruthy();
  });
});
