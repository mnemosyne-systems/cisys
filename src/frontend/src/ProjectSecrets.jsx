/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THIS PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

import React from "react";
import { KeyRound, Plus, RotateCw, Trash2 } from "lucide-react";
import { Button } from "./components/ui/button";
import { Input } from "./components/ui/input";
import { Card, CardContent, CardHeader, CardTitle } from "./components/ui/card";

/** The rows a project's stored secrets start as; values are never sent back by the server. */
export function secretRows(list) {
  return (list ?? []).map((s) => ({
    key: s.name,
    name: s.name,
    value: "",
    stored: true,
  }));
}

/** Whether the draft rows differ from the stored names. */
export function secretsChanged(original, draft) {
  if (!original || !draft) return false;
  if (draft.some((row) => !row.stored || row.value !== "")) return true;
  const names = new Set(draft.map((row) => row.name));
  return (
    original.length !== names.size || original.some((s) => !names.has(s.name))
  );
}

/** The PUT body: a stored secret with an empty value keeps its value. */
export function secretsBody(draft) {
  return {
    secrets: draft.map((row) => ({
      name: row.name.trim(),
      value: row.stored && row.value === "" ? null : row.value,
    })),
  };
}

let nextKey = 0;

export default function ProjectSecrets({
  original,
  draft,
  onDraftChange,
  loadError,
  onRetry,
  busy,
}) {
  function update(key, changes) {
    onDraftChange(
      draft.map((row) => (row.key === key ? { ...row, ...changes } : row)),
    );
  }

  return (
    <Card className="project-card">
      <CardHeader>
        <CardTitle>Secrets</CardTitle>
      </CardHeader>
      <CardContent>
        {loadError && (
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
        )}
        {original === null && !loadError ? (
          <p className="loading-state" role="status">
            Loading secrets…
          </p>
        ) : loadError ? null : (
          <>
            {draft.length === 0 ? (
              <div className="empty-state">
                <KeyRound size={28} aria-hidden="true" />
                <strong>No secrets</strong>
              </div>
            ) : (
              <ul className="members-list">
                {draft.map((row) => (
                  <li className="member-row" key={row.key}>
                    {row.stored ? (
                      <span className="member-name">{row.name}</span>
                    ) : (
                      <Input
                        form="project-settings-form"
                        aria-label="Secret name"
                        required
                        maxLength="100"
                        pattern="[A-Za-z_][A-Za-z0-9_]*"
                        value={row.name}
                        disabled={busy}
                        onChange={(e) =>
                          update(row.key, { name: e.target.value })
                        }
                        placeholder="NPM_TOKEN"
                      />
                    )}
                    <Input
                      form="project-settings-form"
                      type="password"
                      autoComplete="new-password"
                      aria-label={`Value of ${row.name || "the new secret"}`}
                      required={!row.stored}
                      minLength="4"
                      maxLength="32768"
                      value={row.value}
                      disabled={busy}
                      onChange={(e) =>
                        update(row.key, { value: e.target.value })
                      }
                      placeholder={row.stored ? "••••••••" : ""}
                    />
                    <div className="member-actions">
                      <Button
                        type="button"
                        variant="outline"
                        size="icon"
                        disabled={busy}
                        title={`Remove ${row.name || "secret"}`}
                        aria-label={`Remove ${row.name || "secret"}`}
                        onClick={() =>
                          onDraftChange(draft.filter((r) => r.key !== row.key))
                        }
                      >
                        <Trash2 size={16} aria-hidden="true" />
                      </Button>
                    </div>
                  </li>
                ))}
              </ul>
            )}
            <Button
              type="button"
              variant="outline"
              size="icon"
              className="mt-3"
              disabled={busy}
              title="Add secret"
              aria-label="Add secret"
              onClick={() =>
                onDraftChange([
                  ...draft,
                  {
                    key: `new-${nextKey++}`,
                    name: "",
                    value: "",
                    stored: false,
                  },
                ])
              }
            >
              <Plus size={16} aria-hidden="true" />
            </Button>
          </>
        )}
      </CardContent>
    </Card>
  );
}
