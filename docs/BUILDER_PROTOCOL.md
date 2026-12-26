# Builder agent protocol

A remote builder runs the same workflow, container build and artifact collection as a local build,
but on another machine. The agent polls a cisys server over HTTP(S); the server never connects back
to the agent. This document describes the wire protocol and the state machine behind it. The
operator-facing setup is in [BUILDING.md](BUILDING.md#run-a-builder-agent).

## Roles and identity

- A builder is enrolled once with a single-use, time-limited token. `POST /api/builder/enrol`
  exchanges the token for a builder id and a credential. The credential is shown once and is kept
  in a mode-600 file, because the agent sends it as a bearer token.
- Every other endpoint under `/api/builder` requires that credential. The server resolves it to the
  owning builder and scopes every read and write to that builder.
- Builder credentials are opaque bearer tokens, not OIDC access tokens. The server authenticates
  lazily (`quarkus.http.auth.proactive=false`) so OIDC does not introspect them, while the
  user-facing API still requires OIDC on its annotated endpoints. Audit events for builder calls
  record the builder id and name as the actor.
- The endpoint is hidden (`404`) while `cisys.builders.enabled` is false. TLS is mandatory except
  for loopback or an explicitly configured proxy; `cisys.builders.allow-insecure` is for development.
- A process uses a random session id. Two live sessions for one builder conflict; the newer claim
  may take over, and writes fenced to the old session are rejected. A build row records the owning
  builder and session, so a stale process cannot complete or upload for it.

## Lifecycle

1. **Enrol** (`POST /api/builder/enrol`, no bearer token): body `{token,name,version,slots}`,
   response `{builderId,credential}`. The request is rate limited per client address and audited.
2. **Claim** (`POST /api/builder/claim`): body `{sessionId,slots,running}`, response
   `{jobs:[...],kill:[...]}`. `running` is the set of builds the agent already has. `kill` lists
   builds the server no longer wants this process to run. Claiming replays a build the agent had
   started but not reported. A builder with fewer free slots gets no new work.
3. **Heartbeat** (`POST /api/builder/heartbeat`): the same session/slot/running fields, no new
   work. The response includes `builderId`, `status`, `serverTime` and `leaseSeconds`. The agent
   learns its builder id here, which is also why the first heartbeat performs the startup sweep.
4. **Source** (`GET /api/builder/builds/{id}/source`): a tar of the checked-out revision with
   `Content-Length`, `X-Cisys-Source-Size`, `X-Cisys-Source-Sha256`, `X-Cisys-Source-Entries` and
   `X-Cisys-Source-Expires`. The agent verifies size and digest before extracting. Archives expire,
   and at most `source-archive-max-concurrent` are prepared at once (`503` + `Retry-After`); an
   expired archive is `410` and can be requested again.
5. **Started** (`POST /api/builder/builds/{id}/started`): acknowledges the start. The agent starts
   the container only after this returns `200`. A build cancelled in the window between claim and
   start is stopped before it runs.
6. **Lease** (`POST /api/builder/builds/{id}/lease`): renews the lease and returns
   `{cancelRequested,deadline}`. The agent renews every running build on each heartbeat. If the
   lease can no longer be renewed, the agent cancels at the earlier of the lease deadline minus its
   safety margin and its monotonic deadline.
7. **Log** (`POST /api/builder/builds/{id}/log`, `application/octet-stream`): ordered chunks with
   `X-Cisys-Log-Offset` and `X-Cisys-Log-Sha256`. The server requires the offset to equal the stored
   log length (`409` with `expectedOffset`), a matching SHA-256 (`400`), at most
   `log-max-chunk-bytes` (`413`), and the per-builder interval/rate (`429` + `Retry-After`). A
   `Retry-After` or `X-Cisys-Log-Min-Interval-Ms` paces the uploader.
8. **Artifacts** (`POST /api/builder/builds/{id}/artifacts`, `application/octet-stream`): the tar
   written by the collect script, with `X-Cisys-Artifact-Map` naming the workflow's artifacts. The
   server applies the same `maxArtifactMib`/`maxArtifactFiles` limits as a local build, stores the
   archive, and returns `{files,bytes,truncated,notes}`. The agent logs the returned notes, so
   truncation and damage markers in a remote log match a local one. A failed upload only logs; it
   never changes the build result.
9. **Complete** (`POST /api/builder/builds/{id}/complete`): body
   `{sessionId,status,exitCode,imageDigest,logTruncated,failureReason,logBytes}`. Only `PASSED`,
   `FAILED` and `CANCELLED` are accepted. The server compares `logBytes` with what arrived unless
   the log is marked truncated; a mismatch keeps the result, flags the log and appends a fixed
   warning with only the two byte counts. Completion is idempotent: a repeated call is a no-op.
10. **Release** (`POST /api/builder/release`): ends a session after a graceful shutdown when no
    build is running. A shutdown never cancels remote builds; they keep their leases until they
    finish or the server reaps them.

## Job snapshot

A claimed job carries everything the agent needs and nothing it must ask the database for:
`buildId`, `replayed`, `branch`, `revision`, resource `limits` (checkout size/files, memory, CPUs,
PIDs), `timeoutSeconds`, `logMaxBytes`, `logOffset`, `networkPorts`, `allowlist`, `allowedImages`,
`sourceUrl` and `deadline`. The snapshot is tested field-by-field (`BuilderControlPlaneTest`).

`networkPorts` comes from `cisys.build.network.ports` (default `443`) and is the same list the
server's local build uses for its egress proxy. The agent starts the proxy with those ports, so a
remote build reaches allowed hosts on exactly the ports a local build does.

### Not supported remotely

- **Build cache:** the cache lives in the server's working directory and is not transferred to or
  from the agent, so a remote build starts without it and leaves no cache entry behind.
- **Reports:** report plugins run on the server and store database rows, so a remote build does not
  execute the workflow's reports and its build page shows none.
- **Project build secrets:** the job carries no secret values, so the agent rejects a workflow that
  declares a `secret` environment entry instead of running it with an empty value.
- **`artifactPatterns`:** artifacts are collected by the workflow's collect script and uploaded as
  an archive, as for a local build; the field was never part of the remote protocol and is not
  sent.

The server therefore no longer sends `cacheEnabled`, `reports` or `artifactPatterns` in the job
snapshot. Anything added to the protocol must be both consumed by the agent and safe to expose.

## Failure, cancellation and takeover

- `401`, `403`, `404` and `409` from a build-scoped write are fatal for that job: the agent stops
  and kills it, then reports `FAILED`. It never puts the job back on the queue.
- A claim `kill` list is authoritative. The agent cancels a running job, removes its container and
  image, and reports it; the startup sweep retries if a removal fails.
- Cancellation sends `SIGTERM`, waits `cancel-grace` (default 10 s), then kills the process. A
  cancelled build keeps `CANCELLED`; a late completion cannot turn it into `PASSED`.
- Completion is retried with backoff until accepted or the lease is lost.

## Labels, orphan sweep and reaper

Every build image carries `cisys.build=<buildId>` and `cisys.builder=<builderId>`. Podman's build
working containers cannot be labelled, so they are matched by the `cisys-build-<buildId>` name.

- At its first heartbeat the agent sweeps images and containers carrying its builder label but not
  in `running`, removes them, and reports the orphaned build ids as killed.
- The server's claim `kill` list also sweeps by build id, covering a build a previous process left.
- A builder that stops heart-beating becomes `OFFLINE` after `online-window-seconds` (45 s). That
  is presence only and never fails a build.
- A server restart extends the lease of every running remote build by `STARTUP_GRACE` (45 s), so
  agents can reconnect before the reaper acts. The reaper then fails a remote build whose lease or
  deadline expired more than `REAPER_GRACE` (30 s) ago, recording `Builder lease expired` or the
  deadline reason. Builds with `cancelrequested` become `CANCELLED` instead.
- Presence is inert while builders are disabled. The reaper keeps running even then, so disabling
  the feature cannot leave a remote build `RUNNING` forever: its agent can no longer renew the
  lease, and the reaper fails it after the normal lease and grace windows.

## Limits and invariants

- A project opts into remote execution with its `buildLocation`; pull request builds always run
  locally. The field is changed through `PUT /api/projects/{id}` by a project LEAD or an admin.
- The agent never opens the server database and never receives a project credential.
- The server caps every request by content length: 2 MiB for control bodies and log chunks, and
  `maxArtifactMib + 1 MiB` for an artifact archive. The server-wide Quarkus body limit is set above
  the largest configurable artifact archive so it never pre-empts that per-endpoint cap; all
  non-builder endpoints are capped at `cisys.http.max-body-bytes` (2 MiB) by `HttpBodySizeFilter`.
- A source archive is served only to the owning builder; private projects are excluded unless
  `allow-private-projects` is on. The archive contains full history by design, but strips git
  configuration that could carry a credential, rejects absolute or escaping symlinks, and fails the
  build on a project-token/canary hit. It is deleted when the build reaches a terminal state
  (completion, reaping, revocation or expiry); leftovers are reconciled on startup and periodically,
  while archives of a still-running remote build are preserved for another server instance.
- Log content is never trusted for control: offsets, checksums, rate limits and the final byte
  total are rechecked in one PostgreSQL transaction under a per-build advisory lock, and the
  per-builder interval/byte window lives in the `builderlograte` table, so concurrent server
  replicas cannot both append one offset or each allow a full rate budget.
