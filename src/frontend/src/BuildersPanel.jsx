/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

import React, { useCallback, useEffect, useRef, useState } from "react";
import { Plus, Pause, ShieldOff, Trash2 } from "lucide-react";
import { Button } from "./components/ui/button";
import { Badge } from "./components/ui/badge";
import { Input } from "./components/ui/input";
import { Label } from "./components/ui/label";
import { Card, CardContent, CardHeader, CardTitle } from "./components/ui/card";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "./components/ui/dialog";
import ConfirmDialog from "./components/layout/ConfirmDialog";
import PageHeader from "./components/layout/PageHeader";
import { formatDateTime } from "./i18n";

const REFRESH_MS = 5000;
const STATUSES = ["ONLINE", "OFFLINE", "PENDING", "DRAINING", "REVOKED"];
const LOCAL_BUILDER = {
  id: "local",
  name: "Local",
  status: "ONLINE",
  local: true,
};

function statusVariant(status) {
  if (status === "REVOKED") return "destructive";
  if (status === "DRAINING") return "outline";
  if (status === "ONLINE") return "secondary";
  return "outline";
}

const ACTIONS = {
  drain: {
    label: "Drain",
    title: "Drain builder",
    icon: Pause,
    message:
      "Running builds will finish, but this builder will claim no new work. Draining cannot be undone from this page.",
    method: "POST",
  },
  revoke: {
    label: "Revoke",
    title: "Revoke builder",
    icon: ShieldOff,
    message:
      "The credential is cleared and the builder's running builds fail. This cannot be undone.",
    method: "POST",
  },
  delete: {
    label: "Delete",
    title: "Delete builder",
    icon: Trash2,
    message: "Delete this builder permanently?",
    method: "DELETE",
  },
};

function actionIcon(action, size = 16) {
  const Icon = ACTIONS[action].icon;
  return <Icon size={size} aria-hidden="true" />;
}

export default function BuildersPanel({ api }) {
  const [builders, setBuilders] = useState(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const [working, setWorking] = useState("");
  const request = useRef(0);
  const [createOpen, setCreateOpen] = useState(false);
  const [name, setName] = useState("");
  const [slots, setSlots] = useState("1");
  const [creating, setCreating] = useState(false);
  const [formError, setFormError] = useState("");
  const [created, setCreated] = useState(null);
  const [copied, setCopied] = useState(false);
  const [confirm, setConfirm] = useState(null);

  const load = useCallback(async () => {
    const id = ++request.current;
    try {
      const list = await api("/builders");
      if (id !== request.current) return;
      setBuilders(Array.isArray(list) ? list : []);
      setError("");
    } catch (e) {
      if (id === request.current)
        setError(e.message || "Unable to load builders.");
    } finally {
      if (id === request.current) setLoading(false);
    }
  }, [api]);

  useEffect(() => {
    void load();
    const timer = setInterval(() => void load(), REFRESH_MS);
    return () => clearInterval(timer);
  }, [load]);

  function openCreate() {
    setName("");
    setSlots("1");
    setFormError("");
    setCreated(null);
    setCopied(false);
    setCreateOpen(true);
  }

  function closeCreate() {
    setCreateOpen(false);
    setCreated(null);
    setCopied(false);
    setFormError("");
  }

  async function create(event) {
    event.preventDefault();
    const trimmed = name.trim();
    if (!trimmed) {
      setFormError("A builder name is required");
      return;
    }
    const wanted = Number(slots);
    if (!Number.isInteger(wanted) || wanted < 1 || wanted > 256) {
      setFormError("Slots must be between 1 and 256");
      return;
    }
    setCreating(true);
    setFormError("");
    try {
      const made = await api("/builders", {
        method: "POST",
        body: JSON.stringify({ name: trimmed, slots: wanted }),
      });
      setCreated(made);
      setNotice(`Created builder ${made.name}.`);
      void load();
    } catch (e) {
      setFormError(e.message || "Unable to create the builder.");
    } finally {
      setCreating(false);
    }
  }

  async function copyToken() {
    try {
      await navigator.clipboard.writeText(created.enrolmentToken);
      setCopied(true);
      window.setTimeout(() => setCopied(false), 1500);
    } catch {
      setFormError("Unable to copy the token.");
    }
  }

  async function runAction() {
    if (!confirm) return;
    const { builder, action } = confirm;
    const spec = ACTIONS[action];
    setConfirm(null);
    setWorking(`${action}:${builder.id}`);
    setError("");
    setNotice("");
    try {
      await api(
        `/builders/${builder.id}${action === "delete" ? "" : `/${action}`}`,
        {
          method: spec.method,
        },
      );
      const past =
        action === "drain"
          ? "draining"
          : action === "revoke"
            ? "revoked"
            : "deleted";
      setNotice(`${builder.name} ${past}.`);
      await load();
    } catch (e) {
      setError(e.message || `Unable to ${action} the builder.`);
    } finally {
      setWorking("");
    }
  }

  const allBuilders =
    builders == null ? [LOCAL_BUILDER] : [LOCAL_BUILDER, ...builders];
  const counts = Object.fromEntries(STATUSES.map((status) => [status, 0]));
  for (const builder of allBuilders) {
    if (counts[builder.status] != null) counts[builder.status] += 1;
  }

  return (
    <main id="builders" className="page-container">
      <PageHeader
        title="Builders"
        className="mb-4"
        actions={
          <Button
            type="button"
            size="icon"
            onClick={openCreate}
            title="Add builder"
            aria-label="Add builder"
          >
            <Plus size={16} aria-hidden="true" />
          </Button>
        }
      />
      {!loading && (
        <p className="build-meta mb-4">
          {STATUSES.map(
            (status) => `${counts[status]} ${status.toLowerCase()}`,
          ).join(" · ")}
        </p>
      )}
      {error && (
        <div className="error-message" role="alert">
          {error}
        </div>
      )}
      {notice && (
        <div className="success-message" role="status">
          {notice}
        </div>
      )}
      <Card className="project-card">
        <CardHeader>
          <CardTitle>Builders</CardTitle>
        </CardHeader>
        <CardContent>
          {loading ? (
            <p className="loading-state" role="status">
              Loading builders…
            </p>
          ) : (
            allBuilders.map((builder) => {
              const running = builder.runningBuilds ?? 0;
              return (
                <div className="user-row" key={builder.id}>
                  <div className="project-name">
                    <strong>{builder.name}</strong>{" "}
                    <Badge variant={statusVariant(builder.status)}>
                      {builder.status}
                    </Badge>
                  </div>
                  {builder.local ? (
                    <p className="project-url">Runs builds on this server</p>
                  ) : (
                    <>
                      <p className="project-url">
                        <span>{`${running} / ${builder.slots}`}</span>
                        {" · "}
                        {[
                          builder.version
                            ? `agent ${builder.version}`
                            : "agent version unknown",
                          builder.lastSeenAt
                            ? `last seen ${formatDateTime(builder.lastSeenAt)}`
                            : "never seen",
                        ]
                          .filter(Boolean)
                          .join(" · ")}
                      </p>
                      <div className="queue-actions">
                        <Button
                          type="button"
                          size="icon-sm"
                          variant="outline"
                          title={ACTIONS.drain.label}
                          disabled={
                            Boolean(working) ||
                            builder.status === "DRAINING" ||
                            builder.status === "REVOKED"
                          }
                          aria-label={`Drain ${builder.name}`}
                          onClick={() =>
                            setConfirm({ builder, action: "drain" })
                          }
                        >
                          {actionIcon("drain")}
                        </Button>
                        <Button
                          type="button"
                          size="icon-sm"
                          variant="outline"
                          title={ACTIONS.revoke.label}
                          disabled={
                            Boolean(working) || builder.status === "REVOKED"
                          }
                          aria-label={`Revoke ${builder.name}`}
                          onClick={() =>
                            setConfirm({ builder, action: "revoke" })
                          }
                        >
                          {actionIcon("revoke")}
                        </Button>
                        <Button
                          type="button"
                          size="icon-sm"
                          variant="outline"
                          title={
                            running > 0
                              ? "A builder with running builds cannot be deleted"
                              : ACTIONS.delete.label
                          }
                          disabled={Boolean(working) || running > 0}
                          aria-label={`Delete ${builder.name}`}
                          onClick={() =>
                            setConfirm({ builder, action: "delete" })
                          }
                        >
                          {actionIcon("delete")}
                        </Button>
                      </div>
                    </>
                  )}
                </div>
              );
            })
          )}
        </CardContent>
      </Card>

      <Dialog open={createOpen} onOpenChange={(open) => !open && closeCreate()}>
        <DialogContent>
          {created ? (
            <>
              <DialogHeader>
                <DialogTitle>Enrol {created.name}</DialogTitle>
                <DialogDescription>
                  This token is shown once. It expires in 24 hours and can be
                  used by one agent only.
                </DialogDescription>
              </DialogHeader>
              <div className="form-field">
                <Label htmlFor="builder-enrolment-token">Enrolment token</Label>
                <Input
                  id="builder-enrolment-token"
                  readOnly
                  value={created.enrolmentToken}
                />
                <p className="build-meta">
                  <code>{created.enrolmentToken}</code>
                </p>
                <p className="build-meta">
                  Exchange it on the builder host, then write the returned
                  credential to a mode-600 file. The credential must never be
                  pasted into this page.
                </p>
                <code className="build-meta">
                  {`curl -fsS -X POST "$CISYS_SERVER/api/builder/enrol" -H 'Content-Type: application/json' --data '{"token":"<token>"}'`}
                </code>
              </div>
              <DialogFooter>
                <Button type="button" variant="outline" onClick={copyToken}>
                  {copied ? "Copied" : "Copy token"}
                </Button>
                <Button type="button" onClick={closeCreate}>
                  Done
                </Button>
              </DialogFooter>
            </>
          ) : (
            <form onSubmit={create} className="grid gap-4">
              <DialogHeader>
                <DialogTitle>Add builder</DialogTitle>
                <DialogDescription>
                  The agent claims builds from this server. It needs the
                  enrolment token that is issued after creation.
                </DialogDescription>
              </DialogHeader>
              <div className="form-field">
                <Label htmlFor="builder-name">Name</Label>
                <Input
                  id="builder-name"
                  autoFocus
                  required
                  maxLength="100"
                  value={name}
                  onChange={(e) => setName(e.target.value)}
                  placeholder="builder-1"
                />
              </div>
              <div className="form-field">
                <Label htmlFor="builder-slots">Slots</Label>
                <Input
                  id="builder-slots"
                  type="number"
                  min="1"
                  max="256"
                  required
                  value={slots}
                  onChange={(e) => setSlots(e.target.value)}
                />
              </div>
              {formError && (
                <div className="error-message" role="alert">
                  {formError}
                </div>
              )}
              <DialogFooter>
                <Button type="button" variant="outline" onClick={closeCreate}>
                  Cancel
                </Button>
                <Button type="submit" disabled={creating}>
                  Create builder
                </Button>
              </DialogFooter>
            </form>
          )}
        </DialogContent>
      </Dialog>

      <ConfirmDialog
        open={confirm != null}
        title={confirm ? ACTIONS[confirm.action].title : ""}
        message={confirm ? ACTIONS[confirm.action].message : ""}
        confirmLabel={confirm ? ACTIONS[confirm.action].label : undefined}
        confirmIcon={confirm ? actionIcon(confirm.action) : undefined}
        onConfirm={() => void runAction()}
        onCancel={() => setConfirm(null)}
      />
    </main>
  );
}
