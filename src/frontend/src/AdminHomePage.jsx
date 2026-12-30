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
  BarChart3,
  BookOpen,
  Boxes,
  FolderGit2,
  ListOrdered,
  Newspaper,
  ScrollText,
  Server,
  Settings,
  Users,
} from "lucide-react";
import PageHeader from "./components/layout/PageHeader";
import { articlesPath, manualPath, pagePath } from "./project-paths";
import { formatNumber } from "./i18n";

const ICON = "h-6 w-6 shrink-0 transition-colors";

/**
 * The admins' home page: one tile per administration area, each but Settings with a figure
 * from /api/home/admin. A figure that could not be loaded is left out; the tile still links.
 */
export default function AdminHomePage({
  api,
  onGo,
  onOpenManual,
  onOpenArticles,
  chapters,
}) {
  const { t } = useTranslation();
  const [summary, setSummary] = useState(null);
  const [error, setError] = useState("");

  useEffect(() => {
    let cancelled = false;
    api("/home/admin")
      .then((data) => !cancelled && setSummary(data))
      .catch((e) => !cancelled && setError(e.message));
    return () => {
      cancelled = true;
    };
  }, [api]);

  const number = (value) => (value == null ? "" : formatNumber(value));
  const counted = (key, value) =>
    value == null
      ? ""
      : t(`adminHome.${key}`, { count: value, value: number(value) });
  const s = summary ?? {};
  const tiles = [
    {
      key: "projects",
      icon: <FolderGit2 className={`${ICON} text-[var(--header-bg)]`} />,
      href: pagePath("projects"),
      open: () => onGo("projects"),
      value: counted("projects", s.projects),
    },
    {
      key: "images",
      icon: (
        <Boxes className={`${ICON} text-sky-600 group-hover:text-sky-700`} />
      ),
      href: pagePath("images"),
      open: () => onGo("images"),
      value: counted("images", s.images),
    },
    {
      key: "users",
      icon: (
        <Users
          className={`${ICON} text-emerald-600 group-hover:text-emerald-700`}
        />
      ),
      href: pagePath("users"),
      open: () => onGo("users"),
      value:
        summary == null
          ? ""
          : [
              s.users == null
                ? null
                : t("adminHome.users", {
                    count: s.users,
                    value: number(s.users),
                  }),
              t("adminHome.teams", { count: s.teams, value: number(s.teams) }),
            ]
              .filter(Boolean)
              .join(" · "),
    },
    {
      key: "audit",
      icon: (
        <ScrollText
          className={`${ICON} text-amber-600 group-hover:text-amber-700`}
        />
      ),
      href: pagePath("audit"),
      open: () => onGo("audit"),
      value: counted("events", s.auditEvents),
    },
    {
      key: "queue",
      icon: (
        <ListOrdered
          className={`${ICON} text-violet-600 group-hover:text-violet-700`}
        />
      ),
      href: pagePath("queue"),
      open: () => onGo("queue"),
      value:
        summary == null
          ? ""
          : t("adminHome.queueSummary", {
              running: number(s.running),
              queued: number(s.queued),
            }),
    },
    {
      key: "builders",
      icon: (
        <Server className={`${ICON} text-cyan-600 group-hover:text-cyan-700`} />
      ),
      href: pagePath("builders"),
      open: () => onGo("builders"),
      value: counted("builders", s.builders),
    },
    {
      key: "reports",
      icon: (
        <BarChart3
          className={`${ICON} text-orange-600 group-hover:text-orange-700`}
        />
      ),
      href: pagePath("reports"),
      open: () => onGo("reports"),
      value:
        summary == null
          ? ""
          : t("adminHome.builds", { count: s.builds, value: number(s.builds) }),
    },
    {
      key: "settings",
      icon: (
        <Settings
          className={`${ICON} text-slate-600 group-hover:text-slate-700`}
        />
      ),
      href: pagePath("settings"),
      open: () => onGo("settings"),
    },
    {
      key: "articles",
      icon: (
        <Newspaper
          className={`${ICON} text-indigo-600 group-hover:text-indigo-700`}
        />
      ),
      href: articlesPath(),
      open: () => onOpenArticles(),
      value: counted("articles", s.articles),
    },
    {
      key: "manual",
      icon: (
        <BookOpen
          className={`${ICON} text-teal-600 group-hover:text-teal-700`}
        />
      ),
      href: manualPath(chapters[0]?.slug),
      open: () => onOpenManual(chapters[0]?.slug),
      value: t("adminHome.chapters", {
        count: chapters.length,
        value: number(chapters.length),
      }),
    },
  ];

  return (
    <main id="home" className="page-container">
      <PageHeader title={t("adminHome.title")} />
      {error && (
        <div className="error-message" role="alert">
          {error}
        </div>
      )}
      <nav
        aria-label={t("adminHome.title")}
        className="grid grid-cols-1 gap-4 sm:grid-cols-2 md:grid-cols-3 lg:grid-cols-4"
      >
        {tiles.map((tile) => (
          <a
            key={tile.key}
            href={tile.href}
            onClick={(event) => {
              if (
                event.button !== 0 ||
                event.ctrlKey ||
                event.metaKey ||
                event.shiftKey ||
                event.altKey
              )
                return;
              event.preventDefault();
              tile.open();
            }}
            className="group flex h-36 flex-col overflow-hidden rounded-sm border bg-card p-5 shadow-sm transition-all hover:border-foreground/30"
          >
            <div className="flex h-full flex-col justify-between gap-4">
              <div className="flex items-center gap-3">
                <span aria-hidden="true">{tile.icon}</span>
                <h3 className="min-w-0 flex-1 text-[15px] font-medium tracking-tight text-foreground/90 transition-colors group-hover:text-foreground">
                  {t(`adminHome.tiles.${tile.key}`)}
                </h3>
              </div>
              {tile.value ? (
                <p className="line-clamp-2 text-lg font-medium leading-snug text-muted-foreground">
                  {tile.value}
                </p>
              ) : null}
            </div>
          </a>
        ))}
      </nav>
    </main>
  );
}
