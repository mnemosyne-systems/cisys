# Entity diagram

The entities are defined in `src/backend/main/java/ai/mnemosyne/cisys`. The schema is managed by Flyway migrations in `src/backend/main/resources/db/migration`, and Hibernate validates the entities against it (`quarkus.hibernate-orm.schema-management.strategy=validate`).

```mermaid
erDiagram
    PROJECT {
        BIGINT id PK
        STRING name
        STRING repository_url
        BOOLEAN private_repository
        STRING owner_subject
        BIGINT team_id FK
        STRING pull_request_provider
        INTEGER pull_request_baseline
        BIGINT build_counter
    }

    BUILD {
        BIGINT id PK
        BIGINT project_id
        BIGINT number
        STRING requested_by
        STRING status
        STRING trigger
        STRING trigger_actor
        STRING revision
        STRING branch
        STRING pull_request_provider
        INTEGER pull_request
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

    PROJECT_BRANCH {
        BIGINT id PK
        BIGINT project_id
        STRING branch
        STRING last_seen_revision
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
        BOOLEAN poll_enabled
        STRING poll_granularity
        STRING poll_scope
        INTEGER poll_interval_seconds
        BOOLEAN pull_requests_enabled
        BOOLEAN schedules_enabled
        STRING article_editors
    }

    PROJECT_PULL_REQUEST {
        BIGINT id PK
        BIGINT project_id
        INTEGER number
        STRING last_seen_revision
        STRING last_submitted_revision
        STRING branch
        BOOLEAN ref_present
        TIMESTAMP seen_at
    }

    BUILD_SCHEDULE {
        BIGINT id PK
        BIGINT project_id FK
        STRING branch
        STRING cron
        STRING time_zone
        TIMESTAMP next_run_at
    }

    PROJECT_MEMBER {
        BIGINT id PK
        BIGINT project_id FK
        STRING subject
        STRING role
        TIMESTAMP created_at
    }

    TEAM {
        BIGINT id PK
        STRING name
        STRING owner_subject
        BYTEA token_secret
        TIMESTAMP token_updated_at
        STRING token_updated_by
        TIMESTAMP created_at
    }

    TEAM_MEMBER {
        BIGINT id PK
        BIGINT team_id FK
        STRING subject
        STRING role
        TIMESTAMP created_at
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

    AUDITEVENT {
        BIGINT id PK
        TIMESTAMP occurred_at
        STRING action
        STRING outcome
        STRING actor_subject
        STRING actor_username
        STRING actor_roles
        BIGINT project_id
        STRING project_name
        STRING target_type
        STRING target_id
        STRING target_name
        STRING summary
        JSONB details
        STRING request_id
        STRING http_method
        STRING path
        INTEGER status_code
    }

    PROJECT ||--o{ BUILD : has
    BUILD ||--o{ BUILD_COMMENT : has
    PROJECT ||--o{ PROJECT_BRANCH : watches
    PROJECT ||--o{ PROJECT_PULL_REQUEST : discovers
    PROJECT ||--o{ BUILD_SCHEDULE : schedules
    PROJECT ||--o{ PROJECT_MEMBER : assigns
    TEAM ||--o{ TEAM_MEMBER : includes
    TEAM ||--o{ PROJECT : supplies
```

* `PROJECT.owner_subject` and `BUILD.requested_by` hold the Keycloak subject (`sub`) of the user. `PROJECT_MEMBER.subject` also holds a `sub`.
* `PROJECT_MEMBER.project_id` enforces one direct project-member row per subject per project via a unique `(project_id, subject)` index. Its `role` is the direct project role; team membership is stored separately in `TEAM_MEMBER`.
* `BUILD.project_id` is a plain column, not a foreign key constraint.
* `BUILD_COMMENT.author_subject` holds the `sub` of the author, the only user who may edit the comment; `updated_at` is set on edit. The author, project LEADs and admins may delete it. Comments are deleted with their build.
* `BUILD.number` is unique within a project and taken from `PROJECT.build_counter`, which never goes back.
* `BUILD.logoid` (type `lo`, from the `lo` extension) references the build log, stored as one PostgreSQL large object. It is not mapped in the `Build` entity. The `lo_manage` trigger unlinks the large object when the build is deleted, so no logs are orphaned.
* `BUILD.status` is `QUEUED`, `RUNNING`, `PASSED`, `FAILED` or `CANCELLED`. `BUILD.cancel_requested` is set on a running build until the runner has stopped it.
* `BUILD.trigger` is `MANUAL`, `POLL`, `PULL_REQUEST` or `SCHEDULE`; a poll build stores the actor `poll` in `trigger_actor`, a pull request build stores `pull-request`, and a scheduled build stores `schedule`. A unique partial index keeps at most one build per `(project_id, revision)` for poll builds, whatever branch reached the commit and across restarts; manual builds may share a commit. A second partial unique index keeps at most one build per `(project_id, revision)` for pull request builds too, across pull request numbers. The application also skips a pull request build when any build of the project already has the commit, so a poll or manual build is reused and keeps its trigger. `BUILD.pull_request` and `BUILD.pull_request_provider` are set only for `PULL_REQUEST` builds and are never re-derived from a later repository URL.
* `PROJECT.pull_request_provider` (`GITHUB` or `GITLAB`) is stored when pull request builds are enabled. `PROJECT.pull_request_baseline` is the highest number present when the feature was seeded; a null baseline means the next discovery seeds without building the existing pull requests. A provider or repository URL change clears the cursors and resets the baseline.
* `PROJECT_PULL_REQUEST` is the discovery state of one pull request: the last head seen, the head already submitted or matched to an existing build, the same-repository branch that reaches the head, and whether the ref is still present. Storing the submitted head separately means deleting an old build through retention never rebuilds it. The unique key is `(project_id, number)`.
* `SETTINGS.pull_requests_enabled` (default false) is the global switch for pull request and merge request builds.
* `SETTINGS.schedules_enabled` (default false) is the global switch for scheduled builds.
* `BUILD_SCHEDULE` is a cron schedule for one branch. `next_run_at` is moved forward before the build is queued, so two ticks never queue the same run, and it is always computed from the current time, so downtime queues one missed run, not many. Rows are deleted with their project.
* `PROJECT_BRANCH` is the automatic-build cursor: the last commit cisys queued for each watched branch. A missing row makes the branch seed its tip on the next poll without building anything. The row is removed when the branch disappears, its tip loses the workflow file, or automatic builds are turned off.
* `SETTINGS.poll_enabled` (default true), `poll_granularity` (`PER_COMMIT` or `TIP`), `poll_scope` (`WORKFLOW` or `MAIN_ONLY`) and `poll_interval_seconds` (null uses `cisys.poll.every`) hold the global automatic-build settings.
* `SETTINGS.article_editors` (`ADMIN`, `LEAD` or `MEMBER`, default `ADMIN`) decides who may create, edit and delete articles.
* `ARTICLE` rows are markdown articles readable by anyone. `author_subject` holds the `sub` of the user who created the article.
* `AUDITEVENT` is the append-only audit log. It has **no foreign keys**: `actor_subject`, `actor_username`, `project_id`, `project_name`, `target_id` and `target_name` are snapshots taken when the action happened, so an entry survives the deletion of its project or user. `action` holds a stable action code such as `project.create`, `outcome` is `SUCCESS`, `DENIED` or `FAILURE`, and `details` is a JSON object with allowlisted, redacted values only. `request_id`, `http_method`, `path` and `status_code` describe the request when one was available. Indexes cover time, actor, action, project, outcome and target. The application inserts events but never updates or deletes them and exposes no write API; retention and archive policies are operator-owned.
* `BRANDING` and `SETTINGS` are singleton rows with `id = 1`. Until `SETTINGS` is first saved, its defaults apply.
* `PROJECT_MEMBER.subject` is the Keycloak subject of a user assigned to the project; a subject is assigned once per project, and the rows are deleted with the project.
* Users, roles and credentials live in Keycloak and are not stored in the cisys database. The Users page changes them through the Keycloak Admin REST API.
