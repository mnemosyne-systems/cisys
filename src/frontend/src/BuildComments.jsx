/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

import React, { useCallback, useEffect, useRef, useState } from "react";
import { MessageSquare, Pencil, Save, Trash2, X } from "lucide-react";
import { Button } from "./components/ui/button";
import { Card, CardContent, CardHeader, CardTitle } from "./components/ui/card";
import { Textarea } from "./components/ui/textarea";
import { formatDateTime } from "./i18n";

/** Comments on a build; members may add one, authors may edit theirs, and authors, leads and admins may delete. */
export default function BuildComments({
  name,
  projectId,
  buildId,
  canComment,
  load,
}) {
  const [comments, setComments] = useState([]);
  const [draft, setDraft] = useState("");
  const [editing, setEditing] = useState(null);
  const [editText, setEditText] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const requestRef = useRef(0);

  const loadComments = useCallback(async () => {
    const request = ++requestRef.current;
    try {
      const next = await load(
        `/project-pages/${encodeURIComponent(name)}/builds/${buildId}/comments`,
      );
      if (request !== requestRef.current) return;
      setComments(next);
    } catch (e) {
      if (request !== requestRef.current) return;
      setError(e.message || "Unable to load the comments.");
    }
  }, [load, name, buildId]);

  useEffect(() => {
    const initial = setTimeout(loadComments, 0);
    return () => {
      clearTimeout(initial);
      requestRef.current += 1;
    };
  }, [loadComments]);

  async function save(path, method, body) {
    setBusy(true);
    setError("");
    try {
      await load(path, { method, body: JSON.stringify({ body }) });
      await loadComments();
      return true;
    } catch (e) {
      setError(e.message || "Unable to save the comment.");
      return false;
    } finally {
      setBusy(false);
    }
  }

  const base = `/projects/${projectId}/builds/${buildId}/comments`;

  async function add(event) {
    event.preventDefault();
    if (await save(base, "POST", draft)) setDraft("");
  }

  async function update(event) {
    event.preventDefault();
    if (await save(`${base}/${editing}`, "PUT", editText)) setEditing(null);
  }

  async function remove(id) {
    if (!window.confirm("Delete this comment? This cannot be undone.")) return;
    setBusy(true);
    setError("");
    try {
      await load(`${base}/${id}`, { method: "DELETE" });
      if (editing === id) setEditing(null);
      await loadComments();
    } catch (e) {
      setError(e.message || "Unable to delete the comment.");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Card className="project-card">
      <CardHeader>
        <CardTitle>Comments</CardTitle>
      </CardHeader>
      <CardContent>
        {error && (
          <p className="member-add-error" role="alert">
            {error}
          </p>
        )}
        {comments.length > 0 && (
          <ul className="comment-list">
            {comments.map((c) => (
              <li key={c.id} className="comment-row">
                <div className="comment-meta">
                  <span className="comment-author">{c.author}</span>
                  <span>{formatDateTime(c.createdAt)}</span>
                  {c.updatedAt && <span>(edited)</span>}
                  {c.mine && canComment && editing !== c.id && (
                    <Button
                      type="button"
                      variant="ghost"
                      size="icon"
                      className="comment-edit"
                      onClick={() => {
                        setEditing(c.id);
                        setEditText(c.body);
                      }}
                      title="Edit"
                      aria-label="Edit comment"
                    >
                      <Pencil size={16} aria-hidden="true" />
                    </Button>
                  )}
                  {c.canDelete && editing !== c.id && (
                    <Button
                      type="button"
                      variant="ghost"
                      size="icon"
                      className="comment-edit"
                      disabled={busy}
                      onClick={() => remove(c.id)}
                      title="Delete"
                      aria-label="Delete comment"
                    >
                      <Trash2 size={16} aria-hidden="true" />
                    </Button>
                  )}
                </div>
                {editing === c.id ? (
                  <form className="comment-form" onSubmit={update}>
                    <Textarea
                      aria-label="Comment"
                      value={editText}
                      onChange={(e) => setEditText(e.target.value)}
                    />
                    <div className="comment-form-actions">
                      <Button
                        type="button"
                        size="icon"
                        variant="outline"
                        title="Cancel"
                        aria-label="Cancel"
                        onClick={() => setEditing(null)}
                      >
                        <X size={16} aria-hidden="true" />
                      </Button>
                      <Button
                        type="submit"
                        size="icon"
                        disabled={busy || !editText.trim()}
                        title="Save"
                        aria-label="Save"
                      >
                        <Save size={16} aria-hidden="true" />
                      </Button>
                    </div>
                  </form>
                ) : (
                  <p className="comment-body">{c.body}</p>
                )}
              </li>
            ))}
          </ul>
        )}
        {canComment && (
          <form className="comment-form comment-add" onSubmit={add}>
            <Textarea
              aria-label="New comment"
              value={draft}
              onChange={(e) => setDraft(e.target.value)}
            />
            <div className="comment-form-actions">
              <Button
                type="submit"
                size="icon"
                disabled={busy || !draft.trim()}
                title="Comment"
                aria-label="Add comment"
              >
                <MessageSquare size={16} aria-hidden="true" />
              </Button>
            </div>
          </form>
        )}
      </CardContent>
    </Card>
  );
}
