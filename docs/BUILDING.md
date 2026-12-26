# Building cisys

This document describes how to build the project, run it locally, run the tests, and generate the manual.

## Prerequisites

- Java 25 or newer
- Maven
- Node.js 24 and npm
- Docker Compose, or Podman with Compose (PostgreSQL and Keycloak for local development)
- Pandoc and the Eisvogel Pandoc template (only for the PDF manual)

Dependencies and container images must be downloadable. The setup below is for a trusted local machine only.

## Build the project

Install the frontend dependencies:

```bash
cd src/frontend
npm install
```

Installing the frontend dependencies also installs the Git hooks (the `prepare` script in `src/frontend/package.json`). Hooks only install inside a Git checkout; if you unpacked an archive, run `git init` in the project root before `npm install`.

Build the backend:

```bash
mvn package
```

This produces the application artifacts in `target/`. Use `mvn clean package` only when you want to remove previous build output first.

Build the frontend for production:

```bash
cd src/frontend
npm run build
```

The output is written to `src/frontend/dist`. The backend does not serve the frontend; in development the Vite dev server serves it.

## Git hooks

Hooks live in `.husky/`.

* `pre-commit` (fast, on staged files only): `lint-staged` for changes under `src/frontend/`, which runs ESLint on the staged frontend files.

There is no `pre-push` hook; run the full checks (frontend lint and backend tests) with `make test`. Bypass the hook once with `git commit --no-verify`.

## Running cisys

### Support services

From the project root start PostgreSQL and Keycloak:

```bash
docker compose up -d
```

(or `podman compose up -d`). The `compose.yaml` file starts:

- `postgres` (container `cisys-postgres`, PostgreSQL 19) on `127.0.0.1:6432`, database, user and password `cisys`
- `keycloak` (container `cisys-keycloak`, Keycloak 26.8.2, `start-dev`) on `http://localhost:9180`, importing `contrib/keycloak/realm.json`

Wait for Keycloak to become available before using the application. The realm is imported only on the first start; existing Keycloak data is not overwritten. To recreate the local development data, run `make reset` (this deletes the local databases).

The PostgreSQL image keeps each major version's data in its own directory of the `cisys-postgres` volume (`/var/lib/postgresql/<major>/docker`), and the PostgreSQL 19 container refuses to start while the volume still holds PostgreSQL 18 data. Either start fresh with `make reset`, or carry the data across with a dump taken by a temporary PostgreSQL 18 container:

```bash
docker compose stop postgres
docker run -d --name cisys-pg18 -e POSTGRES_PASSWORD=cisys -v cisys_cisys-postgres:/var/lib/postgresql postgres:18
docker exec cisys-pg18 pg_dump -U cisys -Fc cisys > cisys.dump
docker rm -f cisys-pg18
docker run --rm -v cisys_cisys-postgres:/var/lib/postgresql postgres:19 rm -rf /var/lib/postgresql/18 /var/lib/postgresql/19
docker compose up -d postgres
docker compose exec -T postgres pg_restore -U cisys -d cisys --clean --if-exists < cisys.dump
```

Build logs are stored as large objects, which `pg_dump` includes. Restore before starting cisys, so Flyway finds the existing schema.

Introducing direct project membership requires a database reset for databases created before this change: run `make reset`, which deletes the local PostgreSQL and Keycloak data volumes, including projects, builds and users. New projects automatically assign their creator the LEAD role at creation time; existing membership data is not migrated or repaired. Databases created after the change are not affected, and not every future upgrade requires a reset. The reusable Teams feature needs no reset: `R__schema.sql` adds its tables and the project's `teamid` column to existing databases. The primary keys are identity columns now, and `R__schema.sql` converts an existing database in place, so that needs no reset either.

Signing out returns to the public front page, which needs `http://localhost:6173/*` as a valid post-logout redirect URI on the `cisys-ui` client. Realms imported before this setting was added must either be re-imported with `make reset` or updated in the Keycloak admin console (Clients → `cisys-ui` → Valid post logout redirect URIs).

When cisys shuts down it signs all users out of the `cisys` realm through the `cisys-backend` service account, so everyone signs in again after a restart. A live reload keeps the sessions, and so does a crash, as nothing can run at that point. A Keycloak realm created before this client was added logs a warning instead; run `make reset` to import it. Access tokens that were already issued stay valid until they expire, by default within 5 minutes.

### Backend

```bash
mvn quarkus:dev
```

The backend listens on <http://localhost:9080>. The Quarkus configuration is in `src/backend/main/resources/application.properties`.

It also serves the monitoring endpoints of the Quarkus health and metrics extensions on the management interface, a separate HTTP server on <http://localhost:9000>:

| URL | Purpose |
| :--- | :------ |
| <http://localhost:9000/health> | All health checks |
| <http://localhost:9000/health/live> | Liveness |
| <http://localhost:9000/health/ready> | Readiness, including the database check |
| <http://localhost:9000/metrics> | Metrics in the Prometheus exposition format |

The management interface has no authentication by default and ignores an `Authorization` header. In a production build it binds to `0.0.0.0` like the main HTTP server, because `quarkus.management.host` is not overridden; do not expose port `9000` to untrusted networks, keep it on an internal network or behind a firewall. Set `quarkus.management.host` or `QUARKUS_MANAGEMENT_HOST` to bind it to another address. See [SECURITY.md](SECURITY.md).

### Frontend

In a second terminal:

```bash
cd src/frontend
npm run dev
```

The application is available at <http://localhost:6173>.

### Local accounts

| Role   | Username / password |
| :----- | :------------------ |
| Member | `member` / `member` |
| Lead   | `lead` / `lead`     |
| Admin  | `admin` / `admin`   |

The Keycloak admin console is at <http://localhost:9180/admin> with `admin` / `admin`.

### Running without Compose

If you prefer not to use Compose, run PostgreSQL and Keycloak yourself and point cisys at them with the environment variables below. The Keycloak realm must be named `cisys` with the realm roles `member`, `lead` and `admin` and a public client `cisys-ui` using PKCE; `contrib/keycloak/realm.json` can be imported for this.

### Environment variables

| Variable            | Default                                  | Description                                          |
| :------------------ | :--------------------------------------- | :--------------------------------------------------- |
| `KEYCLOAK_URL`      | `http://localhost:9180`                  | Keycloak base URL (the `cisys` realm is appended)    |
| `CISYS_CORS_ORIGINS` | `http://localhost:6173,http://localhost:9180` | Comma-separated exact origins allowed by CORS; never use `*` |
| `SESSION_INVALIDATE_ON_SHUTDOWN` | `false` | Signs all users out of the realm, including other applications' users, when cisys shuts down |
| `KEYCLOAK_ADMIN_CLIENT_ID` | `cisys-backend` | Keycloak service account used to sign users out |
| `KEYCLOAK_ADMIN_CLIENT_SECRET` | `cisys` | Secret of that service account |
| `STATS_CACHE_SECONDS` | `30` | How long the public front-page statistics are cached on the server |
| `PUBLIC_LOG_MAX_BYTES` | `2097152` | Maximum log bytes returned to an anonymous request |
| `PUBLIC_RATE_LIMIT_REQUESTS` | `120` | Anonymous requests per client per window; `0` disables the limiter |
| `PUBLIC_RATE_LIMIT_WINDOW_SECONDS` | `60` | Length of the anonymous rate-limit window |
| `PUBLIC_RATE_LIMIT_MAX_CLIENTS` | `10000` | Upper bound on tracked client addresses |
| `PROXY_ADDRESS_FORWARDING` | `false` | Takes the client address from `X-Forwarded-For`, behind a reverse proxy |
| `TRUSTED_PROXIES` | not set | Comma-separated proxy addresses or CIDR ranges whose forwarded address is used |
| `POLL_EVERY` | `60s` | How often automatic builds poll each project's repository |
| `POLL_TICK` | `10s` | How often the timer checks whether the interval has elapsed |
| `POLL_MAX_COMMITS` | `1000` | Safety net for commits queued per branch in one tick |
| `POLL_MIRROR_DIR` | `~/.cisys/mirrors` | One bare mirror per project; must not be under `java.io.tmpdir` |
| `POLL_MIRROR_MAX_MIB` | `4096` | Mirror size limit per project in MiB; `0` turns it off |
| `SCHEDULE_MAX_DELAY` | `1h` | How late a scheduled build may still start after a failed fetch, a slow check or downtime |
| `DB_URL`            | `jdbc:postgresql://localhost:6432/cisys` | JDBC URL                                             |
| `DB_USER`           | `cisys`                                  | Database user                                        |
| `DB_PASSWORD`       | `cisys`                                  | Database password                                    |
| `CISYS_GIT_*`       | not set                                  | Read-only Git provider tokens referenced by an admin-only project credential or per-build reference |
| `CISYS_MASTER_KEY_FILE` | `~/.cisys/master.key`                | Master key file for encrypted team Git tokens and webhook secrets |
| `CISYS_GIT_ALLOWED_HOSTS` | `github.com,gitlab.com`            | HTTPS hosts that may be cloned                       |
| `CISYS_GIT_ALLOWED_PORTS` | `443`                              | Ports that may be used; keep `443` in the list       |
| `CISYS_GIT_ALLOWED_NETWORKS` | not set                        | Private CIDR ranges that may be fetched, for a local server |
| `CISYS_GIT_INSECURE_TLS_HOSTS` | not set                     | Hosts whose self-signed certificate is accepted      |

A production build refuses to start while `DB_PASSWORD` or `KEYCLOAK_ADMIN_CLIENT_SECRET` is empty or still `cisys`, or while `PROXY_ADDRESS_FORWARDING` is on without `TRUSTED_PROXIES`. Development mode and tests keep the defaults.

Team tokens are bound to their team id, and webhook secrets to their project id, with AES-256-GCM authenticated encryption. A public project never uses its team's token.

The runner executes repository-controlled code. Read the **Builds** chapter of the manual and [SECURITY.md](SECURITY.md) before using it.

### Master key

The encryption key is derived from a master key file, as in pgmoneta. Create it once, as the user that runs cisys and not as root, after `mvn compile` or `mvn package`:

```bash
contrib/cisys-admin master-key -g
```

This writes `~/.cisys/master.key` with a random 64-character key; the directory gets mode `0700` and the file `0600`. Instead of `-g`, set `CISYS_MASTER_KEY` to choose the key (at least 8 characters), or leave both out to be prompted. `CISYS_MASTER_KEY_FILE` changes the path for both the command and the server. An existing file is never replaced.

The file holds the base64 key and a base64 random salt; the AES-256 key is derived from them with PBKDF2-HMAC-SHA256 and 600,000 iterations when the first token or secret is used, then cached. The server refuses the file if it or its directory is accessible to group or others.

The application still starts without the file, but team-token writes return `503` and webhooks cannot be added or rotated; a file created later is used without a restart. Keep the file out of the repository and back it up: if it is lost or replaced, stored team tokens must be re-entered and webhook secrets rotated. There is no key-rotation support.

When upgrading from `CISYS_SECRET_KEY`, create the master key file and keep `CISYS_SECRET_KEY` set. At startup cisys re-encrypts the stored team tokens and webhook secrets with the master key; the webhook secrets stay the same, so receivers need no change. Remove `CISYS_SECRET_KEY` once the startup log no longer warns about stored credentials.

### Running the built frontend on another origin

The frontend is a static bundle (`npm --prefix src/frontend run build`, output in `src/frontend/dist`). cisys does not serve it: a static host or a reverse proxy serves the bundle and forwards `/api` to the backend. `deploy/` has a supported single-host setup with Caddy, described in the **Installing** chapter of the manual; this section covers the endpoints the bundle uses on any other host.

The bundle reads its endpoints at runtime from `/config.js` (copied from `src/frontend/public/config.js` into `dist`). Edit `config.js` next to `index.html`; no rebuild is needed:

```js
window.cisysConfig = {
  apiUrl: "https://ci.example.com/api",
  keycloakUrl: "https://sso.example.com",
  realm: "cisys",
  clientId: "cisys-ui",
};
```

Leave a key out to keep the local development default for it. For a non-localhost deployment:

- **Backend CORS.** Set `CISYS_CORS_ORIGINS` to the exact frontend origins, for example `https://ci.example.com`. Use scheme, host and port, list them comma-separated, and never use `*`. The defaults are `http://localhost:6173,http://localhost:9180`.
- **Keycloak realm.** On the `cisys-ui` client, add the deployed frontend origin to **Valid redirect URIs**, **Valid post logout redirect URIs** and **Web origins**. The development values are `http://localhost:6173/*` (and `http://localhost:6173` for web origins). A realm imported before this can be updated in the Keycloak admin console.

The default `config.js` is empty, so the dev setup runs unchanged on `http://localhost:6173` with the defaults above.

## Run tests

Backend tests run against a real PostgreSQL that Quarkus Dev Services starts in a container (`postgres:19`), so Docker or Podman must be running. Flyway applies the migrations and Hibernate validates the schema, as in production. OIDC is disabled and `@TestSecurity` supplies users, so Keycloak is not needed, and the `make platform-start` database is not used:

```bash
mvn test
```

An opt-in smoke test runs a real build of a local repository's workflow in an `alpine:3.23` container. It needs a trusted Linux host with Podman 5 or later (or Docker) and `alpine:3.23` pulled (`podman pull docker.io/library/alpine:3.23`). CI runs it with Podman on Ubuntu 26.04, together with the remote agent end-to-end test:

```bash
CISYS_RUNNER_SMOKE=true mvn -Dtest=RunnerSmokeTest test
```

Check the frontend:

```bash
cd src/frontend
npm run lint
npm run build
```

## Build documentation

Generate the English manual as HTML and PDF (Eisvogel) into `target/`:

```bash
mvn -Pmanual-docs generate-resources
```

or run the script directly:

```bash
cd docs/manual/en
./generate-manual.sh
```

Generated files:

- `target/cisys-en.html`
- `target/cisys-en.pdf`

Pass a directory as the first argument to write the output elsewhere. If the Eisvogel template is stored in a non-standard location, set `EISVOGEL_TEMPLATE`. See [DEVELOPERS.md](DEVELOPERS.md) for the required packages.

If PDF generation fails with `Mismatched LaTeX support files detected`, refresh the XeLaTeX format and rerun:

```bash
fmtutil-user --byfmt xelatex
```

If your TeX installation is managed system-wide and the user refresh does not help, rebuild the system format instead with `sudo fmtutil-sys --byfmt xelatex`.

## Makefile

The `Makefile` wraps the common commands. The `frontend` target runs `npm ci` when dependencies are missing or when `src/frontend/package.json` or `package-lock.json` changes.

The targets are

* `all` - Clean, lint and run (Default)
* `setup` - Install frontend dependencies and the Git hooks
* `clean` - Clean
* `lint` - Run the frontend ESLint check
* `check` - Run the frontend checks (lint and build), as CI does
* `format` - Format the backend and the whole `src/frontend` folder (Prettier)
* `format-check` - Check formatting of all files without changing them, as CI does
* `checkstyle` - Run the Checkstyle rules, including JavaDoc on public and protected types and methods (see `checkstyle.xml`)
* `build` - Build the frontend
* `run` - Run the backend and the frontend in development mode
* `test` - Run the frontend lint, the formatting and Checkstyle checks and the backend test cases
* `docs` - Generate the manual
* `platform-start` - Start compose services (PostgreSQL + Keycloak)
* `platform-stop` - Stop the compose services
* `reset` - Stop the compose services and delete their data volumes, after confirmation
* `full` - Run everything (platform-start, clean, frontend, lint, test, build, docs, run)

The `platform-start`, `platform-stop` and `reset` targets use Podman Compose when available, otherwise Docker Compose.

## Windows

Use Docker Desktop with its WSL 2 backend and Ubuntu. Extract or clone the project into your Ubuntu home directory, install Java, Maven, Node.js 24 and npm inside Ubuntu, and follow the steps above from an Ubuntu terminal. Open
<http://localhost:6173> in your Windows browser.

## Run a builder agent

A remote builder agent claims builds from a running cisys server and executes them with Podman on
the builder host. The agent uses the server's source archive and never opens the server database.
Podman 5 or later is required on the builder host.

The standard build is a Quarkus fast-jar: it produces the `target/quarkus-app` directory, not an
executable `*-runner.jar`. Build the project on the builder host (or copy the `target/quarkus-app`
directory there) and run the agent from it, using the fast-jar classpath:

```sh
install -m 600 /dev/null /etc/cisys/builder-credential
printf '%s' "$BUILDER_CREDENTIAL" > /etc/cisys/builder-credential

CISYS_AGENT_SERVER=https://cisys.example.com \
CISYS_AGENT_CREDENTIAL=/etc/cisys/builder-credential \
CISYS_AGENT_SLOTS=2 \
java -cp 'target/quarkus-app/app/*:target/quarkus-app/lib/main/*:target/quarkus-app/lib/boot/*' \
  ai.mnemosyne.cisys.AgentMain
```

On Windows, use `;` instead of `:` as the classpath separator.

The server that hosts the builders needs the feature and a dedicated archive directory:

```sh
CISYS_BUILDERS_ENABLED=true \
CISYS_BUILDERS_SOURCE_ARCHIVE_DIR=/var/lib/cisys/source-archives \
java -jar target/quarkus-app/quarkus-run.jar
```

The builder API requires TLS unless the request comes from loopback or
`CISYS_BUILDERS_ALLOW_INSECURE=true` is set for local development. Builder credentials are opaque
tokens verified by `BuilderAuthFilter`; they are not OIDC access tokens. The server therefore sets
`quarkus.http.auth.proactive=false` in `application.properties`: authentication happens on demand,
so OIDC never introspects a builder credential, while user endpoints still require OIDC through
their `@Authenticated` annotations. That property is fixed at build time, so do not try to
override it in the runtime environment.

| Variable | Default | Meaning |
| :-- | :-- | :-- |
| `CISYS_AGENT_SERVER` | required | Server base URL. Must be `https` unless `CISYS_AGENT_INSECURE=true`. |
| `CISYS_AGENT_CREDENTIAL` | required | Credential file. It must not be group- or world-readable (mode 600); the agent refuses to start otherwise. |
| `CISYS_AGENT_SLOTS` | `1` | Builds the agent may run at once. |
| `CISYS_AGENT_WORK` | `${java.io.tmpdir}/cisys-agent` | Temporary source archive and workspace root. |
| `CISYS_AGENT_CHUNK_BYTES` | `262144` | Log chunk size sent to the server. |
| `CISYS_AGENT_INSECURE` | `false` | Development only: allow a plain-HTTP server URL. |

The agent sends a random session id per process, heartbeats the builds it is preparing or running,
downloads the source archive and verifies its size and SHA-256, acknowledges the start, and only
then starts the container. Build output is uploaded in ordered chunks and the result is retried until
the server accepts it. A job the agent cannot run is reported `FAILED` with a reason; it is never
placed back on the queue. The wire protocol and its state machine are documented in
[BUILDER_PROTOCOL.md](BUILDER_PROTOCOL.md).

Network access matches a local build: the job carries the server's `cisys.build.network.ports`, and
the agent's egress proxy enforces the same hosts and ports. Some features do not run remotely. The
build cache lives on the server, so a remote build neither reads nor writes it; report plugins run
and store their results on the server, so remote builds have no reports; and project build secrets
are not delivered to remote builders, so a remote workflow that declares secrets fails rather than
running with empty values. Artifacts are still collected and uploaded as usual.

Disabling `CISYS_BUILDERS_ENABLED` stops new claims and presence tracking, but the lease reaper
keeps running. A remote build that was already running when the feature was disabled cannot renew
its lease and is failed after the normal lease and grace windows instead of staying `RUNNING`
indefinitely. Drain or stop running builds before disabling the feature if they should finish
normally.
