/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THIS PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

import React, { useRef } from "react";
import { CalendarClock, Plus, RotateCw, Trash2 } from "lucide-react";
import { Button } from "./components/ui/button";
import { Input } from "./components/ui/input";
import {
  Card,
  CardAction,
  CardContent,
  CardHeader,
  CardTitle,
} from "./components/ui/card";
import { formatDateTime } from "./i18n";

function browserZone() {
  try {
    return Intl.DateTimeFormat().resolvedOptions().timeZone || "UTC";
  } catch {
    return "UTC";
  }
}

const ZONES = (() => {
  try {
    return Intl.supportedValuesOf("timeZone");
  } catch {
    return [];
  }
})();

/**
 * Build schedules of one project, on the Schedules tab of its settings page. Rows are staged in
 * `draft` and applied by the page's Save button.
 */
export default function ProjectSchedules({
  draft, // [{key, id?, branch, cron, timeZone, nextRunAt?}] or null while loading
  branches = [],
  onDraftChange,
  loadError,
  onRetry,
  busy,
  form, // the settings form, only while this tab is shown so hidden rows never block its Save
}) {
  const counter = useRef(0);

  function update(key, field, value) {
    onDraftChange(
      draft.map((r) => (r.key === key ? { ...r, [field]: value } : r)),
    );
  }

  function add() {
    counter.current += 1;
    onDraftChange([
      ...draft,
      {
        key: `new${counter.current}`,
        branch: "",
        cron: "",
        timeZone: browserZone(),
      },
    ]);
  }

  return (
    <Card className="project-card">
      <CardHeader>
        <CardTitle>Schedules</CardTitle>
        {draft && !loadError && (
          <CardAction>
            <Button
              type="button"
              size="icon"
              variant="outline"
              disabled={busy}
              title="Add schedule"
              aria-label="Add schedule"
              onClick={add}
            >
              <Plus size={14} aria-hidden="true" />
            </Button>
          </CardAction>
        )}
      </CardHeader>
      <CardContent>
        {loadError ? (
          <div className="error-message" role="alert">
            <span className="block">{loadError}</span>
            <Button
              type="button"
              variant="outline"
              size="icon"
              className="mt-3"
              title="Retry"
              aria-label="Retry"
              onClick={onRetry}
            >
              <RotateCw size={16} aria-hidden="true" />
            </Button>
          </div>
        ) : draft === null ? (
          <p className="loading-state" role="status">
            Loading schedules…
          </p>
        ) : draft.length === 0 ? (
          <div className="empty-state">
            <CalendarClock size={28} aria-hidden="true" />
            <strong>No schedules</strong>
          </div>
        ) : (
          <>
            <datalist id="schedule-branches">
              {branches.map((b) => (
                <option key={b} value={b} />
              ))}
            </datalist>
            <datalist id="schedule-zones">
              {ZONES.map((z) => (
                <option key={z} value={z} />
              ))}
            </datalist>
            <ul className="schedule-list">
              {draft.map((row, i) => (
                <li className="schedule-row" key={row.key}>
                  <Input
                    aria-label={`Branch ${i + 1}`}
                    form={form}
                    list="schedule-branches"
                    maxLength="150"
                    required
                    value={row.branch}
                    disabled={busy}
                    placeholder="main"
                    onChange={(e) => update(row.key, "branch", e.target.value)}
                  />
                  <Input
                    aria-label={`Cron ${i + 1}`}
                    form={form}
                    className="font-mono"
                    maxLength="100"
                    required
                    value={row.cron}
                    disabled={busy}
                    placeholder="0 2 * * *"
                    onChange={(e) => update(row.key, "cron", e.target.value)}
                  />
                  <Input
                    aria-label={`Time zone ${i + 1}`}
                    form={form}
                    list="schedule-zones"
                    maxLength="64"
                    value={row.timeZone}
                    disabled={busy}
                    placeholder="UTC"
                    onChange={(e) =>
                      update(row.key, "timeZone", e.target.value)
                    }
                  />
                  <span className="schedule-next">
                    {row.nextRunAt ? formatDateTime(row.nextRunAt) : "—"}
                  </span>
                  <Button
                    type="button"
                    variant="outline"
                    size="icon"
                    disabled={busy}
                    title="Remove schedule"
                    aria-label={`Remove schedule ${i + 1}`}
                    onClick={() =>
                      onDraftChange(draft.filter((r) => r.key !== row.key))
                    }
                  >
                    <Trash2 size={16} aria-hidden="true" />
                  </Button>
                </li>
              ))}
            </ul>
          </>
        )}
      </CardContent>
    </Card>
  );
}
