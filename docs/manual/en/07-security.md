\newpage

# Security

The **Security** model in cisys controls who can sign in, what they can access, and which actions each role may perform.

## Keycloak

Cisys uses **Keycloak** as its identity provider.

* **Centralized credentials**: passwords and accounts are managed in Keycloak, not in cisys.
* **Role-based access control**: the realm roles `member`, `lead` and `admin` decide which actions are available.
* **PKCE**: the browser uses the authorization-code flow with PKCE as the public client `cisys-ui`.

The backend validates the access token, reads roles from `realm_access/roles` and uses the immutable subject (`sub`) as the user identity.

## How to sign in

1. Open the application at <http://localhost:6173>.
2. If you are not signed in, click **Sign in** in the header.
3. Enter your user name and password and click **Sign In**.

![Keycloak sign-in page](images/keycloak-login.png){ width=100% }

4. Keycloak redirects you back to cisys.

To sign out, use the sign-out control in the header. You return to the public front page.

## Public front page

Visitors who are not signed in see the public front page. It shows statistics for the public projects of the instance:

* The number of public projects
* Their builds, and how many passed, failed or are running
* The success rate of finished builds
* The number of builds started in the last 7 days
* The time of the last build

Private projects and their builds are not counted. The page never shows project names, repository URLs, build logs or users.

When you are signed in, click the logo in the header to return to these statistics.

## Development accounts

* Member: `member` / `member`
* Lead: `lead` / `lead`
* Admin: `admin` / `admin`

These credentials, HTTP, and Keycloak development mode are for a trusted local machine only and must be replaced for any shared server.

## Authorization

Private projects and their build logs are visible to direct project members, members of the project's
team, and admins. The effective project role is the higher of the direct project role and the team
role. Any user with effective project access can start a build; effective project LEADs can manage
the project. Only admins set the project `credentialRef`; team LEADs and admins set or clear the
team's encrypted repository token.
The full endpoint mapping is in `docs/SECURITY.md`.

## Master key

Team repository tokens, webhook signing secrets and project build secrets are stored encrypted. The key is derived from a master key file, `~/.cisys/master.key`, which cisys never creates itself. Create it once as the user that runs cisys, not as root:

```sh
contrib/cisys-admin master-key -g
```

* `-g` generates a random 64-character key. Without it the key is read from `CISYS_MASTER_KEY`, or you are prompted. A key must have at least 8 characters.
* The directory is created with mode `0700` and the file with `0600`. cisys refuses the file if it or its directory is accessible to group or others.
* An existing file is never replaced. Set `CISYS_MASTER_KEY_FILE` to use another path, for both the command and the server.
* The file holds the key and a random salt in base64. cisys derives the AES-256 key with PBKDF2-HMAC-SHA256 and 600,000 iterations the first time it is needed and keeps it in memory.

cisys starts without the file, but team tokens cannot be saved (`503`) and webhooks cannot be added or rotated until it exists; it is picked up without a restart. Back the file up and keep it private. If it is lost or replaced, re-enter the team tokens and project secrets, and rotate the webhook secrets. When upgrading from `CISYS_SECRET_KEY`, create the file and keep `CISYS_SECRET_KEY` set until cisys has restarted once: it re-encrypts the stored tokens and webhook secrets with the master key at startup, and webhook secrets do not change.

## Audit log

Administrative, ownership, security-sensitive and privileged build actions are recorded with their actor and target. Only admins can read the **Audit** page and the `/api/audit` API. Password resets are recorded, but passwords, tokens, secrets, request bodies, build logs and image data never are. See the **Audit log** chapter for the event catalog, outcomes, retention and the limits of the audit guarantee.

## Monitoring

The backend answers four monitoring endpoints without a token on the management interface, a separate HTTP server on port `9000`, so a probe or a Prometheus agent can use them:

* <http://localhost:9000/health> — all health checks
* <http://localhost:9000/health/live> — the application is running
* <http://localhost:9000/health/ready> — the application can serve requests, including the database check
* <http://localhost:9000/metrics> — metrics in the Prometheus exposition format

They are separate from the API, which keeps its own authentication. The management interface has no authentication by default, so an `Authorization` header is ignored. In a production build it binds to `0.0.0.0`, so do not expose port `9000` to untrusted networks; keep it on an internal network or behind a firewall. Set `quarkus.management.host` or `QUARKUS_MANAGEMENT_HOST` to change the address.

## Build runner

Builds execute repository-controlled code through the local container engine. Read the **Builds** chapter, including the trust boundary, before enabling the runner.

## TLS

TLS is not configured. Terminate TLS in a reverse proxy or configure the Quarkus TLS registry before any shared deployment.
