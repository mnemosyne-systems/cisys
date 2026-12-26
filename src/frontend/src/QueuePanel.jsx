/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

import React, { useCallback, useEffect, useRef, useState } from "react";
import { ListOrdered, X } from "lucide-react";
import { Button } from "./components/ui/button";
import { Badge } from "./components/ui/badge";
import { Card, CardContent, CardHeader, CardTitle } from "./components/ui/card";
import PageHeader from "./components/layout/PageHeader";
import { buildPath, locationLabel } from "./build-format";

const REFRESH_MS = 5000;

function elapsed(from, now) {
  const start = new Date(from).getTime();
  if (Number.isNaN(start)) return "";
  const s = Math.max(0, Math.floor((now - start) / 1000));
  if (s < 60) return `${s}s`;
  const m = Math.floor(s / 60);
  if (m < 60) return `${m}m ${s % 60}s`;
  return `${Math.floor(m / 60)}h ${m % 60}m`;
}

export default function QueuePanel({ api, onOpenBuild }) {
  const [entries, setEntries] = useState([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState("");
  const [working, setWorking] = useState("");
  const [now, setNow] = useState(Date.now());
  const request = useRef(0);

  const load = useCallback(async () => {
    const id = ++request.current;
    try {
      const list = await api("/queue");
      if (id !== request.current) return;
      setEntries(list);
      setError("");
    } catch (e) {
      if (id === request.current) setError(e.message);
    } finally {
      if (id === request.current) {
        setLoading(false);
        setNow(Date.now());
      }
    }
  }, [api]);

  useEffect(() => {
    void load();
    const timer = setInterval(() => void load(), REFRESH_MS);
    return () => clearInterval(timer);
  }, [load]);

  async function cancel(entry) {
    if (!window.confirm(`Cancel ${entry.projectName} #${entry.number}?`))
      return;
    setWorking("build:" + entry.id);
    try {
      await api(`/projects/${entry.projectId}/builds/${entry.id}/cancel`, {
        method: "POST",
      });
    } catch (e) {
      setError(e.message);
    } finally {
      setWorking("");
      void load();
    }
  }

  async function cancelProject(entry) {
    const count = entries.filter(
      (e) => e.projectId === entry.projectId && e.status === "QUEUED",
    ).length;
    if (
      !window.confirm(
        `Cancel all ${count} queued ${count === 1 ? "build" : "builds"} of ${entry.projectName}?`,
      )
    )
      return;
    setWorking("project:" + entry.projectId);
    try {
      await api(`/queue/projects/${entry.projectId}/cancel`, {
        method: "POST",
      });
    } catch (e) {
      setError(e.message);
    } finally {
      setWorking("");
      void load();
    }
  }

  const running = entries.filter((e) => e.status === "RUNNING");
  const queued = entries.filter((e) => e.status === "QUEUED");

  function row(entry) {
    const isQueued = entry.status === "QUEUED";
    const requester = entry.triggerActor || entry.requestedBy;
    const remote = entry.location === "REMOTE";
    const place = remote
      ? entry.builderDisplayName
        ? `remote · ${entry.builderDisplayName}`
        : isQueued
          ? "remote · waiting for a builder"
          : "remote"
      : locationLabel(entry.location).toLowerCase();
    return (
      <div className="user-row" key={entry.id}>
        <div className="project-name">
          {isQueued && (
            <Badge variant="outline" className="me-2">
              {entry.position}
            </Badge>
          )}
          <a
            className="build-link"
            href={buildPath(entry.projectName, entry.branch || "", entry.id)}
            onClick={(event) => {
              if (!onOpenBuild) return;
              event.preventDefault();
              onOpenBuild(entry.projectName, entry.branch || "", entry.id);
            }}
          >
            <strong>
              {entry.projectName} #{entry.number}
            </strong>
          </a>
        </div>
        <p className="project-url">
          {[
            entry.branch,
            place,
            requester ? `${entry.trigger} by ${requester}` : entry.trigger,
            isQueued
              ? `waiting ${elapsed(entry.requestedAt, now)}`
              : `running ${elapsed(entry.startedAt, now)}`,
          ]
            .filter(Boolean)
            .join(" · ")}
        </p>
        <div className="queue-actions">
          {isQueued && (
            <Button
              type="button"
              size="sm"
              variant="outline"
              disabled={Boolean(working)}
              onClick={() => cancelProject(entry)}
            >
              Cancel all queued for project
            </Button>
          )}
          <Button
            type="button"
            size="icon"
            variant="outline"
            title="Cancel"
            aria-label={`Cancel ${entry.projectName} #${entry.number}`}
            disabled={Boolean(working)}
            onClick={() => cancel(entry)}
          >
            <X size={16} aria-hidden="true" />
          </Button>
        </div>
      </div>
    );
  }

  function section(title, list) {
    return (
      <Card className="project-card">
        <CardHeader>
          <CardTitle>
            {title}{" "}
            <Badge variant="secondary" className="ms-2">
              {list.length}
            </Badge>
          </CardTitle>
        </CardHeader>
        <CardContent>
          {list.length === 0 ? (
            <div className="empty-state">
              <ListOrdered size={28} aria-hidden="true" />
              <strong>None</strong>
            </div>
          ) : (
            list.map(row)
          )}
        </CardContent>
      </Card>
    );
  }

  return (
    <main id="queue" className="page-container">
      <PageHeader title="Build queue" />
      {error && (
        <div className="error-message" role="alert">
          {error}
        </div>
      )}
      {loading ? null : (
        <>
          {section("Running", running)}
          {section("Queued", queued)}
        </>
      )}
    </main>
  );
}
