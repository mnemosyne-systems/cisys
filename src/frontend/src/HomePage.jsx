/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

import React, { useEffect, useState } from "react";
import { useTranslation } from "react-i18next";
import {
  FolderGit2,
  Hammer,
  Loader,
  LockKeyhole,
  LockKeyholeOpen,
  XCircle,
} from "lucide-react";
import { Card, CardContent } from "./components/ui/card";
import { Badge } from "./components/ui/badge";
import PageHeader from "./components/layout/PageHeader";
import { StatTile } from "./PublicStats";
import BuildStatus from "./BuildStatus";
import { buildPath, shortRevision, triggerLabel } from "./build-format";
import { projectPath } from "./project-paths";
import { formatDateTime, formatNumber } from "./i18n";

const ROLES = new Set(["admin", "lead", "member"]);

/**
 * The signed-in user's home page: their projects, the newest builds in those
 * projects and what is running or queued. Read only, one request to /api/home.
 */
export default function HomePage({ api, onOpenProject, onOpenBuild }) {
  const { t } = useTranslation();
  const [home, setHome] = useState(null);
  const [error, setError] = useState("");

  useEffect(() => {
    let cancelled = false;
    api("/home")
      .then((data) => {
        if (!cancelled) {
          setHome(data);
        }
      })
      .catch((e) => {
        if (!cancelled) {
          setError(e.message);
        }
      });
    return () => {
      cancelled = true;
    };
  }, [api]);

  function roleLabel(role) {
    if (!role) {
      return "—";
    }
    const key = role.toLowerCase();
    return ROLES.has(key) ? t(`roles.${key}`) : role;
  }

  return (
    <main id="home" className="page-container">
      <PageHeader title={t("home.title")} subtitle={t("home.subtitle")} />
      {error ? (
        <div className="error-message" role="alert">
          {error}
        </div>
      ) : home == null ? (
        <p className="loading-state" role="status">
          {t("home.loading")}
        </p>
      ) : (
        <>
          <section aria-label={t("home.countsTitle")}>
            <div className="stats-grid">
              <StatTile
                icon={FolderGit2}
                label={t("home.projects")}
                value={formatNumber(home.counts.projects)}
              />
              <StatTile
                icon={Loader}
                label={t("home.running")}
                value={formatNumber(home.counts.running)}
              />
              <StatTile
                icon={Hammer}
                label={t("home.queued")}
                value={formatNumber(home.counts.queued)}
              />
              <StatTile
                icon={XCircle}
                label={t("home.failing")}
                value={formatNumber(home.counts.failing)}
              />
            </div>
          </section>

          <section className="mt-8" aria-labelledby="home-projects-heading">
            <h2 id="home-projects-heading" className="report-heading">
              {t("home.projectsTitle")}
            </h2>
            {home.projects.length === 0 ? (
              <p>{t("home.empty")}</p>
            ) : (
              <Card className="project-card builds-panel">
                <CardContent>
                  <div className="builds-table-wrap">
                    <table className="builds-table">
                      <thead>
                        <tr>
                          <th scope="col">{t("home.project")}</th>
                          <th scope="col">{t("home.role")}</th>
                          <th scope="col">{t("home.lastBuild")}</th>
                          <th scope="col">{t("home.running")}</th>
                          <th scope="col">{t("home.queued")}</th>
                        </tr>
                      </thead>
                      <tbody>
                        {home.projects.map((project) => (
                          <tr key={project.id}>
                            <td>
                              <a
                                className="build-link"
                                href={projectPath(project.name)}
                                onClick={(event) => {
                                  if (!onOpenProject) return;
                                  event.preventDefault();
                                  onOpenProject(project.name);
                                }}
                              >
                                {project.name}
                              </a>{" "}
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
                                {project.privateRepository
                                  ? t("projects.privateBadge")
                                  : t("projects.publicBadge")}
                              </Badge>
                            </td>
                            <td>{roleLabel(project.effectiveRole)}</td>
                            <td>
                              {project.lastBuild ? (
                                <a
                                  className="build-link"
                                  href={buildPath(
                                    project.name,
                                    project.lastBuild.branch,
                                    project.lastBuild.id,
                                  )}
                                  onClick={(event) => {
                                    if (!onOpenBuild) return;
                                    event.preventDefault();
                                    onOpenBuild(
                                      project.name,
                                      project.lastBuild.branch,
                                      project.lastBuild.id,
                                    );
                                  }}
                                >
                                  #{project.lastBuild.number}
                                </a>
                              ) : (
                                t("home.noLastBuild")
                              )}
                              {project.lastBuild && (
                                <>
                                  {" "}
                                  <BuildStatus
                                    status={project.lastBuild.status}
                                  />
                                </>
                              )}
                            </td>
                            <td>{project.running}</td>
                            <td>{project.queued}</td>
                          </tr>
                        ))}
                      </tbody>
                    </table>
                  </div>
                </CardContent>
              </Card>
            )}
          </section>

          <section className="mt-8" aria-labelledby="home-builds-heading">
            <h2 id="home-builds-heading" className="report-heading">
              {t("home.recentTitle")}
            </h2>
            {home.builds.length === 0 ? (
              <p>{t("home.noBuilds")}</p>
            ) : (
              <Card className="project-card builds-panel">
                <CardContent>
                  <div className="builds-table-wrap">
                    <table className="builds-table">
                      <thead>
                        <tr>
                          <th scope="col">
                            <span className="sr-only">{t("home.status")}</span>
                          </th>
                          <th scope="col">{t("home.build")}</th>
                          <th scope="col">{t("home.project")}</th>
                          <th scope="col">{t("home.branch")}</th>
                          <th scope="col">{t("home.commit")}</th>
                          <th scope="col">{t("home.trigger")}</th>
                          <th scope="col">{t("home.started")}</th>
                        </tr>
                      </thead>
                      <tbody>
                        {home.builds.map((build) => (
                          <tr key={build.id}>
                            <td className="builds-status-cell">
                              <BuildStatus status={build.status} />
                            </td>
                            <td>
                              <a
                                className="build-link"
                                href={buildPath(
                                  build.projectName,
                                  build.branch,
                                  build.id,
                                )}
                                onClick={(event) => {
                                  if (!onOpenBuild) return;
                                  event.preventDefault();
                                  onOpenBuild(
                                    build.projectName,
                                    build.branch,
                                    build.id,
                                  );
                                }}
                              >
                                #{build.number}
                              </a>
                            </td>
                            <td>
                              <a
                                className="build-link"
                                href={projectPath(build.projectName)}
                                onClick={(event) => {
                                  if (!onOpenProject) return;
                                  event.preventDefault();
                                  onOpenProject(build.projectName);
                                }}
                              >
                                {build.projectName}
                              </a>
                            </td>
                            <td className="build-branch">
                              {build.branch || "—"}
                            </td>
                            <td>
                              <code
                                className="build-commit"
                                title={build.revision ?? undefined}
                              >
                                {shortRevision(build.revision)}
                              </code>
                            </td>
                            <td>{triggerLabel(build.trigger)}</td>
                            <td>
                              {build.startedAt
                                ? formatDateTime(build.startedAt)
                                : "—"}
                            </td>
                          </tr>
                        ))}
                      </tbody>
                    </table>
                  </div>
                </CardContent>
              </Card>
            )}
          </section>
        </>
      )}
    </main>
  );
}
