/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

import React, { useEffect, useRef, useState } from "react";
import {
  CheckCircle2,
  ChevronDown,
  GitBranch,
  Hammer,
  LockKeyhole,
  LockKeyholeOpen,
  Pin,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import { Badge } from "./components/ui/badge";
import { Card, CardContent } from "./components/ui/card";
import { Button } from "./components/ui/button";
import PageHeader from "./components/layout/PageHeader";
import { Tabs, TabsList, TabsTrigger, TabsContent } from "./components/ui/tabs";
import BuildStatus, { InconsistentMark } from "./BuildStatus";
import ProjectCommits from "./ProjectCommits";
import {
  buildPath,
  duration,
  pullRequestLabel,
  shortRevision,
  startedAt,
  triggerLabel,
} from "./build-format";

function WorkflowValidationStatus({ pending, result, error }) {
  const { t } = useTranslation();
  if (!pending && !result && !error) return null;
  return (
    <div className="mb-3">
      {(pending || result) && (
        <div role="status" className="mt-1 text-sm">
          {pending && t("workflowValidation.checking")}
          {result && (
            <>
              <p className="whitespace-pre-wrap wrap-anywhere">
                {result.valid
                  ? t("workflowValidation.valid")
                  : result.diagnostic}
              </p>
              <p>
                {t("workflowValidation.commit")}{" "}
                <code className="break-all" dir="ltr">
                  {result.revision}
                </code>
              </p>
            </>
          )}
        </div>
      )}
      {error && (
        <p role="alert" className="error-message">
          {error}
        </p>
      )}
    </div>
  );
}

/**
 * Builds of one project, addressed by name. `load(path)` fetches JSON from the API, with or without a token.
 * The API answers 404 both for unknown projects and for private projects the visitor may not see;
 * either way `onNotFound()` is called. Render it with `key={name}` so state resets per project.
 * `onBuild(projectId, branch)` starts a build; without it no Build buttons are shown.
 */
export default function ProjectBuilds({
  name,
  load,
  onOpenBuild,
  onBuild,
  onNotFound,
  initialBranch = "",
  tab = "builds",
  onTabChange = () => {},
}) {
  const { t } = useTranslation();
  // undefined while loading.
  const [page, setPage] = useState(undefined);
  const [history, setHistory] = useState(null);
  const [error, setError] = useState("");
  const [branches, setBranches] = useState(null);
  const [branchesError, setBranchesError] = useState(false);
  const [selectedBranch, setSelectedBranch] = useState(initialBranch);
  const [loadedQuery, setLoadedQuery] = useState(null);
  const [dates, setDates] = useState({ from: "", to: "" });
  const [startingBranch, setStartingBranch] = useState(null);
  const [validation, setValidation] = useState({
    branch: "",
    pending: false,
    result: null,
    error: "",
  });
  const [reload, setReload] = useState(0);
  const projectId = page?.project?.id;
  // Latest page, so the polling loop can decide whether a build is still active without restarting.
  const pageRef = useRef(undefined);
  const requestSequence = useRef(0);
  const validationSequence = useRef(0);
  // main is the default branch; older repositories still use master. There is no "all branches" view.
  const branchNames = branches || [];
  const defaultBranch = branchNames.includes("main")
    ? "main"
    : branchNames.includes("master")
      ? "master"
      : branchNames[0] || "";
  const activeBranch = selectedBranch || defaultBranch;
  const { from, to } = dates;
  const hasDateFilter = Boolean(from || to);
  const invalidRange = Boolean(from && to && from > to);
  const query = new URLSearchParams();
  if (activeBranch) query.set("branch", activeBranch);
  if (from) query.set("from", from);
  if (to) query.set("to", to);
  if (hasDateFilter)
    query.set("timeZone", Intl.DateTimeFormat().resolvedOptions().timeZone);
  const historyQuery = query.toString();
  const historyPath = `/project-pages/${encodeURIComponent(name)}`;

  useEffect(() => {
    if (invalidRange) return;
    let active = true;
    let lastFetch = 0;
    let latestApplied = 0;
    const suffix = historyQuery ? `?${historyQuery}` : "";
    const fetchPage = async () => {
      const requestId = ++requestSequence.current;
      lastFetch = Date.now();
      try {
        const data = await load(historyPath + suffix);
        if (!active || requestId < latestApplied) return;
        latestApplied = requestId;
        const latest = { ...data, requestId };
        pageRef.current = latest;
        setPage(latest);
        setHistory((current) =>
          current?.query === historyQuery
            ? addHistoryPage(current, data, requestId)
            : current,
        );
        setLoadedQuery(historyQuery);
        setError("");
      } catch (e) {
        if (!active || requestId < latestApplied) return;
        latestApplied = requestId;
        if (e.status === 404) {
          pageRef.current = null;
          setPage(null);
          onNotFound();
        } else setError(e.message || "Unable to load the project.");
      }
    };
    void fetchPage();
    // Poll only while the tab is visible, and back off when no build is running.
    const timer = setInterval(() => {
      if (document.hidden) return;
      const builds = pageRef.current?.builds ?? [];
      const activeBuild = builds.some(
        (b) => b.status === "RUNNING" || b.status === "QUEUED",
      );
      if (activeBuild || Date.now() - lastFetch >= 30000) void fetchPage();
    }, 5000);
    const onVisibility = () => {
      if (!document.hidden) void fetchPage();
    };
    document.addEventListener("visibilitychange", onVisibility);
    return () => {
      active = false;
      clearInterval(timer);
      document.removeEventListener("visibilitychange", onVisibility);
    };
  }, [historyPath, historyQuery, invalidRange, load, reload, onNotFound]);

  // Branches are loaded once per project, not on every build refresh. Public projects read the
  // repository; private projects list the branches that already have builds.
  useEffect(() => {
    if (projectId == null) return undefined;
    let active = true;
    load(`/project-pages/${encodeURIComponent(name)}/branches`)
      .then((data) => {
        if (active) {
          setBranches(Array.isArray(data.branches) ? data.branches : []);
          setBranchesError(false);
        }
      })
      .catch(() => {
        if (active) {
          setBranches([]);
          setBranchesError(true);
        }
      });
    return () => {
      active = false;
    };
  }, [name, load, projectId]);

  if (page === undefined) {
    return (
      <main id="project-builds" className="page-container">
        {error ? (
          <div className="error-message" role="alert">
            {error}
          </div>
        ) : (
          <p className="loading-state" role="status">
            Loading project…
          </p>
        )}
      </main>
    );
  }

  if (page === null) {
    return null;
  }

  const { project } = page;
  const builds = history
    ? Array.from(history.rows.values(), ({ build }) => build).sort(
        (a, b) => b.number - a.number,
      )
    : page.builds;
  const nextBefore = history ? history.ranges[0].nextBefore : page.nextBefore;
  // While the branches load, or while a branch-filtered fetch is in flight, do not show the previous
  // unfiltered builds. Otherwise a build from another branch flashes on screen and then disappears.
  const buildsReady = branches !== null && loadedQuery === historyQuery;
  const selectBranch = (branch) => {
    if (branch !== activeBranch) {
      setHistory(null);
      setLoadedQuery(null);
      validationSequence.current += 1;
      setValidation({ branch: "", pending: false, result: null, error: "" });
    }
    setSelectedBranch(branch);
  };
  const validateWorkflow = async (branch) => {
    selectBranch(branch);
    const requestId = ++validationSequence.current;
    setValidation({ branch, pending: true, result: null, error: "" });
    try {
      const result = await load(`/projects/${project.id}/workflows/validate`, {
        method: "POST",
        body: JSON.stringify({ branch }),
      });
      if (requestId !== validationSequence.current) return;
      setValidation({ branch, pending: false, result, error: "" });
    } catch (e) {
      if (requestId !== validationSequence.current) return;
      setValidation({
        branch,
        pending: false,
        result: null,
        error: e.message || t("workflowValidation.failed"),
      });
    }
  };
  const changeDates = (next) => {
    setHistory(null);
    setLoadedQuery(null);
    setDates(next);
  };
  const loadOlderBuilds = async () => {
    const requestId = ++requestSequence.current;
    setHistory((current) => ({
      ...(current ??
        addHistoryPage(
          { query: historyQuery, rows: new Map(), ranges: [] },
          page,
          page.requestId,
        )),
      pending: requestId,
      pendingRefreshFloor: null,
      failed: false,
    }));
    const olderQuery = new URLSearchParams(historyQuery);
    olderQuery.set("before", nextBefore);
    try {
      const data = await load(`${historyPath}?${olderQuery}`);
      setHistory((current) =>
        current?.pending === requestId
          ? {
              ...addHistoryPage(current, data, requestId, nextBefore),
              pending: null,
            }
          : current,
      );
    } catch {
      setHistory((current) =>
        current?.pending === requestId
          ? { ...current, pending: null, failed: true }
          : current,
      );
    }
  };
  const startBuild = async (branch) => {
    setStartingBranch(branch);
    try {
      await onBuild(project.id, branch);
      setError("");
      selectBranch(branch);
      setReload((n) => n + 1);
    } catch (e) {
      setError(e.message || "Unable to start the build.");
    } finally {
      setStartingBranch(null);
    }
  };
  const openBuild = (build) =>
    onOpenBuild?.(project.name, build.branch || activeBranch, build.id);

  return (
    <main id="project-builds" className="page-container">
      <PageHeader
        className="mb-2"
        title={project.name}
        actions={
          <>
            <Badge variant="outline">
              {project.privateRepository ? (
                <LockKeyhole
                  size={12}
                  className="text-red-600 dark:text-red-400"
                  aria-hidden="true"
                />
              ) : (
                <LockKeyholeOpen
                  size={12}
                  className="text-green-600 dark:text-green-400"
                  aria-hidden="true"
                />
              )}
              {project.privateRepository ? "Private" : "Public"}
            </Badge>
          </>
        }
      />
      <p className="project-url project-repository">{project.repositoryUrl}</p>
      {error && (
        <div className="error-message" role="alert">
          {error}
        </div>
      )}
      <div className="project-layout">
        <aside className="branch-panel" aria-label="Branches">
          <div className="branch-panel-header">
            <h2 className="branch-panel-title">
              <GitBranch size={14} aria-hidden="true" /> Branches
            </h2>
            {onBuild && (
              <span className="branch-panel-actions-label">Actions</span>
            )}
          </div>
          {branches === null && !branchesError ? (
            <p className="branch-panel-note">Loading branches…</p>
          ) : branchNames.length === 0 && !branchesError ? (
            <p className="branch-panel-note">No branches found.</p>
          ) : (
            <ul className="branch-list">
              {branchNames.map((branch) => (
                <li key={branch} className="branch-item">
                  <button
                    type="button"
                    className="branch-option"
                    aria-current={activeBranch === branch ? "page" : undefined}
                    onClick={() => selectBranch(branch)}
                  >
                    {branch}
                  </button>
                  {onBuild && (
                    <div className="branch-actions">
                      <button
                        type="button"
                        className="branch-verify"
                        title={t("workflowValidation.action", { branch })}
                        aria-label={t("workflowValidation.action", { branch })}
                        disabled={validation.pending}
                        onClick={() => void validateWorkflow(branch)}
                      >
                        <CheckCircle2 size={16} aria-hidden="true" />
                      </button>
                      <button
                        type="button"
                        className="branch-build"
                        title={`Build ${branch} with .cisys/workflows/ci.yml`}
                        aria-label={`Build ${branch}`}
                        disabled={startingBranch !== null}
                        onClick={() => void startBuild(branch)}
                      >
                        <Hammer size={16} aria-hidden="true" />
                      </button>
                    </div>
                  )}
                </li>
              ))}
            </ul>
          )}
          {branchesError && (
            <p className="branch-panel-note">Branches unavailable</p>
          )}
        </aside>
        <Tabs value={tab} onValueChange={onTabChange} className="project-tabs">
          {onBuild && activeBranch && validation.branch === activeBranch && (
            <WorkflowValidationStatus
              pending={validation.pending}
              result={validation.result}
              error={validation.error}
            />
          )}
          <TabsList>
            <TabsTrigger value="builds">Builds</TabsTrigger>
            <TabsTrigger value="commits">Commits</TabsTrigger>
          </TabsList>
          <TabsContent value="builds">
            <Card className="project-card builds-panel">
              <CardContent>
                {activeBranch && (
                  <div className="mb-4 flex flex-wrap items-end gap-3">
                    <label className="flex flex-col gap-1">
                      {t("buildHistory.from")}
                      <input
                        className="rounded-md border bg-background px-2 py-1"
                        type="date"
                        value={from}
                        aria-invalid={invalidRange}
                        onChange={(event) =>
                          changeDates({ from: event.target.value, to })
                        }
                      />
                    </label>
                    <label className="flex flex-col gap-1">
                      {t("buildHistory.to")}
                      <input
                        className="rounded-md border bg-background px-2 py-1"
                        type="date"
                        value={to}
                        aria-invalid={invalidRange}
                        onChange={(event) =>
                          changeDates({ from, to: event.target.value })
                        }
                      />
                    </label>
                    {hasDateFilter && (
                      <Button
                        type="button"
                        variant="outline"
                        onClick={() => changeDates({ from: "", to: "" })}
                      >
                        {t("buildHistory.clear")}
                      </Button>
                    )}
                  </div>
                )}
                {invalidRange ? (
                  <p className="error-message" role="alert">
                    {t("buildHistory.invalidRange")}
                  </p>
                ) : !buildsReady ? (
                  <p className="loading-state" role="status">
                    Loading builds…
                  </p>
                ) : builds.length === 0 ? (
                  <p>
                    {hasDateFilter ? t("buildHistory.noMatches") : "No builds"}
                  </p>
                ) : (
                  <div className="builds-table-wrap">
                    <table className="builds-table">
                      <thead>
                        <tr>
                          <th scope="col">
                            <span className="sr-only">Status</span>
                          </th>
                          <th scope="col">Build</th>
                          <th scope="col">Branch</th>
                          <th scope="col">Commit</th>
                          <th scope="col">Trigger</th>
                          <th scope="col">Started</th>
                          <th scope="col">Duration</th>
                        </tr>
                      </thead>
                      <tbody>
                        {builds.map((b) => (
                          <tr
                            key={b.id}
                            className={
                              onOpenBuild ? "builds-row-link" : undefined
                            }
                            onClick={
                              onOpenBuild ? () => openBuild(b) : undefined
                            }
                          >
                            <td className="builds-status-cell">
                              <BuildStatus status={b.status} />
                            </td>
                            <td>
                              <a
                                className="build-link"
                                href={buildPath(
                                  project.name,
                                  b.branch || activeBranch,
                                  b.id,
                                )}
                                onClick={(event) => {
                                  if (!onOpenBuild) return;
                                  event.preventDefault();
                                  event.stopPropagation();
                                  openBuild(b);
                                }}
                              >
                                #{b.number}
                              </a>
                              {b.pinned && (
                                <Pin
                                  className="build-pin"
                                  size={14}
                                  role="img"
                                  aria-label="Pinned"
                                />
                              )}
                              {b.inconsistent && <InconsistentMark />}
                            </td>
                            <td className="build-branch">
                              {b.branch || "—"}
                              {b.pullRequest != null && (
                                <span className="build-meta">
                                  {" "}
                                  {pullRequestLabel(
                                    b.pullRequestProvider,
                                    b.pullRequest,
                                  )}
                                </span>
                              )}
                            </td>
                            <td>
                              <code
                                className="build-commit"
                                title={b.revision ?? undefined}
                              >
                                {shortRevision(b.revision)}
                              </code>
                            </td>
                            <td className="build-meta">
                              {triggerLabel(b.trigger, b.pullRequestProvider)}
                            </td>
                            <td className="build-meta">{startedAt(b)}</td>
                            <td className="build-meta">{duration(b)}</td>
                          </tr>
                        ))}
                      </tbody>
                    </table>
                  </div>
                )}
                {buildsReady && nextBefore != null && (
                  <div className="mt-3 flex justify-end">
                    <Button
                      type="button"
                      size="icon-sm"
                      variant="outline"
                      title={t("buildHistory.loadMore")}
                      aria-label={t(
                        history?.pending
                          ? "buildHistory.loading"
                          : "buildHistory.loadMore",
                      )}
                      aria-busy={history?.pending != null}
                      disabled={history?.pending != null}
                      onClick={() => void loadOlderBuilds()}
                    >
                      <ChevronDown aria-hidden="true" size={16} />
                    </Button>
                  </div>
                )}
                {buildsReady && history?.failed && (
                  <p className="error-message" role="alert">
                    {t("buildHistory.loadFailed")}
                  </p>
                )}
              </CardContent>
            </Card>
          </TabsContent>
          <TabsContent value="commits">
            <ProjectCommits
              name={project.name}
              branch={activeBranch}
              load={load}
              onOpenBuild={onOpenBuild}
            />
          </TabsContent>
        </Tabs>
      </div>
    </main>
  );
}

function addHistoryPage(history, page, requestId, before) {
  const nextBefore = page.nextBefore ?? null;
  const firstCovered = nextBefore ?? 0;
  let pendingRefreshFloor = history.pendingRefreshFloor ?? null;
  if (
    before == null &&
    history.pending != null &&
    requestId > history.pending
  ) {
    pendingRefreshFloor = Math.min(
      pendingRefreshFloor ?? firstCovered,
      firstCovered,
    );
  }
  // A newer refresh may have covered some or all of the in-flight older page.
  if (before != null && pendingRefreshFloor === 0) return history;

  const rows = new Map(history.rows);
  const returnedIds = new Set(page.builds.map((build) => build.id));
  for (const [id, cached] of rows) {
    const number = cached.build.number;
    if (
      cached.requestId < requestId &&
      number >= firstCovered &&
      (before == null || number < before) &&
      !returnedIds.has(id)
    ) {
      rows.delete(id);
    }
  }
  for (const build of page.builds) {
    // Newer refreshes also take precedence for builds they omitted.
    if (
      before != null &&
      pendingRefreshFloor != null &&
      build.number >= pendingRefreshFloor
    ) {
      continue;
    }
    if (!rows.has(build.id) || rows.get(build.id).requestId < requestId) {
      rows.set(build.id, { build, requestId });
    }
  }

  // An older page covers all numbers below its request cursor down to nextBefore.
  // A null nextBefore means it reached the end. Keep disjoint ranges pageable.
  const newest = before ?? page.builds[0]?.number ?? 0;
  if (before == null && nextBefore == null) {
    return {
      ...history,
      rows,
      ranges: [{ newest, nextBefore }],
      pendingRefreshFloor,
    };
  }
  const ranges = [...history.ranges, { newest, nextBefore }].sort(
    (a, b) => b.newest - a.newest,
  );
  const merged = [];
  for (const range of ranges) {
    const previous = merged.at(-1);
    if (previous?.nextBefore === null) break;
    if (previous && previous.nextBefore <= range.newest + 1) {
      previous.nextBefore =
        range.nextBefore == null
          ? null
          : Math.min(previous.nextBefore, range.nextBefore);
    } else {
      merged.push({ ...range });
    }
  }
  return { ...history, rows, ranges: merged, pendingRefreshFloor };
}
