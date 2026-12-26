\newpage

# Builds

A **build** runs a branch's workflow, `.cisys/workflows/ci.yml`, by building a container image from it on the backend host. The **Workflows** chapter describes the file and the image build.

![A project page with its builds](images/builds.png){ width=100% }

## Start a build

Project members and admins select **Build** next to a branch on a project page. That runs the branch's workflow. A build of a private project uses the resolved team or environment credential when one exists; see **Private Git repositories** below.

An admin can also turn on **Automatic builds** under **Settings** → **Builds**. A timer then looks for new commits on the project's watched branches and starts a build for each; see **Automatic builds** below. Automatic builds are on by default, for the whole instance, and are only for repositories you trust.

Members can view build history and logs for projects they can access directly or through the project's team. Private projects and their logs are otherwise hidden with `404`. A project page lists the 50 newest builds for the selected branch. Choose the **Load more** chevron in the lower-right corner of the table to browse earlier retained builds. The latest results keep refreshing while you browse. A queued or running build page refreshes its status every five seconds. Choose **Refresh** on the build page to update the log. Reports a workflow asks for are tabs on the build page, see **Workflows**.

## How a build runs

1. The branch is fetched afresh with JGit at depth 1, so a force push is reflected in the next build, and its commit ID is recorded. An automatic, pull request or scheduled build checks out the exact commit it was queued for from the project's local mirror, not the branch tip. When an admin turns on **Manual builds** → **Check out from the repository mirror** under **Settings** → **Builds** (off by default), manual builds and re-runs also fetch into the mirror and check out from it, falling back to a direct fetch if the mirror fetch fails. If that commit is gone, the build fails rather than falling back to the branch tip; if the mirror directory itself is gone, the build fetches the exact commit from the project's repository instead. The checkout must stay within the size and file limits.
2. The branch's `.cisys/workflows/ci.yml` is read and stored with the build, then validated. A branch without the file, an invalid file, or a `container` image that is not on the build host or that an admin has not allowed on the **Images** page fails the build with a message in the log.
3. The workflow becomes a Containerfile. The image installs `git`, `make`, `podman` and `podman-compose` if they are missing and the workflow's `dependencies`, copies the checkout from step 1, and runs the steps as `65534:65534` without network. When admins allow hosts under **Settings** → **Network**, steps reach those hosts over HTTPS through the egress proxy and nothing else (Podman only). Podman builds with `no-new-privileges` and no layer cache. Docker uses its legacy builder, which honors the resource limits that BuildKit ignores: it first builds an image with the tools and dependencies, then builds the steps from that image with network off. See **Workflows**.
4. The status is `PASSED` when the image build succeeds, otherwise `FAILED` with the exit code of the failing step. A build that exceeds the timeout is stopped and marked `FAILED`, with no exit code and the timeout in the log.
5. After every build, also a failed, cancelled or timed-out one, the runner removes what the build left on the host: its image, the builder's containers with the files the steps wrote, and its tag of the base image. With Podman on systemd, each build's processes run in a systemd slice of their own, `cisys-build-<id>.slice`; stopping the slice ends the processes of a stopped build, which Podman would otherwise leave running. When the server starts, it removes what a previous run left behind. The last step deletes the files the steps wrote before the builder saves its layer, so a large build does not fill the builder's temporary directory (`/var/tmp` by default).

Build containers are limited to `BUILD_MAX_MEMORY_MIB` (`cisys.build.max-memory-mib`, default 1024) MiB of memory, `BUILD_MAX_CPUS` (`cisys.build.max-cpus`, default 1) CPU cores and `BUILD_MAX_PIDS` (`cisys.build.max-pids`, default 512) processes. All three must be positive. Admins can change them under **Settings** → **Performance** (64–65536 MiB, 1–16 cores, 16–32768 processes); saved values replace the configured ones for new builds. The process limit uses `ulimit nproc`, so it caps the processes of the unprivileged build user rather than every process in a cgroup.

Build requests are stored as `QUEUED` and claimed in request order. Each accepted request gets the next build number of its project, starting at #1; numbers are not reused after builds are deleted. By default one build runs at a time. Set `BUILD_CONCURRENCY` (`cisys.build.concurrency`) to change the number of concurrent builds and `BUILD_QUEUE_LIMIT` (`cisys.build.queue-limit`, default 100) to limit waiting requests. Both limits must be positive. The image build of one build may take `BUILD_TIMEOUT_MINUTES` (`cisys.build.timeout-minutes`, default 10) minutes, which must be positive. Admins can change all three under **Settings** → **Builds** (1–16 concurrent builds, 1–1000 queued builds, a timeout of 1–1440 minutes); saved values replace the configured ones, and a new timeout applies to builds that start after it is saved. A full queue returns HTTP 429 with a clear error. Requests keep their repository URL, branch and credential reference. An environment credential is read when execution begins. A team's stored token is also resolved at execution time, so rotation affects queued builds only when the captured repository URL still matches. If the project URL changed after a build was queued, that build fails closed instead of sending the current team token to the queued URL. Clearing the team token makes a queued build use the configured environment reference, or fail if none exists.

The artifacts of one build are limited to `BUILD_ARTIFACTS_MAX_MIB` (`cisys.build.artifacts.max-mib`, default 100) MiB and `BUILD_ARTIFACTS_MAX_FILES` (`cisys.build.artifacts.max-files`, default 1000) files. Admins can change both under **Settings** → **General** (1–10240 MiB, 1–100000 files). See **Artifacts** in the **Workflows** chapter.

A checkout is limited to `BUILD_MAX_CHECKOUT_MIB` (`cisys.build.max-checkout-mib`, default 1024) MiB and `BUILD_MAX_CHECKOUT_FILES` (`cisys.build.max-checkout-files`, default 100000) files. Both limits must be positive. Admins can change both under **Settings** → **Checkout** (1–102400 MiB, 1–1000000 files); saved values replace the configured ones. The fetched data is checked during the fetch, the files are measured as they will be written, after line ending conversion such as `eol=crlf` in `.gitattributes`, before checkout, and the working tree is measured again after checkout. The image copies this checkout and does not fetch the branch again. A repository over a limit fails the build with `Build failed: Repository checkout exceeds the limit of N MiB` (or `N files`) in the log, and the checkout directory is removed.

If saving a completed result fails, the runner retains it in memory and retries on each dispatcher tick without rerunning the build. Its slot stays reserved until the result is saved.

On restart, interrupted `RUNNING` builds become `FAILED`, or `CANCELLED` when a cancellation was requested, and retain their partial logs. `QUEUED` builds remain queued and run when a slot is available. Startup also removes leftover `cisys-build-*` containers and images and `cisys-*` checkout directories from an unclean stop; a cleanup failure is logged and does not stop startup. Queued and running builds are protected from retention cleanup and prevent project deletion. This runner supports one backend instance; startup recovery assumes the previous instance has stopped.

## Cancel a build

Admins, the project's `LEAD`s (directly or through its team), and whoever started the build if they hold the `lead` role can cancel it while it is `QUEUED` or `RUNNING` with the cancel button on its build page. A queued build becomes `CANCELLED` at once and never runs. For a running build, the runner stops the fetch or the image build within about a second, forcibly after ten more seconds, removes the image and records `CANCELLED` with `Build cancelled` at the end of the log. A cancellation that arrives while the build is finishing still wins. Cancelling a finished build returns HTTP 409.

## Build queue

Admins see every running and queued build of all projects with the **Queue** tile on their home page, on the **Build queue** page: the position in the claim order, the project and build number, the branch, the trigger, who requested it, and how long it has waited or run. Each row also says whether the build is `local`, `remote · <builder>` or `remote · waiting for a builder`. The page refreshes every five seconds. **Cancel** cancels one build like its build page does, including a remote build. **Cancel all queued for project** cancels that project's queued builds in one step and leaves its running build alone; each cancelled build is recorded as its own `build.cancel` audit event with `bulk` set.

## Re-run a build

Project members and admins can run a finished build again with the re-run button on its build page. The new build is a manual build of the same branch and commit, with the project's current resolved credential, and the page opens it. The rerun snapshots the credential like a new build: the team's stored token when one is set, otherwise the environment reference. The branch's newer commits are not built. Re-running returns HTTP 409 for a build that is still queued or running, a pull request build, a build that never recorded a commit, and a build of a repository URL the project no longer uses. When the commit is no longer reachable on the branch, the new build fails at checkout.

A build that passed or failed is marked with inconsistent results when another build of the same commit on the same branch got the opposite result. The marker shows in the build list and on the build page; the cause can be the tests or something outside the commit, such as a credential or an image.

## Automatic builds

**Automatic builds** are one global setting for the whole instance, not a per-project option; only an admin can change them. They are on by default. cisys then polls each project's repository on a timer with plain Git and queues a build for a new commit. It needs no push hook and no provider API, so GitHub, GitLab, self-hosted and private repositories all work the same way, and no provider needs to reach cisys.

The settings are global:

* **Automatic builds**: on or off.
* **Granularity**: **One build per commit** (default) queues every new commit, oldest first; **Tip only** queues just the branch tip when it moves.
* **Branches**: **All branches with `.cisys/workflows/ci.yml`** (default) or **main or master only**. In both cases a branch is watched only when its tip has the workflow file; a commit whose tree has no workflow file is skipped but does not stop the branch.
* **Poll interval (seconds)**: how often the timer checks; the default comes from `cisys.poll.every` (`POLL_EVERY`, default 60 s), from 5 to 86400 seconds.

The first time a branch is seen, its tip is recorded but nothing is built, so turning automatic builds on never builds a repository's history. (A branch whose tip has no workflow file has no cursor either, so the commit that adds the file is a first sighting: it is seeded, not built.) Afterwards only the commits that appeared since the last time cisys looked are queued. A commit already built by the poller, or covered by a pull request build, is skipped whatever its status and whatever branch reaches it. A manual build, whatever its status, never stops the poller, so a manual build may share a commit.

All detection uses the project's own bare mirror, a fetch of every branch with forced refs and no garbage collection, so a commit a queued build still needs stays readable even after it leaves the remote. The poller and the runner support one backend instance, and `cisys.poll.mirror-dir` must be on that instance's local storage, not on storage shared by several instances. The mirror lives under `cisys.poll.mirror-dir` (`POLL_MIRROR_DIR`, default `~/.cisys/mirrors`), outside the temporary checkout directory, and is removed when the project is deleted or when automatic builds, pull request builds and mirror checkout for manual builds are all off. Its size is limited per project by `cisys.poll.mirror-max-mib` (`POLL_MIRROR_MAX_MIB`, default 4096; `0` turns the limit off); exceeding the limit stops that project's polling until the mirror is cleaned up. Private projects use the resolved project credential for polling.

The last-seen commit of a branch moves only after a commit was queued or found to have been built, so a full build queue slows polling down instead of losing commits: the branch is retried on the next tick. A project that cannot be fetched (bad URL, host rule, authentication, network) is logged once and retried later, and one failing project never stops the tick. The build page shows **Poll** as the trigger.

Turning automatic builds off deletes every last-seen cursor, so that nothing is built for what happened while it was off. Mirrors are deleted too when pull request builds and mirror checkout for manual builds are also off. If a project has a queued or running build, its mirror is kept until that build finishes, because the build reads its commits from the mirror at run time.

Repository URLs use the same rules as manual builds (HTTPS, allowed hosts and ports). Automatic builds execute the repository's code in a container on the backend host; enable them only for repositories you trust.

## Scheduled builds

**Scheduled builds** are off by default. An admin turns them on under **Settings** → **Builds**; they work whether or not automatic builds and pull request builds are on. While they are on, project LEADs and admins add, edit, pause, resume and delete schedules on the **Schedules** tab of the project's settings. A schedule names a branch, a standard five-field cron expression (`minute hour day-of-month month day-of-week`, for example `0 2 * * *` for nightly at 02:00) and a time zone (default UTC), and records who created it; the tab shows each schedule's next run.

Turning scheduled builds off keeps every schedule but queues nothing, and refuses new, changed, paused or resumed schedules. The **Schedules** tab stays only for a project that still has schedules, and there they can only be removed. Turning them back on initializes each schedule's last-fired timestamp and next run from then, so nothing runs for the times that passed while they were off. Individual schedules can also be paused and resumed without removing them; creating or resuming a schedule initializes its last-fired timestamp to now so it does not fire in the current minute.

cisys checks the schedules every 30 seconds (`cisys.schedule.tick`). When an enabled schedule's latest slot has not fired yet and is at most one hour old (`cisys.schedule.max-delay`, `SCHEDULE_MAX_DELAY`), cisys fetches the project's mirror and queues the branch's current tip; the build page shows **Schedule** as the trigger and records `schedule#<id>` as the trigger actor. Scheduled builds always run, even when the commit was already built, so a nightly build can catch flaky or time-dependent failures. A firing is skipped (and logged once until a run succeeds) when a scheduled build of the same project and branch is already queued or running, when the branch does not exist, when its tip has no workflow file, when a private project has no credential, when the project's mirror is over its size limit, or when the build queue is full. A schedule with an invalid cron expression or time zone is logged and never fires. A failed repository fetch keeps the slot un-marked so it retries on every check until the slot is too old. After downtime, only a schedule's latest slot can still run, and only within that delay; older ones are dropped. A project can have up to 20 schedules.

## Pull request builds

**Pull request builds** are a separate, admin-only global setting under **Settings** → **Builds**, next to **Automatic builds**. They are off by default and support GitHub pull requests (`refs/pull/N/head`) and GitLab merge requests (`refs/merge-requests/N/head`) on `github.com` and `gitlab.com`. Merge refs are never used, and no provider API or webhook is involved: discovery uses the same Git access as automatic builds. Fork pull requests are not supported in 0.1.0: their heads are never fetched into the project's mirror. A fork commit that a same-repository branch already reaches is treated like any other commit.

* Enabling the feature records the highest current pull request number as a baseline and seeds every existing pull request without building it. Only a head above the baseline, or a head that changes afterwards, is built. Turning the feature off, or on again, clears every project's cursors and baseline as part of the setting change, so re-enabling always seeds the heads that exist at that moment and never builds changes made while the feature was off. The reset does not depend on a project being idle, and branch polling is not affected.
* Only the pull request head is built; the merge result and the intermediate commits of the branch are not tested.
* A head is eligible only when its commit is present in the project's mirror, a local branch reaches it, and `.cisys/workflows/ci.yml` exists at that exact commit. The branch scope (**All branches** or **main or master only**) and the **Automatic builds** switch do not apply to pull request builds.
* A pull request build checks out the exact commit from the project's mirror. If the mirror or the commit is missing, the build fails instead of fetching the repository again, and it never resolves or receives a credential. Discovery and the mirror fetch may use the resolved project credential, like automatic builds.
* If the project already has a usable build for the same commit, whatever started it, no new pull request build is queued. A usable build is any build whose status is not `CANCELLED`, so a cancelled pull request row never hides a queued, running or finished poll or manual build. The existing build keeps its own trigger, so a poll build is not relabelled as a pull request build, and two pull requests with the same head share one build. A build that failed is not retried automatically.
* Every successful discovery pass cancels queued pull request builds whose commit no longer belongs to any tracked, eligible pull request, whether it moved, closed, or became ineligible. The set is project-wide, so a commit shared by several pull requests is cancelled only after the last of them no longer needs it. Running, finished, poll and manual builds are left alone, and a queued build cancelled this way is queued again if its commit becomes needed later. A build cancelled by a user or admin, or one that had already started, is not revived.
* Because only one build row may exist per project and commit, a cancelled pull request row that is not revived still covers its commit: a later pull request pointing at the same commit gets no new build until retention removes the row. This is deliberate; cisys does not override an intentional cancellation.
* Turning the feature off clears every project's pull request cursors and baseline and keeps the build history. The reset happens in the same transaction as the setting change, so it is not skipped when a project is busy, and a discovery pass racing the change cannot recreate the old cursors or baseline. Branch cursors and branch polling are untouched. Changing the repository URL resets the cursors in the same way. Mirrors are kept while automatic builds, pull request builds or mirror checkout for manual builds is enabled, and removed when all are off unless a queued or running build still needs one.
* The poller, the runner and pull request discovery support one backend instance.

Reachability from a local branch does not prove that the head came from the base repository. A fork pull request whose head commit already exists in the base repository is built; the poller already trusts that commit. Treat write access to the repository as the ability to trigger a build: there is no approval step in 0.1.0.

Discovery was verified once for each provider, on public repositories without a credential: GitHub still listed `refs/pull/1/head` for closed `octocat/Hello-World` pull request 1, and GitLab still listed `refs/merge-requests/3/head` for merged `gitlab-org/gitlab-test` merge request 3. Not verified: whether a head ref updates after a push, whether GitLab deletes merge request refs after some time, and private repositories read with a credential. A missing ref simply stops further builds for that number.

## Workflow file

The workflow file format, how the image is built, and its limits are described in the **Workflows** chapter.

## What a build records

Each build stores the requested branch, the text of the workflow file it read (shown on the build page), the full name of the base image it found, the credential reference name if one was used (returned by the API to admins only), the generated Dockerfile (shown on the build page), the base image digest when the container runtime reports one, the commit ID, how it was started (manual, poll, pull request or schedule) and by which actor, the provider and number of a pull request build, the exit code of the image build, which is that of the failing step (none when the build timed out, was cancelled or never ran), who started it, and when it started and finished; the duration is derived from these times.

## Build logs

The complete output of the build, standard output and standard error together, is stored in PostgreSQL as one large object per build, appended while the build runs. It is stored as the raw bytes the build wrote and shown as UTF-8. Output from a running build is visible within about five seconds; use **Refresh** on the build.

* `BUILD_LOG_MAX_BYTES` (default 1 GiB) is a safety limit per build, not a normal cap. Output beyond it is read and discarded, a marker line is added, and the build is marked as truncated. The limit is exact in bytes, so if it falls inside a multi-byte character, the last character shown may be incomplete.
* A build is also marked as truncated if the log could not be stored completely. Logs from before this version were capped at 120 KB; those that reached the cap are marked as truncated.
* The build page shows the first 2 MiB of a log. For a running build, **Refresh** appends only the new output instead of downloading the log from the start; once 2 MiB are shown, it switches to the latest 2 MiB so new output stays visible. **Download log** saves the full log; in Chromium-based browsers it is written straight to the chosen file, in other browsers it is held in browser memory first. The backend never holds a whole log in memory.
* A visitor who is not signed in can read at most `PUBLIC_LOG_MAX_BYTES` (2 MiB by default) of a log in one response. The page requests the log in chunks and retries a rate-limited page after `Retry-After` from the same offset, so **Download log** can save a log larger than the limit, even across rate-limit windows. Signed-in members of a private project, and administrators, are not capped.
* Public pages pause their refresh while the tab is hidden and refresh less often when no build is running. Anonymous requests to a public page, its branches, its logs and the public statistics are also rate limited; a client that sends too many requests is told to wait and retry.

## Pinned builds

The project's `LEAD`s and admins can **Pin** a build on its build page, and **Unpin** it again. A pinned build, with its log, is kept permanently; build retention cleanup skips it. Pinned builds are marked with a pin icon in the build history.

## Comments

Members of a project and admins can comment on a build at the bottom of its build page. Only the author can edit a comment, and only while they are still a member of the project; an edited comment is marked **(edited)**. The author, the project's leads and admins can delete a comment. Deleting cannot be undone. Comments are also deleted together with their build. Anyone who can see the build can read its comments, including visitors of a public project who are not signed in.

## Email notifications

Signed-in users can opt in to email notifications on their **Profile** page, separately for each area:

* **My builds** — sends an email when a manual build you started passes or fails (including builds marked failed after a server restart). Cancelled, polled, pull request and scheduled builds do not send these emails.
* **Build comments** — sends an email when another user comments on a build you started or previously commented on. Your own comments, edits and deletions do not send emails.
* **Other builds in my projects** — sends an email when any other build in a project you are a direct or team member of passes or fails, including polled, pull request, scheduled and builds started by other members. A build you started yourself is left to **My builds**, and cancelled builds never send an email. Admins who are not project or team members do not receive these emails.

All three options are off by default. Emails are sent to the address on the user's Keycloak account. Notification rows are written in the same transaction as the event they describe: if they cannot be written, the build result is saved again on the next retry, and a comment request fails without saving the comment. Before sending, cisys re-checks that the account is enabled, still has a cisys role, still has the preference enabled, and still has access to the project. For private projects, emails contain only metadata (project name, build number, branch, status or commenter) and a link to the build; commit revisions, exit codes, build logs and comment text are omitted. Transient SMTP errors are retried after 30 seconds, 2, 8 and 32 minutes (five attempts in all), and finished delivery records are kept for 30 days or until their build or comment is deleted.

Email delivery is off until an administrator sets both `CISYS_MAIL_FROM` and `CISYS_SMTP_HOST`. Optional settings are `CISYS_SMTP_PORT` (default `587`), `CISYS_SMTP_USERNAME`, `CISYS_SMTP_PASSWORD`, `CISYS_SMTP_START_TLS` (default `REQUIRED`), `CISYS_SMTP_TIMEOUT` (default `15s`), `NOTIFICATIONS_EVERY` (default `5s`) and `CISYS_PUBLIC_URL` (base URL for build links; omitted when blank in production). Additional delivery channels can be added through the `NotificationChannel` SPI.

## Build retention

Every hour, and a minute after startup, cisys deletes old builds of each project together with their logs. A finished or cancelled, unpinned build is deleted when either

* it finished more than the maximum age ago (default 30 days), or
* the project has more newer finished or cancelled, unpinned builds than the maximum count (default 50).

Admins change both limits under **Settings** → **Retention**; `0` turns a limit off. Running and pinned builds are never deleted, and pinned builds do not count towards the limit. Deleted builds cannot be restored, so pin a build to keep it. `BUILD_RETENTION_EVERY` (default `1h`) changes how often the cleanup runs.

## Repository URLs

Only HTTPS repositories on an allowed host are accepted for builds. Redirects, embedded credentials, query strings and fragments are rejected. Hosts, ports and private networks are configured by an administrator; see the **Projects** chapter.

## Private Git repositories

cisys supports two private-repository credential methods. An environment-variable reference names a variable such as `CISYS_GIT_ACME_APP`. Alternatively, a team LEAD or admin can enter a token for a team under **Teams** (admins: **Users** → **Teams**); cisys encrypts it with AES-256-GCM using a key derived from the master key file and the team id as additional authenticated data, stores it on the team, and never returns it. Both methods are used for branch discovery and for automatic, pull request, scheduled and manual builds, re-runs included.

* The variable name starts with `CISYS_GIT_`, followed by 1 to 80 capital letters, digits or underscores. The names that configure the backend, such as `CISYS_GIT_ALLOWED_HOSTS`, cannot be used.
* Only admins can set the project environment-variable reference. Team LEADs and admins can set or clear the team token.
* When a private validation project is supplied, cisys validates a new team token with `ls-remote` through the same URL, allowlist and resolver checks used for repository access. Without a project id, it stores the token without repository validation. The image build does not receive the token, so it is not stored in the image, Dockerfile, build row or log, and steps cannot read it.
* Credential resolution is: per-build admin reference, team token, then project environment reference. Pull request builds never use a credential.
* Never place secrets in workflow files or build output; each build stores its workflow file.

### Example: a private GitHub repository

This example builds the private repository `https://github.com/acme/app` and keeps its token in the variable `CISYS_GIT_ACME_APP`. It takes five steps: create a token on GitHub, check it, give it to the backend, create the project, and run a build.

**1. Create a read-only token on GitHub.** Use a *fine-grained personal access token*: it can be limited to the one repository and to reading it. Sign in to GitHub as a user who can read `acme/app`, then:

1. Select your profile picture → **Settings** → **Developer settings** → **Personal access tokens** → **Fine-grained tokens** → **Generate new token**. The form is also at <https://github.com/settings/personal-access-tokens/new>.
2. **Token name**: a name that says where the token is used, for example `cisys acme/app`.
3. **Expiration**: the shortest period you are willing to renew, for example 90 days. An organization may set a maximum lifetime (366 days unless its owners change it).
4. **Description** (optional): for example `Read-only checkout for the cisys build server`.
5. **Resource owner**: the account or organization that owns the repository, here `acme`. The token can only reach repositories of this owner. If the organization requires approval, a **Justification** box appears; say what the token is for.
6. **Repository access**: **Only select repositories**, then pick `acme/app` from **Select repositories**.
7. **Permissions** → **Repository permissions** → **Contents**: **Read-only**. Leave every other permission at **No access**; **Metadata** stays at read-only, as GitHub requires it.
8. Select **Generate token** and copy the token, which starts with `github_pat_`. GitHub shows it only once; if it is lost, regenerate it.

If `acme` is an organization that requires approval, the token is `pending` and reads only public repositories until an organization owner approves it under the organization's **Settings** → **Personal access tokens** → **Pending requests**. A token created by an organization owner is approved at once. If the organization does not allow fine-grained tokens, ask an owner to allow them under **Settings** → **Personal access tokens**.

A *classic* token with the `repo` scope also works, but it can read and write every repository its user can reach; GitHub recommends fine-grained tokens instead. For an organization that uses SAML single sign-on, a classic token must also be authorized for that organization (**Configure SSO** next to the token).

A good practice is a dedicated machine user that is a read-only member of the repositories cisys builds, so that the token does not depend on one person's account.

**2. Check the token.** Before giving the token to cisys, check that it can read the repository, with the same user name cisys sends. GitHub does not use the user name to authenticate; only the token counts.

```sh
git -c credential.helper= ls-remote https://oauth2@github.com/acme/app.git
# Password: paste the token
```

The command lists the repository's branches, for example `… refs/heads/main`. *Repository not found* or *Authentication failed* means the token cannot read `acme/app`: check the resource owner, the selected repository, the **Contents** permission and whether the token is still pending. `credential.helper=` keeps Git from saving the token in a credential store.

On GitLab, create a **project access token** instead, under the project's **Settings** → **Access tokens**, with the role **Reporter** and only the scope `read_repository`; check it the same way with the GitLab URL.

**3. Give the token to the backend.** For the environment-reference method, set the variable in the environment the backend starts from, then restart it. For a stored team token, open **Teams** (admins: **Users** → **Teams**), select the team, enter the token under **Token** and select **Save token**; the token is write-only and is never shown again. Optionally select a private project of the team to validate the token with `ls-remote`; without it the token is stored without repository validation.

```sh
read -rs CISYS_GIT_ACME_APP     # paste the token; it is not echoed or kept in the shell history
export CISYS_GIT_ACME_APP
make run
```

For a backend run as a systemd service, keep the token in a file that only the service account can read, and load it with `EnvironmentFile=`:

```sh
sudo install -m 600 -o cisys /dev/null /etc/cisys/git.env
sudoedit /etc/cisys/git.env      # add the line CISYS_GIT_ACME_APP=github_pat_...
```

```ini
# ~cisys/.config/systemd/user/cisys.service.d/git.conf
[Service]
EnvironmentFile=/etc/cisys/git.env
```

Then run `sudo systemctl --user -M cisys@ daemon-reload && sudo systemctl --user -M cisys@ restart cisys`. See the **Installing** chapter for the service.

**4. Create the project.** Sign in to cisys as an admin and fill in **Add a project** on the **Projects** page:

* **Project name**: `app`
* **Repository URL**: `https://github.com/acme/app.git`
* **Private project**: ticked; the **Credential reference** field appears
* **Team**: select a team whose token should be used; optional
* **Credential reference**: `CISYS_GIT_ACME_APP`, the name of the variable, not the token

Then select **Add project**. For an existing project, tick **Private project** and enter the credential reference on the **General** tab of the project's settings page instead.

**5. Run a build.** Open the project page. The branches panel lists the repository's branches once the backend can read it. Select **Build** next to a branch; the build page shows the commit it fetched. Add direct project members on the **Team** tab of the project's settings page.

**When it fails:**

* *Missing Git credential* when the branches are read, or *Build failed during checkout or container execution (IllegalStateException)* in the build log: the variable is not set, or is empty, in the backend's environment. Set it and restart the backend.
* *Unable to read branches from the repository*, or a failed checkout in the build log, while the variable is set: the token has expired, lacks read access to **Contents**, or is waiting for the organization's approval. Run the check from step 2 again.
* A project URL change does not move or copy a team token. Queued builds fail closed if their captured URL no longer matches the project URL. Enter a new team token or reference for the new private repository.
* To renew a team token, enter the new value under **Teams**; queued builds resolve the rotated value only for the captured URL. To renew an environment token, update the backend environment and restart it. Delete a revoked token at the provider as soon as cisys no longer needs it.

A queued build never uses a team token or environment-variable fallback for a different repository URL or team than the ones captured when it was queued; it fails closed. A build's snapshotted environment reference and an administrator's per-build reference are not replaced by a later project URL change. The stored-token snapshot sentinel is `@team-secret:<teamId>`.

## Images

Admins manage build images with the **Images** tile on their home page. The page lists the images present in the container runtime on the backend host, with their ID, size and age.

* **Pull** downloads an image from its registry, for example `docker.io/library/alpine:3.23`.
* **Remove** deletes a local image and takes it off the allowed list.
* Tick the images that builds may use and select **Save**. A workflow whose `container` resolves to any other image fails. A workflow may name an allowed image by its short name, full name or ID; see **Workflows**.

An image that is allowed but no longer present locally is listed separately, where it can be pulled again or cleared.

## Container runtime

The runner is always on. It uses Podman when it is installed and Docker otherwise. It needs Podman 5 or later: Podman 4, as in Ubuntu 24.04, cannot read the generated Containerfiles, and a build fails with `Podman 4.9.3 is not supported; builds need Podman 5 or later`.

**Trust boundary:** the runner lets project members, admins and anyone who can push to a watched repository execute code through the local container daemon. Docker socket access grants host-level control to the backend. These limits are not a hostile-code sandbox. Use a dedicated machine, disk quotas and trusted repositories, and do not expose this setup to the Internet. Installing the build tools and cloning the branch happen with network access, as root and as `65534:65534` respectively; the workflow's steps run without network, or reach the allowed hosts through the egress proxy only. An allowed host can receive anything a step sends it; allow only registries you trust.

## Verification status

The image build was verified with Podman 5.8 on Linux with `alpine:3.23` and `debian:13-slim` base images and a public GitHub repository. Docker's legacy builder was verified on Linux to apply the memory, CPU and process limits from the generated Containerfiles. It has not been verified end-to-end with a real private Git provider, a full Docker build, or Windows/WSL.

## Remote builders

A project builds on the cisys server by default. An administrator or the project's `LEAD` can choose **Remote** under **Build location** in the project settings. Remote builds run on an enrolled builder host with Podman 5 or later; pull request builds always stay local, and a build that is already queued or running keeps the location it was submitted with. Remote execution needs `cisys.builders.enabled`; private projects are served to a builder only when `allow-private-projects` is also on. The server rejects saving **Remote** when builders are disabled or the project may not use them, and fails any queued remote build that becomes ineligible after a configuration change with a short explanation instead of leaving it waiting forever. See **Run a builder agent** in `docs/BUILDING.md` and the wire protocol in `docs/BUILDER_PROTOCOL.md`.

Admins manage builders with the **Builders** tile on their home page. **Add builder** asks for a unique name and 1–256 slots, then shows a single-use enrolment token once. The token expires after 24 hours; exchange it on the builder host with `POST /api/builder/enrol` and store the returned credential in a mode-600 file. The credential is never shown in this page, and the server never opens a connection to the builder: the agent polls the server.

The list refreshes every five seconds and shows each builder's status, version, last-seen time and used slots:

* `PENDING`: created, token not used yet.
* `ONLINE`: heartbeating and claiming work.
* `OFFLINE`: no recent heartbeat; restart the agent with the same credential.
* `DRAINING`: running builds finish, but no new work is claimed. There is no undrain.
* `REVOKED`: the credential was cleared and the builder cannot return.

**Drain**, **Revoke** and **Delete** ask for confirmation. Revoking fails the builder's running builds and cannot be undone. **Delete** is disabled while the builder has running builds. All three actions are audited as `builder.*` events.

A queued remote build shows **Waiting for a remote builder**, first on the build list and the build page, until a builder claims it. The build page and the build list then show its **Location**; the page also shows the **Builder** and, for a failed build, the **Failure reason** reported by the agent. Anonymous visitors to a public project page see the location and a sanitized failure reason but not the builder's name; signed-in readers see the detailed reason.

Remote builds otherwise match local builds: the job carries the server's network ports, and the builder's egress proxy allows the same hosts and ports as a local build. Some features stay on the server. The build cache is not transferred to the builder, so a remote build neither reads nor writes it; report plugins run and store their results on the server, so a remote build has no reports; and project build secrets are not delivered to remote builders, so a remote workflow that declares secrets fails rather than running with empty values. Artifacts are still collected and uploaded normally.

Disabling remote builders stops new claims and heartbeat tracking, but the server keeps reaping expired leases. A remote build that was running when the feature was disabled cannot renew its lease and is failed after the normal lease and grace windows instead of staying `RUNNING` forever. To let running builds finish normally, drain the builders and wait for their builds before disabling the feature.
