# Security

This is an early-stage project. The default configuration is for a **trusted local machine only**: it uses development credentials, plain HTTP, Keycloak development mode and permissive database schema management. Do not expose it to the Internet.

To report a vulnerability, contact the maintainers privately (see [AUTHORS](../AUTHORS)) rather than opening a public issue.

## Roles

The Keycloak realm roles are `member`, `lead` and `admin`. A user without one of these roles is rejected with `403 Forbidden`.

The default users installed by `contrib/keycloak/realm.json` in the development environment are

* Member: `member` / `member`
* Lead: `lead` / `lead`
* Admin: `admin` / `admin`

The Keycloak admin console (<http://localhost:9180/admin>) uses `admin` / `admin`. The `cisys-backend` service account, which signs users out when cisys shuts down and manages users for the Users page, uses the secret `cisys` and needs the realm-management roles `manage-users`, `view-users` and `view-realm`. A realm imported before these roles were added to `contrib/keycloak/realm.json` needs them granted in the Keycloak admin console, or `make reset`. Replace all of these credentials before any shared deployment; a production build refuses to start with the database password or this secret still `cisys`. With `SESSION_INVALIDATE_ON_SHUTDOWN=true` the service account signs every user of the realm out when cisys stops, including users of other applications in the same realm; it is off by default.

### Role-to-endpoint mapping

| Endpoint                                  | Member                    | Lead                 | Admin |
| :---------------------------------------- | :------------------------ | :------------------- | :---- |
| `GET /api/session`                        | yes                       | yes                  | yes   |
| `GET`/`PUT /api/profile/notifications`    | own preferences           | own preferences      | own preferences |
| `GET /api/projects`                       | public and direct-or-team effective access | public, own and direct-or-team effective access | all |
| `POST /api/projects`                      | no                        | yes                  | yes   |
| `GET /api/projects/{id}/builds[/{id}]`    | visible projects          | visible projects     | all   |
| `GET /api/projects/{id}/branches`         | visible projects          | visible projects     | all   |
| `POST /api/projects/{id}/builds`          | direct-or-team project member | direct-or-team project member | yes |
| `POST .../builds/{id}/rerun`              | direct-or-team projects | direct-or-team projects | yes   |
| `POST` build with a `credentialRef`       | no                        | no                   | yes   |
| `PUT`/`DELETE .../builds/{id}/pin`        | no                        | project LEAD         | yes   |
| `POST .../builds/{id}/comments`           | direct-or-team projects | direct-or-team projects | yes   |
| `PUT .../builds/{id}/comments/{id}`       | own, in assigned projects | own, in assigned projects | own comments |
| `DELETE .../builds/{id}/comments/{id}`    | own, in assigned projects | own; any in own projects | yes |
| `POST /api/articles`, `PUT`/`DELETE /api/articles/{id}` | when General allows members | when General allows leads | yes |
| `GET /api/projects/{id}/team`             | direct-or-team members | direct-or-team members | all   |
| `POST /api/projects/{id}/team`            | no                        | effective project (`LEAD`) | yes   |
| `PUT`/`DELETE /api/projects/{id}/team/{username}` | no                        | effective project (`LEAD`) | yes   |
| `GET /api/branding`                       | yes                       | yes                  | yes   |
| `PUT /api/branding`                       | no                        | no                   | yes   |
| `GET`/`PUT /api/settings/general`         | no                        | no                   | yes   |
| `GET`/`PUT /api/settings/retention`       | no                        | no                   | yes   |
| `GET`/`PUT /api/settings/builds`          | no                        | no                   | yes   |
| `GET`/`PUT /api/settings/checkout`        | no                        | no                   | yes   |
| `GET`/`PUT /api/settings/artifacts`       | no                        | no                   | yes   |
| `GET`/`PUT /api/settings/polling`         | no                        | no                   | yes   |
| `GET`/`PUT /api/settings/pull-requests`   | no                        | no                   | yes   |
| `GET /api/images` (allowed images)        | yes                       | yes                  | yes   |
| `PUT /api/images`                         | no                        | no                   | yes   |
| `GET/POST/DELETE /api/images/local`       | no                        | no                   | yes   |
| `GET /api/users`, `GET /api/users/projects` | no                      | users of own projects; members when searching | all |
| `POST /api/users`                         | no                        | members in own projects | yes |
| `PUT /api/users/{id}`                     | no                        | a member's own projects | yes |
| `PUT /api/users/{id}/password`            | no                        | members of own projects | yes |
| `DELETE /api/users/{id}`                  | no                        | no                   | yes, not themselves |
| `GET /api/audit`, `GET /api/audit/{id}`   | no                        | no                   | yes |
| `GET /api/reports/builds/trends`          | no                        | led projects         | all |
| `GET /api/teams`                          | team member              | team member or global lead | yes |
| `POST /api/teams`                         | no                       | yes                  | yes |
| `PUT /api/teams/{id}`                     | team LEAD                | team LEAD            | yes |
| `DELETE /api/teams/{id}`                  | team LEAD                | team LEAD            | yes |
| `GET /api/teams/{id}/members`             | team member              | team member          | yes |
| `POST /api/teams/{id}/members`            | no                       | team LEAD            | yes |
| `PUT`/`DELETE /api/teams/{id}/members/{username}` | no                | team LEAD            | yes |
| `PUT`/`DELETE /api/teams/{id}/token`       | no                       | team LEAD            | yes |
| `PUT /api/projects/{id}/team-assignment`   | no                       | creator/direct LEAD plus target-team LEAD | yes |
| `PUT /api/projects/{id}/credential`       | no                        | no                   | yes |
| `/api/builders` and `/api/builders/{id}`  | no                        | no                   | yes   |

The remote-builder agent API is separate from the browser session. Everything under `/api/builder/*`
is rejected with `404` while `cisys.builders.enabled` is false. The unauthenticated `POST
/api/builder/enrol` exchanges a single-use, time-limited enrolment token for a builder credential
and is limited per client address. Every other endpoint requires that credential as a bearer token
and is scoped to the owning builder. The API requires TLS: a direct plain-HTTP request from a
non-loopback address is rejected unless it terminates at an address listed in
`cisys.builders.trusted-proxies`, in which case only the proxy's own rightmost `X-Forwarded-Proto`
is honoured. Forwarded client addresses are likewise trusted only from a listed proxy, for both the
enrolment rate limit and audit. Builders are started, leased and completed with a session id, and
the API is hidden from the frontend for anyone without the `admin` role.

The source download (`GET /api/builder/builds/{id}/source`) is a tar of the checked-out revision. It
is written under `cisys.builders.source-archive-dir`, which must be outside the system temporary
directory; it expires after `cisys.builders.source-archive-ttl-seconds`, at most
`cisys.builders.source-archive-max-concurrent` archives are prepared at once (further requests get
`503` with `Retry-After`), and the file is removed when the build reaches a terminal state, including
completion, reaping, revocation and expiry. The directory is disposable: on startup, and periodically,
the server deletes leftover archives whose build is no longer `RUNNING` as a remote build; archives of
a running remote build are kept because another server instance may still be serving it. Git
configuration that could carry a credential is stripped, symlinks are archived only when they are
relative and stay in the tree, and every file is scanned for the project token and the strings in
`cisys.builders.source-canaries`; a hit fails the build rather than shipping the secret.

Build log chunks are accepted at `POST /api/builder/builds/{id}/log` only from the owning builder
session and only while the build runs. Each chunk must continue exactly where the stored log ends
(`409` carries `expectedOffset`), must match its SHA-256, must be at most
`cisys.builders.log-max-chunk-bytes` (`413` otherwise), and is rate limited per builder to
`cisys.builders.log-min-interval-ms` and `cisys.builders.log-max-bytes-per-second`
(`429` + `Retry-After`). When the build completes, the agent's byte count is compared with what
arrived (unless the agent marked the log truncated); a mismatch keeps the result, flags the log and
writes a fixed warning that contains only the two byte counts, never any builder-supplied text, with
a `builder.log.incomplete` audit event.

Artifact uploads use the local `maxArtifactMib` and `maxArtifactFiles` limits. The builder filter caps
one artifact body at the effective size limit plus 1 MiB of tar overhead; the server-wide Quarkus body
limit is set above the largest configurable artifact size so it never pre-empts that per-endpoint
check. Every other builder request stays at 2 MiB. A build accepts one artifact archive: a repeated
upload is `409`, and a database advisory lock serializes the check so two concurrent uploads cannot
both succeed. A failed or rejected upload only writes a line in the build log and never changes the
build result. The server returns its truncation and damage notes to the agent, which logs them, so a
remote build's artifact log matches a local one.

The build log upload path also enforces the same total `cisys.build.log-max-bytes` the job snapshot
advertises, so a builder that ignores the limit cannot grow the stored log past it. Chunk size,
offset, checksum and rate limits are checked in the same locked append path.

The process-wide Quarkus body limit is raised above the largest configurable artifact archive,
because the default 10 MiB would reject a valid upload before the builder filter sees it. Builder
paths keep their own 2 MiB or artifact caps. Every other endpoint is capped at
`cisys.http.max-body-bytes` (2 MiB by default) by `HttpBodySizeFilter`, which rejects an oversized or
chunked body before it is deserialized. The large global limit therefore only ever applies to the
builder artifact path; a reverse proxy request-size limit for non-builder paths remains a useful
defence in depth but is no longer required to restore the default.

Agent build images carry `cisys.build` and `cisys.builder` labels. At the first heartbeat the agent
removes labelled images and containers that are not in its running set, and reports those build ids
to the server as killed; the claim response can also tell it to remove a build by id. Podman's build
working containers cannot be labelled, so they are matched by the `cisys-build-<buildId>` name.
A server restart extends remote leases by the 45-second startup grace, a builder that stops
heart-beating is marked `OFFLINE` after 45 seconds (presence only, never a build failure), and the
reaper fails a remote build whose lease or deadline expired more than 30 seconds ago. Presence
tracking stops while builders are disabled, but the reaper keeps running so a remote build that was
already running is failed after its lease expires and queued remote builds that become ineligible
are failed. Project build secrets are not delivered to remote builders; a remote workflow that
declares a secret fails rather than running with an empty value.

The canary scan is a guard for secrets the **server** might leak, not a data-loss prevention control.
It cannot see a secret that is only in packed/zlib-compressed `.git` history, and a needle longer
than the scan window would be missed; the working-tree copy is scanned in the clear. By design the
builder receives the project's full history (that is what a build needs), so the archive is only
served to the authenticated owning builder, private projects are excluded unless
`cisys.builders.allow-private-projects` is on, and the archive is deleted on completion, reaping,
revocation or expiry, with leftover archives reconciled at startup.
Scenario S6a proves the egress-proxy path and that an allowlisted host is not rejected as
`host not allowed`; it does not prove that the host is reachable, because this environment may still
classify a public host as a protected destination.

Without signing in, `GET /api/branding/public`, `GET /api/branding/logo`, `GET /api/stats/public`, the public project page (`GET /api/project-pages/{name}`, `GET /api/project-pages/{name}/builds/{buildId}` with its build logs and comments) `GET /api/project-pages/{name}/branches` and `GET /api/project-pages/{name}/commits` for public projects, and the articles (`GET /api/articles`, `GET /api/articles/{id}`) are readable. Build artifacts (`GET /api/project-pages/{name}/builds/{buildId}/artifacts`, `/artifacts/{artifactId}` and `/artifacts.zip`) need a signed-in caller who can see the build, also on public projects; anonymous callers receive `401`. Artifacts are always sent as attachments with `X-Content-Type-Options: nosniff` and `Content-Security-Policy: sandbox`, so a browser never renders one on this origin. The project page accepts an optional `branch` query parameter, which filters the builds but applies the same public/private visibility rules. The statistics are aggregate counts computed from public projects only (public projects, their builds by status, success rate, last build time). Private projects and their builds are left out of every number, and no names, repository URLs, logs or users are exposed. The server caches the result for `STATS_CACHE_SECONDS` (default 30) seconds. The branch endpoint returns remote branch names for public projects. For a private project with a configured credential it reads the repository as that project; without one it requires the same access as the page (project member or admin) and returns only the branches that already have builds, so the private repository is not read; anonymous callers and users without access receive `404`. The commits endpoint takes a required `branch` plus optional `skip` and `limit` parameters (default 50, maximum 100; `skip` must be between 0 and 5000), applies the same visibility rules, and returns commit metadata with the builds of each commit. It reads the project's mirror when available. When the mirror directory or branch is absent, or a private project has no configured credential, it returns only commits that already have builds and reports `HISTORY_UNAVAILABLE`; `HISTORY_LIMIT` is reported only when a commit beyond the newest 5000 exists. A genuine mirror read failure is `502`, and a busy mirror is `503` with `Retry-After`. Anonymous callers and users without access receive `404` for private projects.

Private projects (and their build history and logs) are visible only to direct project members, members of the project's team, and admins. Direct project roles and team roles combine by taking the highest role. Visibility is recorded with the immutable Keycloak subject (`sub`), not the user name. A project that is not visible to the caller is reported as `404 Not Found`. Anyone who can edit the project can switch its visibility in either direction. Only private projects resolve a credential: a public project never uses its team's token, and making a project public clears its environment-variable reference.

Team `MEMBER` or `LEAD` roles supply project access only when the team is assigned to that project. Team LEADs and admins manage team members and the team's token. Every team retains at least one team LEAD, including for administrators, and only an administrator can remove or demote the team creator. The team-members endpoint returns 404 to callers who are not team members.

User subjects are returned to admins only:

| Field                                         | Member | Lead | Admin |
| :-------------------------------------------- | :----- | :--- | :---- |
| Project `owned` (the caller owns the project) | yes    | yes  | yes   |
| Project `ownerSubject`                        | no     | no   | yes   |
| Build `requestedBy`                           | no     | no   | yes   |
| Build `credentialRef`                         | no     | no   | yes   |

The public project page and the public statistics never include them.

The private flag controls visibility inside cisys; it does not grant or restrict Git access.

Automatic builds fetch each project's repository on a server-side timer; nothing in the repository or a provider needs to reach cisys, so there is no inbound push endpoint to authenticate. Polling uses the same host, port and redirect rules as a manual build, and it revalidates the URL immediately before every fetch because DNS can change after a project was saved.

## Audit log

Administrative, ownership, security-sensitive and privileged build actions are recorded in the `auditevent` table, including their actor, project and target snapshots. Only global admins may read the log through `GET /api/audit` and `GET /api/audit/{id}`; the frontend hides the **Audit** page from everyone else, and the backend enforces the same role on every request. There is no write API: the audited actions produce the events, and the application never updates or deletes them.

`DENIED` events record authenticated callers whose annotated mutation answered `403`; `FAILURE` events record `409` and `502`. `400`, `401`, `404` and `429` are not recorded, and anonymous callers are never recorded. The response to the original request is never changed by the audit write.

The log holds only allowlisted, redacted details. It never stores passwords, tokens, client secrets, credential values or credential references (only whether a credential was cleared), request or response bodies, build logs, workflows, base64 images or sensitive headers. Values that look like a JWT or a `data:` URL are replaced; long strings and collections are capped.

Database-only actions write the event in the same transaction as the change, so an audit failure rolls the change back. Success events for external effects (Keycloak user operations, image pulls/removals, build submission and cancellation) are written best-effort after the effect succeeds; a failed audit insert is logged and does not fail the operation, which leaves a documented reconciliation gap. Denied and failed events are best-effort too.

There is no automatic retention or deletion. The table grows with administrative activity and build starts, so include it in backups, monitor its size, and apply an operator-owned archive or delete policy if required. Rows are append-only only at the application level: a database administrator can still change them, so use database permissions, backups or external log shipping when audit evidence must resist insiders. See the **Audit log** chapter in the manual for the event catalog and API.

## Authentication

* The browser signs in with the Keycloak authorization-code flow with PKCE (`S256`) as the public client `cisys-ui`. Direct access grants are disabled in the development realm.
* The backend validates bearer access tokens and reads roles from `realm_access/roles`.
* CORS allows only the origins in `CISYS_CORS_ORIGINS`, which defaults to `http://localhost:6173,http://localhost:9180`. It is an exact, comma-separated origin list and must never be `*`; set it to the deployed frontend origins.

## Health and metrics

The backend serves four monitoring endpoints from the Quarkus health and metrics extensions on the **management interface**, a separate HTTP server on port `9000`:

| Endpoint | Purpose |
| :------- | :------ |
| `GET /health` | All health checks of the application |
| `GET /health/live` | The application is running |
| `GET /health/ready` | The application can serve requests |
| `GET /metrics` | Metrics in the Prometheus exposition format |

* They are plain HTTP routes, not Jakarta REST resources. The `@Authenticated` rules of the API do not reach them, and the public rate limiter (`PublicRateLimitFilter`, bound with `@PublicRateLimited` to the anonymous `/api` resources) does not count them. Every other endpoint keeps the authentication described above.
* The management interface has no authentication by default: it installs no authentication mechanism and ignores an `Authorization` header. A token does not protect it. Do not expose port `9000` to untrusted networks; keep it on an internal network or behind a firewall.
* In a production build the management interface binds to `0.0.0.0`, like the main HTTP server. Override the address with `quarkus.management.host` or the environment variable `QUARKUS_MANAGEMENT_HOST` to bind it to `localhost` or an internal address.
* `/health/ready` includes the check **Database connections health check**, which validates the PostgreSQL connection. It reports `DOWN` when the database is unreachable, so it is the readiness signal of the instance. `/health/live` stays `UP` while the application runs, so it is the liveness signal.
* `/metrics` reports operational information about the process, among it the JVM memory and threads, the HTTP request counters and the database connection pool. It is unauthenticated on purpose, because there is no authentication on the management interface.
* The Health UI at `/health-ui` is disabled with `quarkus.smallrye-health.ui.enabled=false`.

## Build runner

The runner is always on. It lets leads and admins run code from a Git repository in a container on the backend host, using only images an admin has allowed on the **Images** page.

**Trust boundary:** access to the container engine (in particular the Docker socket) grants host-level control to the backend. The limits below are not a hostile-code sandbox. Use a dedicated Linux machine, disk quotas and trusted repositories only.

Controls that are in place

* Only HTTPS repositories on an allowed host are accepted for builds and branch discovery; redirects, embedded credentials, query strings, fragments and non-default ports are rejected. See [Repository addresses](#repository-addresses).
* Branch discovery for a private project without a configured credential is not attempted; the endpoint returns only branches that already have builds. With a configured credential it reads the repository as that project.
* Branch names are validated as Git references. Builds may only use images an admin has allowed; image names are validated against a restrictive pattern.
* The branch is fetched afresh with JGit at depth 1 and its commit ID is recorded. The build then builds an image from the workflow: it installs `git`, `make`, `podman` and `podman-compose` and the workflow's `dependencies` as root, with network access, copies that checkout into the image as `65534:65534`, and runs the steps as `65534:65534` without network, except through the egress proxy (see [Network for build steps](#network-for-build-steps)). Only the installs have network access; the image build does not fetch the repository again.
* A checkout is limited to `BUILD_MAX_CHECKOUT_MIB` (default 1024 MiB) and `BUILD_MAX_CHECKOUT_FILES` (default 100000 files); admins can change both under Settings. The received pack is capped while it is fetched, the files are measured as they will be written, after line ending conversion, before checkout, and the written working tree is measured again after checkout. A checkout over a limit fails the build with `Build failed: Repository checkout exceeds the limit of …` and its directory is removed.
* The image build runs with 1 GiB of memory, one CPU and 512 processes by default under both Docker and Podman; admins can change the memory, CPU and process limits under Settings → Performance. Podman also runs the build with `no-new-privileges`. Docker uses its legacy builder because BuildKit ignores these limits; the tools and dependencies build first with network, then the steps build from that image with network off. The process limit is `ulimit nproc` for the unprivileged build user. The images are removed when the build ends.
* Builds run up to the concurrency limit (default 1, at most 16 when set by an admin); further requests wait in a bounded queue. Each build times out after `BUILD_TIMEOUT_MINUTES` (`cisys.build.timeout-minutes`, default 10) minutes, or the timeout an admin sets under Settings → Builds (1–1440 minutes). Output is stored in full, up to the `BUILD_LOG_MAX_BYTES` safety limit (default 1 GiB); output beyond it is discarded and the build is marked truncated.
* Builds left in the `RUNNING` state by a server restart are marked `FAILED` at startup. Startup also removes leftover `cisys-build-*` containers and images and `cisys-*` checkout directories from an unclean stop; a cleanup failure is logged and does not stop startup.

### Network for build steps

Steps run with `--network=none`. An admin can allow destinations under **Settings → Network**, stored as `NetworkHost` rows; no hosts (the default) means steps have no network at all.

How it is enforced

* With a non-empty list, the backend starts one `EgressProxy` per build on a Unix socket in the build's private temporary directory (`0700`). The socket's own directory is `0711`, so the step user can reach the socket but not list it. Podman mounts that directory read-only into every `RUN` (`--volume …:/run/cisys:ro,Z`). SELinux does not let a container (`container_t`) connect to a Unix socket served by a host process, and has no boolean for it, so builds with network run with `--security-opt=label=disable`. They lose SELinux confinement but keep rootless Podman, `no-new-privileges`, the user `65534:65534`, `--network=none` and the resource limits. Builds without network keep their SELinux labels. Each step tries the socket before it starts; if it cannot connect, the step fails with `==> Network proxy unreachable: … (reason)`. The step keeps `--network=none`; `socat` forwards `127.0.0.1:3128` in the step to the socket. Bypassing the proxy variables therefore gains nothing: there is no other route out.
* The proxy accepts HTTP `CONNECT host:port` only. The port must be in `cisys.build.network.ports` (`BUILD_NETWORK_PORTS`, default `443`). The host must match an entry: an exact name, `*.suffix` for subdomains, a public IP or CIDR range, or `*` (also `all`) for every public host. `*` does not lift any of the denials below.
* Protected destinations are always denied, whatever the list says: loopback, private, CGNAT, link-local (including `169.254.169.254`), multicast, documentation and reserved ranges, IPv4-mapped, IPv4-compatible, NAT64, 6to4 and Teredo forms, every address of the backend host's interfaces, and the hosts and addresses of the datasource, Keycloak and `quarkus.http.host`. Entries that are or overlap protected ranges are rejected when saved.
* The proxy resolves the host once, checks every address it resolves to, and connects to the checked address, so a DNS change cannot redirect an approved tunnel.
* Fail closed: an unresolvable host, a protected address, a refused or timed-out connection, or any other request is denied and logged in the build log as `==> Network denied: host:port (reason)`. A stored list that no longer validates, a proxy that cannot start, or internal service hosts that cannot be resolved fail the build. A build never falls back to ordinary networking.
* The proxy limits concurrent connections (64), the time to send the request (10 s), the connect time (10 s) and idle tunnels (5 min). It is closed, and its socket and directory removed, on every exit path of the build.

Docker and Podman

* Tested on Podman 4.9 and Docker 29.9 with BuildKit (buildx 0.38), on 2026-11-14. With rootless Podman, the mounted socket worked from `RUN --network=none` as `65534:65534`, and so did several concurrent connections, while direct connections failed with *Network is unreachable*.
* Docker's builder can forward a socket only through `--ssh`, which accepts the connection but passes no data unless it speaks the SSH agent protocol. Docker builds cannot mount host directories. With Docker, a build with a non-empty list therefore fails with `Network access is not supported with docker`.

### Self-hosting CISys on itself

These are the verified settings for the workflow in this repository.

* Use rootless Podman. Docker cannot mount the proxy socket, so a build with a non-empty allowlist fails with `Network access is not supported with docker`.
* Allow exactly `registry.npmjs.org` and `repo.maven.apache.org` on port 443 under **Settings → Network**. These cover npm (`package-lock.json`) and Maven Central. Do not add `repo.gradle.org`: Maven requests it during the build and the proxy denies it, but the build passes without it. Installing the tools and dependencies from Fedora repositories does not use the proxy and needs no allowlist entry.
* Pull `fedora:44` and allow it under **Images**. The workflow uses Fedora because it packages Red Hat Text (`redhat-text-fonts`), the typeface the PDF report charts use; Alpine has no package for it. Without fontconfig and an installed font, the JDK cannot draw the chart labels and the PDF report tests fail with `Fontconfig head is null`.
* Set the timeout to at least 20 minutes under **Settings → Builds**. The workflow, including the full backend suite, Vitest and the Vite production build, took 679 s (11 min 19 s) with this setting; the 10-minute default is too short.
* Set **Settings → Performance** to 2048 MiB of memory, 2 CPUs and 512 PIDs. PostgreSQL and the Maven JVM share the build's cgroup.
* Do not start a second backend against the same database while a build runs. At startup a backend marks every `RUNNING` build `FAILED` with `Server restarted during build`; this is recovery behaviour, not a build failure.
* On WSL2 the host cannot run `BuildNetworkTest` and `NetworkHostResourceTest`: Testcontainers with rootless Podman fails in `netavark` with `nft did not return successfully while applying ruleset`. The same tests pass inside the self-hosted build container, where the workflow's PostgreSQL is already running. This is an environment limitation, not a code defect.

Residual risk

* The proxy sees only the host and port, not the paths or the content inside TLS. Any allowed host can receive whatever a step sends it, so an allowed host is a possible exfiltration channel; a wildcard such as `*.example.com` widens that to every subdomain. Allow only registries you trust, and prefer exact names.
* `*` widens that to every public host: a step can then upload to any server on the Internet. It still cannot reach protected addresses, the backend or its services, or ports outside `cisys.build.network.ports`.
* Installing the tools and dependencies and cloning the branch still have ordinary network access, as before.

### Repository addresses

* Only HTTPS repositories on `cisys.git.allowed-hosts` are accepted; the default is `github.com` and `gitlab.com`.
* Only ports listed in `cisys.git.allowed-ports` are accepted; the default is `443`, and a URL without a port counts as `443`.
* Every address the host resolves to is checked. Loopback, private, link-local, multicast, documentation and metadata ranges are rejected, including IPv4-mapped IPv6 forms such as `::ffff:127.0.0.1`. An administrator can allow an internal range explicitly through `cisys.git.allowed-networks`.
* A host listed in `cisys.git.insecure-tls-hosts` is fetched without certificate verification, for a local server with a self-signed certificate. Prefer adding the certificate to the JVM truststore instead; the list turns verification off for that host only, and the host must still be on the allowlist and pass the address check.
* The check runs when a project is created, when a build starts, and again immediately before JGit fetches, because DNS can change after a project was saved. A host that resolves to a blocked address fails the build with `Build failed: The repository host resolves to a blocked address`.
* Branch discovery reads the project's own repository URL, never a URL supplied by the caller.

Known gaps

* Runner and Podman operation on Windows/WSL has not been verified.
* Stored tokens are scoped to teams; environment-variable references remain backend configuration and only admins may set project references.
* DNS rebinding between the address check and JGit's own connection is not fully prevented, because JGit resolves the host again when it connects.

### Automatic builds

Automatic builds are a global, admin-only switch. A server-side timer polls each project's repository and queues a build for every new commit; no push hook, provider API or inbound endpoint is involved, so the same code path serves GitHub, GitLab, self-hosted and private repositories.

* The timer keeps one bare mirror per project under `cisys.poll.mirror-dir` (`POLL_MIRROR_DIR`), outside the temporary build area and rejected if it is under `java.io.tmpdir`; directories are owner-only where the OS supports it. It fetches all branch heads with forced refs and no automatic garbage collection, so a commit a queued build still needs stays readable even after it leaves the remote; each project's mirror has its own lock, and the URL rules above are revalidated before every fetch. The size limit is checked after the fetch completes, so one fetch can exceed it before polling stops for that project.
* With the default settings (on, all branches whose tip has `ci.yml`, one build per commit), anyone who can push a commit to such a branch can make the backend run its container build. Treat repository write access as build-trigger access.
* A private project with no configured credential at all (neither an environment-variable reference nor a stored token) is skipped and logged once, never polled anonymously. A project whose fetch keeps failing is logged once and retried later; one failing project never stops the tick for the others.
* The first sighting of a branch seeds its tip without building, so enabling automatic builds never builds history, and a commit already built for the project is never queued twice, whatever branch reaches it. The last-seen commit of a branch advances only after a commit was queued or found to have been built, so a full build queue slows polling down instead of dropping commits.
* A build whose commit is missing from the mirror fails with a clear message rather than building the branch tip. Turning automatic builds off deletes every branch cursor; mirrors are deleted only when pull request builds are also off, and a project with a queued or running poll or pull request build keeps its mirror until that build finishes.

**Trust boundary:** automatic execution runs the repository's code in a container on the backend host. That the commit was discovered by cisys says nothing about whether the code is safe. Keep automatic builds for trusted repositories, and do not expose the rest of the application, until isolated build workers exist.

### Pull request builds

Pull request and merge request builds are a separate, admin-only global switch, off by default. Discovery reads GitHub `refs/pull/N/head` and GitLab `refs/merge-requests/N/head` from `github.com` and `gitlab.com`; merge refs are never used, and there is still no inbound endpoint, provider API or webhook.

* There is no approval step in 0.1.0. The switch is global and admin-only; write access to a repository therefore allows a user to trigger a build of that repository's code. Fork heads are never fetched into the mirror; a fork commit that a same-repository branch already reaches is built like any other commit.
* A head is built only when its commit is in the project's trusted mirror, a local branch reaches it, and `.cisys/workflows/ci.yml` exists at that commit. Only the head is built. Discovery is independent of the branch scope and of the automatic-build switch.
* Reachability does not prove that the head came from the base repository. A fork pull request whose head commit already exists in the base repository is built, because the poller already trusts that commit.
* A pull request build never resolves or receives a project credential or any other secret. Its checkout comes from the project mirror, and if the mirror or the commit is missing the build fails closed instead of fetching the repository remotely. Discovery and the mirror fetch may use the project credential, like automatic builds.
* If the project already has a usable build for the same commit, no new pull request build is queued and the existing build keeps its trigger. A usable build is any build whose status is not `CANCELLED`. Every successful discovery pass cancels queued pull request builds whose commit no longer belongs to any tracked, eligible head; running, finished, poll and manual builds are left alone, and a queued build cancelled this way is queued again if its commit becomes needed later. A build cancelled by a user or admin, or one that had already started, is never revived; under the one-row-per-commit rule such a row keeps covering that commit.
* Turning the feature off clears every project's discovery cursors and baseline as part of the setting change, even while a project is being polled, and re-enabling seeds the heads that exist then instead of building changes made while the feature was off. Branch polling and its cursors are unaffected. Changing the repository URL resets the cursors. Discovery was verified once for each provider, on public repositories without a credential: GitHub still listed `refs/pull/1/head` for closed `octocat/Hello-World` pull request 1, and GitLab still listed `refs/merge-requests/3/head` for merged `gitlab-org/gitlab-test` merge request 3. Not verified: whether a head ref updates after a push, whether GitLab deletes merge request refs after some time, and private repositories read with a credential.
* The same container, network and resource controls as other builds apply. Pull request code is still untrusted repository code, and building it executes that commit on the backend host.

### Git credentials

For private repositories, an administrator may reference an environment variable, while a team LEAD or administrator may store one encrypted token on the team. Stored tokens use AES-256-GCM, with a key derived from the master key file and the team id as additional authenticated data; the token is write-only and is validated with `ls-remote` through the repository URL validator, host allowlist and resolver when a private validation project is supplied. Never place secrets in workflow files or build output; each build stores its workflow file. The token is never returned, logged, put in a build row, Dockerfile or public page. A stored token that cannot be decrypted fails closed.

* The project environment-variable reference is set by an admin through the project update endpoint. The variable name must match `CISYS_GIT_[A-Z0-9_]{1,80}`.
* A team token is set or cleared at `PUT` or `DELETE /api/teams/{id}/token`. The token must be non-blank and at most 4096 characters, and authorization is checked before the encryption configuration, so an unauthorized caller never learns whether the master key is configured. The response contains only whether it is set and its update metadata; the token itself is never returned.
* Credential resolution is: administrator-supplied per-build reference, the project's team token, then the project's environment-variable reference. Pull request builds never receive a credential. Only private projects resolve a credential: a public project never uses its team's token, and making one public clears its environment-variable reference.
* Branch discovery, the poller's mirror fetch, automatic builds and manual builds use the resolved project credential. Without one, a private project keeps showing only branches and commits that already have builds. The token is read when the build runs and is never stored in a build row.
* A build queued with the `@team-secret:<teamId>` sentinel remains bound to the repository URL and team captured when it was queued; if either changes, the build fails closed rather than using another team's token. A build queued without a credential reference resolves the project's current team token while its repository URL still matches the one it was queued with, so a team change can supply a different token to that build.
* A missing or unsafe master key file makes team-token writes return `503`; a changed file makes existing stored tokens unusable until they are re-entered. There is no key rotation support. See **Master key** below.

### Master key

Team tokens and webhook signing secrets are encrypted with an AES-256 key derived from the master key file, `~/.cisys/master.key` by default (`CISYS_MASTER_KEY_FILE`).

* `cisys-admin master-key` creates the file, as pgmoneta-admin does. It refuses to run as root, takes the key from `-g` (64 random characters), `CISYS_MASTER_KEY` or a prompt, requires at least 8 characters, creates the directory with mode `0700` and the file with `0600`, and never replaces an existing file. The key is never printed.
* The file holds the base64 key on line 1 and a base64 16-byte random salt on line 2. The AES key is derived with PBKDF2-HMAC-SHA256 and 600,000 iterations, once per process, and cached in memory.
* The server refuses the file, and the directory holding it, when either has any group or other permission bit set, or is not on a file system with POSIX permissions. The reason is logged with the path; API callers only see that encryption is misconfigured.
* The file is read on first use, so a missing or invalid file never stops the server. Until it is fixed, team-token writes return `503`, webhooks cannot be added or rotated, and webhook deliveries fail with an error.
* The key file is stored in plain base64: protect it like a password and keep a backup. Anyone who can read it can decrypt the stored tokens and webhook secrets in a database dump.
* Values encrypted with the former `CISYS_SECRET_KEY` (format version 1) are read with that key while it is set, and at startup are re-encrypted with the master key; the plaintext, such as a webhook signing secret, is kept. A row changed during the migration is left alone. Without `CISYS_SECRET_KEY` they are rejected.
* `cisys-admin master-key` writes and syncs a private temporary file in the same directory and publishes it with a hard link, so an interrupted run leaves no partial `master.key`.

### Email notifications

Email notifications are opt-in per user and per area (`myBuilds`, `buildComments` and `otherBuilds`) through `GET` and `PUT /api/profile/notifications` and are off by default. A delivery row is queued only when the email channel is configured and the recipient has opted in for that area, so enabling SMTP later never sends a backlog of historical builds or comments.

* `otherBuilds` queues one row per `PASSED` or `FAILED` build for an opted-in direct or team member of the project, in one query joining `notificationpreference` with `projectmember` and `teammember`. The requester of a manual build is excluded, and queuing makes no Keycloak call. Cancelled builds and pull request queue reconciliation queue nothing.
* Before every send attempt, the dispatcher re-checks that the recipient still exists and is enabled in Keycloak, still holds a cisys realm role (`member`, `lead` or `admin`), still has the matching preference enabled, and still has access to the project. If any check fails (or a comment was deleted before dispatch), the delivery is marked `SKIPPED` and no email is sent.
* Emails for private projects include only metadata (project name, build number, branch, status or commenter) and a link to the build when `cisys.public-url` is configured; commit revisions, exit codes, build logs and comment text are omitted.
* SMTP settings are supplied through environment variables rather than the database: `CISYS_MAIL_FROM`, `CISYS_SMTP_HOST`, `CISYS_SMTP_PORT` (default `587`), `CISYS_SMTP_USERNAME`, `CISYS_SMTP_PASSWORD`, `CISYS_SMTP_START_TLS` (default `REQUIRED`) and `CISYS_SMTP_TIMEOUT` (default `15s`). `CISYS_PUBLIC_URL` (`cisys.public-url`) sets the base URL for build links; it defaults to blank in production, in which case build links are omitted.

## Public access limits

The public project page, its builds, logs, branches and commit history, and the public statistics are readable without signing in.

* An anonymous log request returns at most `cisys.public.log-max-bytes` (default 2 MiB) in one response. `offset`, `limit` and `tail` select a range; the `X-Log-Size`, `X-Log-Offset` and `X-Log-Length` headers let a client continue where the response ended. The UI pages through the limit for **Download log**; when a page is rate limited it waits for `Retry-After` and continues from the same offset, so a large anonymous download completes across windows.
* Signed-in visitors are not capped on this endpoint, so the build page keeps the complete log and the full download works as before. This assumes accounts are trusted; if registration is open, an account can be used to bypass the anonymous limits.
* Anonymous requests to `/api/project-pages/**` (including branch discovery, which runs `git ls-remote`, and commit history, which reads the mirror) and `/api/stats/public` are counted per client address in a fixed window: `cisys.public.rate-limit.requests` per `cisys.public.rate-limit.window-seconds` (default 120 per 60 s). Exceeding it returns `429` with `Retry-After`. Signed-in callers are not counted.
* The counter lives in this process: it resets on restart, is not shared between instances, and tracks at most `cisys.public.rate-limit.max-clients` addresses (`0` removes the bound). When that many live windows exist, one window is evicted and the new visitor admitted, so a flood of addresses cannot lock new visitors out, and purging and eviction stay constant-time per request.
* Behind a reverse proxy, set `PROXY_ADDRESS_FORWARDING=true` and `TRUSTED_PROXIES` to the proxy's address or range. Otherwise every visitor shares the proxy's address and therefore one bucket. `X-Forwarded-For` from any other address is ignored; a production build refuses to start with forwarding on and no trusted proxies, since Quarkus would then trust the header from anyone.
* The proxy must replace `X-Forwarded-For` with the client's address instead of appending to it (in nginx, `$remote_addr`, not `$proxy_add_x_forwarded_for`). Quarkus uses the left-most address, so an appended header lets a client choose its own address and evade the limit.

## TLS

The application is not configured for TLS. Terminate TLS in a reverse proxy, or configure the [Quarkus TLS registry](https://quarkus.io/guides/tls-registry-reference), before any shared deployment. Keycloak must also be moved off `start-dev` and onto HTTPS in that case. The install in `deploy/` does both: Caddy terminates TLS for the frontend, the API and Keycloak, which runs with `start`.

See [ROADMAP.md](ROADMAP.md) for the planned hardening work.
