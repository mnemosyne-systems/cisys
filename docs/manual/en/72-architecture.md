\newpage

# Architecture

## Backend

[**cisys**](https://github.com/mnemosyne-systems/cisys) is built on [Java](https://en.wikipedia.org/wiki/Java_(programming_language)) 25 and [Quarkus](https://quarkus.io/) 4.0 using [PostgreSQL](https://www.postgresql.org/) as the database.

The sources are in `src/backend/main/java/ai/mnemosyne/cisys`.

* The data model uses JPA entities backed by [Hibernate ORM Panache](https://quarkus.io/guides/hibernate-orm-panache):
    * projects and access: `Project`, `ProjectMember`, `Team`, `TeamMember`, `ProjectBranch`, `ProjectPullRequest`, `ProjectSecret`
    * builds: `Build`, `BuildComment`, `BuildReport`, `BuildSchedule`, `Builder`, `BuilderEnrolment`
    * webhooks and notifications: `ProjectWebhook`, `WebhookDelivery`, `NotificationPreference`, `NotificationDelivery`
    * administration: `Settings`, `Branding`, `AllowedImage`, `NetworkHost`, `ReportPlugin`, `AuditEvent`, `Article`
* HTTP endpoints use JAX-RS via [Quarkus REST](https://quarkus.io/guides/rest):
    * projects: `ProjectResource` (`/api/session`, `/api/projects`), `ProjectTeamResource` (`/api/projects/{projectId}/team`), `BranchResource` (`/api/projects/{projectId}/branches`), `ProjectSecretResource` (`/api/projects/{id}/secrets`), `WebhookResource` (`/api/projects/{projectId}/webhooks`) and `BuildScheduleResource` (`/api/projects/{id}/schedules`)
    * builds: `BuildResource` (`/api/projects/{projectId}/builds`), `BuildCommentResource` (`/api/projects/{projectId}/builds/{buildId}/comments`) and `BuildQueueResource` (`/api/queue`)
    * project pages, also for visitors who are not signed in: `ProjectPageResource` (`/api/project-pages/{name}`), `ProjectBranchResource` (`.../branches`), `ProjectCommitResource` (`.../commits`) and `BadgeResource` (`/api/badge`)
    * front and home pages: `StatsResource` (`/api/stats/public`) and `PublicResource` (`/api/public/projects`, `/api/public/builds`) for the public front page; `HomeResource` (`/api/home`) for the signed-in home page, with `/admin` for the admins' tiles and `/stats`, `/projects` and `/builds` over the caller's own projects. `PublicResource` and `HomeResource` share `FrontPageData`. `BuildInfoResource` (`/api/build-info`, admins only) returns the version and commit from `git.properties`
    * people: `UserResource` (`/api/users`), `TeamResource` (`/api/teams`) and `NotificationPreferenceResource` (`/api/profile/notifications`)
    * builders: `BuilderAdminResource` (`/api/builders`) and `BuilderResource` (`/api/builder`, the agent protocol)
    * administration: `SettingsResource` (`/api/settings`, with one sub-path per tab such as `/general`, `/retention`, `/builds`, `/checkout`, `/artifacts`, `/performance`, `/polling`, `/pull-requests` and `/schedules`), `BrandingResource` (`/api/branding`), `ImageResource` (`/api/images`), `NetworkHostResource` (`/api/network-hosts`), `ReportPluginResource` (`/api/report-plugins`), `AuditResource` (`/api/audit`), `BuildStatisticsResource` (`/api/reports/builds`) and `ArticleResource` (`/api/articles`)
* `@Scheduled` jobs do the timed work: `CommitPoller` discovers new commits and pull requests and queues builds, `ScheduledBuilds` fires build schedules, `BuildRetention` removes expired builds, and `WebhookDispatcher` and `NotificationDispatcher` deliver webhooks and notifications. There is no inbound push endpoint.
* `ProjectCommitResource` reads branch history from the project's bare mirror under the same per-project mirror lock as the poller. It groups builds by revision and falls back to build-derived history when the mirror directory or branch is absent, including for a private project without a configured credential. It exposes at most the newest 5000 commits and reports `HISTORY_LIMIT` only when older history exists beyond that window; `skip` ranges from 0 to 5000, `limit` from 1 to 100, and the page size is 50. A busy mirror is 503 with `Retry-After`; a genuine mirror read failure is 502.
* `BuildLogs` stores each build log as one PostgreSQL large object, using JDBC and the pgjdbc `LargeObjectManager` directly rather than Hibernate. Output is appended while the build runs and streamed back from `/api/projects/{projectId}/builds/{buildId}/log`, about 1 MB per short transaction, so a log is never held in memory whole. cisys supports PostgreSQL only.
* `BuildRunner` owns the database and queue side of builds. It fetches repositories with [JGit](https://www.eclipse.org/jgit/), claims `QUEUED` builds in request order up to the concurrency limit set under Settings or in configuration, and stops the running builds whose cancellation was requested on each dispatcher tick. It then hands one attempt to `LocalBuildExecutor`.
* `LocalBuildExecutor` runs the execution body in a container. It has no Quarkus, database, Panache, Hibernate or JAX-RS dependency, so the remote builder agent reuses it. Everything that touches the server arrives through `BuildExecution`: the build policy (limits, timeout, allowlist and allowed images), the log factory, per-build progress and cancellation adapters, the workspace checkout, the cache, project secrets, reports, artifacts and the network proxy. Report plugin resolution stays in `BuildRunner`, behind the `BuildExecution.ReportRunner` port. `WorkspaceSource` has a single implementation, the checkout lambda that `BuildRunner` supplies. A remote build supplies no cache, no project secrets and a no-op reports runner, because they stay on the server (a workflow that declares a secret fails on a remote build); it supplies the agent's network proxy, configured with the job's ports.
* `BuildRuntime` holds the container-runtime primitives: running and streaming commands, tagging and untagging images, image inspection and cleanup. Like the executor it has no database or CDI dependency. The systemd cgroup capability is probed once per runtime instance and cached. Commands use the Docker or Podman command line.
* `EgressProxy` is a per-build HTTPS `CONNECT` proxy on a Unix socket. Podman mounts the socket directory into each step, which still runs with `--network=none`; `socat` in the step forwards `127.0.0.1:3128` to it. The proxy allows only the hosts set under Settings → Network (`NetworkHost` rows, checked as a `NetworkAllowlist`; `*` means every public host) on the configured ports, and never protected addresses. `NetworkTemplate` lists the hosts of well-known registries.
* `BuildRetention` is a [scheduled](https://quarkus.io/guides/scheduler) job that deletes each project's expired, unpinned builds in batches with one SQL statement per batch; the `lo_manage` trigger removes their logs.
* Authentication uses [Quarkus OIDC](https://quarkus.io/guides/security-oidc-bearer-token-authentication) in `service` mode with Keycloak realm roles.
* Health and metrics come from the [SmallRye Health](https://quarkus.io/guides/smallrye-health) and [Micrometer](https://quarkus.io/guides/telemetry-micrometer) extensions, exposed as `/health`, `/health/live`, `/health/ready` and `/metrics` on the management interface (port `9000`). They are plain HTTP routes, not Jakarta REST resources, so they are not covered by the authentication of the API. The management interface has no authentication by default. The readiness check includes the database connection and comes from the datasource extension.

Quarkus configuration is in `src/backend/main/resources/application.properties`. The schema is managed by [Flyway](https://quarkus.io/guides/flyway) migrations in `src/backend/main/resources/db/migration`, applied at startup; Hibernate only validates it. Databases created before migrations existed are adopted automatically. Until the 1.0 release the whole schema is one repeatable migration, `R__schema.sql`, which is changed in place and must stay idempotent; Flyway reruns it whenever it changes. The migration carries only schema DDL; team data is never repaired by it. Introducing direct project membership requires a database reset for databases created before this change: run `make reset`, which deletes the local PostgreSQL and Keycloak data volumes, including projects, builds and users. New projects automatically assign their creator the LEAD role at creation time; existing membership data is not migrated or repaired. Databases created after the change are not affected, and not every future upgrade requires a reset. The reusable Teams feature needs no reset: `R__schema.sql` adds its tables and the project's `teamid` column to existing databases.

## Frontend

The frontend is in `src/frontend`. It is a [React](https://react.dev/) application bundled with [Vite](https://vite.dev/) and styled with [Tailwind CSS](https://tailwindcss.com/) and [shadcn/ui](https://ui.shadcn.com/) components. The entry point is `src/main.jsx`.

Authentication uses [keycloak-js](https://www.keycloak.org/securing-apps/javascript-adapter) with PKCE. The API and Keycloak addresses are read at runtime from `window.cisysConfig`, which `/config.js` sets, so a built bundle can move to another host without a rebuild; without it the frontend uses `http://localhost:9080/api` and `http://localhost:9180` for development.

The `src/components` directory and `src/lib/utils.ts` were copied from [BilletSys](https://github.com/mnemosyne-systems/billetsys) under the Eclipse Public License 2.0. Most ticket-specific components are reference code and require their original supporting modules before use.

## Entity Model

```mermaid
erDiagram
    PROJECT {
        BIGINT id PK
        STRING name
        STRING repository_url
        BOOLEAN private_repository
        STRING owner_subject
        BIGINT build_counter
    }

    BUILD {
        BIGINT id PK
        BIGINT project_id
        BIGINT number
        STRING requested_by
        STRING status
        STRING revision
        STRING branch
        STRING image
        STRING workflow
        STRING image_digest
        INTEGER exit_code
        BOOLEAN log_truncated
        BOOLEAN pinned
        BOOLEAN cancel_requested
        OID log_oid
        TIMESTAMP started_at
        TIMESTAMP finished_at
    }

    BRANDING {
        BIGINT id PK
        STRING name
        STRING header_color
        STRING heading_color
        STRING button_color
        TEXT logo
        TEXT background
    }

    SETTINGS {
        BIGINT id PK
        INTEGER retention_days
        INTEGER retention_max_builds
        INTEGER max_concurrent_builds
        INTEGER max_queued_builds
        INTEGER max_checkout_mib
        INTEGER max_checkout_files
        INTEGER max_build_memory_mib
        INTEGER max_build_cpus
        INTEGER max_build_pids
        STRING article_editors
    }

    BUILD_COMMENT {
        BIGINT id PK
        BIGINT build_id FK
        STRING author_subject
        STRING body
        TIMESTAMP created_at
        TIMESTAMP updated_at
    }

    ARTICLE {
        BIGINT id PK
        STRING title
        STRING body
        STRING author_subject
        TIMESTAMP created_at
        TIMESTAMP updated_at
    }

    PROJECT ||--o{ BUILD : has
    BUILD ||--o{ BUILD_COMMENT : has
```

Users and roles are stored in Keycloak and managed from the Users page through the Keycloak Admin REST API; `owner_subject`, `requested_by` and `projectmember.subject` hold the Keycloak subject. `projectmember.role` decides what a member can do in the project.
