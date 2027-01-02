/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

import React, { useEffect, useState } from "react";
import { useTranslation } from "react-i18next";
import { Card, CardContent, CardHeader, CardTitle } from "./components/ui/card";
import BuildStatus from "./BuildStatus";
import { BuildLogPanel } from "./BuildLogView";
import { duration } from "./build-format";

/**
 * The jobs of a build in dependency order, each with its own status, timeout, and expandable log.
 */
export default function BuildJobs({ name, build, load, onRefresh }) {
  const { t } = useTranslation();
  const [state, setState] = useState({ base: "", jobs: [], error: "" });
  const [openIds, setOpenIds] = useState({});
  const base = `/project-pages/${encodeURIComponent(name)}/builds/${build.id}/jobs`;

  useEffect(() => {
    let live = true;
    load(base)
      .then((rows) => {
        if (live) {
          setState({
            base,
            jobs: Array.isArray(rows) ? rows : [],
            error: "",
          });
        }
      })
      .catch((e) => {
        if (!live) return;
        setState({
          base,
          jobs: [],
          error: e.status === 404 ? "" : e.message || t("builds.jobLoadError"),
        });
      });
    return () => {
      live = false;
    };
  }, [load, base, build.status, t]);

  const jobs = state.base === base ? state.jobs : [];
  const error = state.base === base ? state.error : "";

  if (error) {
    return <p role="alert">{error}</p>;
  }
  if (jobs.length === 0) {
    return null;
  }

  return (
    <Card className="project-card">
      <CardHeader>
        <CardTitle>{t("builds.jobsTitle")}</CardTitle>
      </CardHeader>
      <CardContent>
        {jobs.map((job) => {
          const isOpen = Boolean(openIds[job.id]);
          const jobLogPath = `${base}/${job.id}/log`;
          return (
            <details
              key={job.id}
              className="build-row"
              open={isOpen}
              onToggle={(e) => {
                const open = e.currentTarget.open;
                setOpenIds((prev) => ({ ...prev, [job.id]: open }));
              }}
            >
              <summary className="flex flex-wrap items-center gap-2">
                <BuildStatus status={job.status} />
                <span>{job.name}</span>
                <span>{job.status}</span>
                {job.needs?.length > 0 && (
                  <span className="build-meta">
                    {t("builds.jobNeeds", { needs: job.needs.join(", ") })}
                  </span>
                )}
                {job.timeoutMinutes != null && (
                  <span className="build-meta">
                    {t("builds.jobTimeout", { minutes: job.timeoutMinutes })}
                  </span>
                )}
                <span className="build-meta">{duration(job)}</span>
                {job.exitCode != null && (
                  <span className="build-meta">exit {job.exitCode}</span>
                )}
              </summary>
              {isOpen && (
                <BuildLogPanel
                  api={load}
                  logPath={jobLogPath}
                  build={{
                    ...build,
                    status: job.status,
                    logTruncated: job.logTruncated,
                  }}
                  projectName={`${name}-${job.name}`}
                  onRefresh={onRefresh}
                  showMeta={false}
                />
              )}
            </details>
          );
        })}
      </CardContent>
    </Card>
  );
}
