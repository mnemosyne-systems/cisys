\newpage

# Workflows

A **workflow** describes how a branch is built and tested. It lives in the repository at `.cisys/workflows/ci.yml`, so every branch carries its own workflow and a change to the workflow is reviewed like any other change.

Selecting **Build** next to a branch on a project page runs that branch's workflow. Project members, project leads and admins see the button.

## The workflow file

```yaml
name: main

container: alpine:3.23

environment:
  - name: MODE
    value: test

dependencies:
  - name: JSON processor
    value: jq

jobs:
  - job: Test
    environment:
      - name: DATABASE_PORT
        value: 6432
    steps:
      - name: Start
        run: make platform-start
      - name: Wait for 9180
        wait: 9180
      - name: Test
        run: make test
      - name: Stop
        run: make platform-stop
```

The workflow does not name a repository or a branch. The build uses the project's repository and the branch you selected.

The file must be a regular file, not a symbolic link and not under a linked directory, in UTF-8 without NUL characters. Only the first YAML document is read; anything after a `---` line is ignored. A branch without the file fails with `The branch has no .cisys/workflows/ci.yml`. A workflow whose generated Dockerfile would exceed 200,000 characters fails with `The workflow is too large to run`.

| Key | Required | Meaning |
|-----|----------|---------|
| `name` | yes | The workflow name, shown in the build log. |
| `container` | yes | The container image the build starts from, for example `alpine:3.23`. |
| `environment` | no | Environment variables for every step, as a list of `name` and `value` (or `secret`, see **Secrets**). |
| `dependencies` | no | Packages to install before the checkout, as a list of `name` and `value`. Top level only. |
| `jobs` | yes | One or more jobs. |
| `jobs[].job` | yes | The job name, unique in the workflow. |
| `jobs[].needs` | no | Names of jobs in this workflow that must finish before this job starts. |
| `jobs[].timeout` | no | Maximum duration for this job, in minutes (1–1440), capped by the build timeout. |
| `jobs[].workspace` | no | `isolated` (default) or `share`, to pass modified workspace files to jobs that depend on this one. |
| `jobs[].artifacts` | no | Files to keep from this job (same shape as top-level `artifacts`), shared with dependent jobs and stored on the main node. |
| `jobs[].environment` | no | Environment variables for this job's steps. |
| `jobs[].steps` | yes | One or more steps, run in order. |
| `steps[].name` | yes | The step name. |
| `steps[].environment` | no | Environment variables for this `run` step only. |
| `steps[].run` | one of `run` or `wait` | A shell command, at most 4000 characters. |
| `steps[].wait` | one of `run` or `wait` | A TCP port (1–65535). The step waits until a process listens on it. |
| `artifacts` | no | Files to keep from the build, see **Artifacts**. |
| `reports` | no | Reports to run, see **Build reports**. |

Each step has exactly one of `run` and `wait`.

### Job dependencies (`needs`)

A job can declare dependencies on other jobs in the same workflow with `needs`:

```yaml
jobs:
  - job: Package
    needs:
      - Unit tests
      - Lint
    steps:
      - name: Build bundle
        run: make package
  - job: Lint
    steps:
      - name: Check style
        run: make checkstyle
  - job: Unit tests
    steps:
      - name: Run tests
        run: make test
```

* Every job in the workflow must have a unique `job` name.
* Each entry in `needs` must name another job defined in `jobs`, with no duplicates, no self-dependencies and no dependency cycles.
* Jobs run sequentially in dependency order (topological order): every job listed in `needs` runs before the job that depends on it, and ready jobs without remaining dependencies keep their order in the file.
* A job can set `workspace: share` so regular files it creates or modifies under `/workspace` (excluding `.git`) are copied into downstream jobs that list it in `needs`. Any `artifacts` a job produces (from `jobs[].artifacts` or top-level `artifacts`) are also made available to dependent jobs and stored together on the main node; both features require Podman.

The workflow is checked before anything runs. Unknown or duplicate keys, missing keys, wrong types, invalid `needs` references, dependency cycles and values out of range fail the build. The log names the problem and, where it can, the line. Names are at most 200 characters and the file at most 64 KiB.

### Environment

Environment variables are set with `environment`, a list of entries with a `name` and a `value`. It can appear at three levels, and each level is scoped to what it belongs to:

```yaml
environment:              # every step of every job
  - name: LEVEL
    value: workflow
  - name: GREETING
    value: "it's $HOME"

jobs:
  - job: Test
    environment:          # every step of this job
      - name: LEVEL
        value: job
    steps:
      - name: Start
        run: make platform-start      # LEVEL=job
      - name: Verbose test
        environment:      # this step only
          - name: LEVEL
            value: step
        run: make test                # LEVEL=step
      - name: Stop
        run: make platform-stop       # LEVEL=job again
  - job: Report
    steps:
      - name: Report
        run: make report              # LEVEL=workflow
```

* A job's variables are added to the workflow's, and a step's to its job's. Where a name appears at more than one level, the innermost wins.
* A variable is unset when its scope ends. A step's variables are gone in the next step, and a job's in the next job. A name the inner level replaced has its outer value again, as `LEVEL` above shows. This also holds within a job that has a `wait` step. A `wait` step cannot have `environment`.
* A step cannot pass variables on: `export` in a `run` command lasts only for that command. The variables are kept in `/etc/cisys-environment`, which root writes before the checkout and which the steps can only read.
* `name` is letters, digits and `_`, not starting with a digit, at most 200 characters, and appears once per list.
* `value` is taken literally: `$HOME`, backticks and quotes are not expanded. Numbers and `true`/`false` become their text, so `6432` is `"6432"`. A value is at most 4000 characters; write `""` for an empty value. Lists and nested blocks are rejected.
* A variable can replace one the image sets, such as `PATH` or `HOME`.
* Installing the tools and cloning the branch do not see these variables. They apply to the steps only.
* The workflow file is stored with each build and shown on the build page, so never put secret values in `environment`; use `secret` instead.

### Secrets

A project's admins and LEADs store secrets on the **Secrets** tab of **Project settings**. Values are encrypted with the master key and can be replaced or removed, never read back. An `environment` entry reads one with `secret` instead of `value`:

```yaml
environment:
  - name: NPM_TOKEN
    secret: NPM_TOKEN
```

* The value reaches the steps through a Podman secret mount. It is not written into the Dockerfile, a layer, the image, the build arguments or the build page.
* Every occurrence of a value, and of each of its lines, is stored as `***` in the build log. Values must be at least 4 characters, and lines of a multi-line value shorter than 4 characters are not masked. Reports and artifacts are not masked.
* A build fails when the project has no secret of that name.
* Pull request builds do not get secrets: the variable is empty.
* Remote builds do not receive secrets: a remote workflow that declares a secret fails rather than running with an empty value.
* A project has at most 100 secrets; a name is at most 100 characters and a value 4 to 32,768 characters.
* Docker builds cannot use secrets.
* When a LEAD changes the repository URL, the project's secrets are deleted.

### Dependencies

`dependencies` installs packages into the container, as a list of entries with a `name` and a `value`. `value` is the package; `name` describes it in the log. Unlike `environment`, `dependencies` is a top-level key only; jobs and steps cannot have it:

```yaml
container: debian:13-slim

dependencies:
  - name: JSON processor
    value: jq
  - name: Java
    value: openjdk-25-jdk-headless

jobs:
  - job: Build
    steps:
      - name: Compile
        run: make
```

The build finds out what the container is and installs with its package manager: `apk` (Alpine), `apt-get` (Debian, Ubuntu), `dnf` (Fedora), `microdnf` or `yum` (Red Hat Enterprise Linux, UBI, CentOS) or `zypper` (openSUSE). The log shows the container and the package manager, then one line per dependency and the version it was installed at:

```
==> Container: Debian GNU/Linux 13 (trixie), package manager: apt-get
==> Dependency: JSON processor (jq) with apt-get
==> Installed: jq 1.7.1-6+deb13u4
```

* `value` is the package name in the container's distribution, so it depends on `container`: Java is `openjdk25` on Alpine, `openjdk-25-jdk-headless` on Debian and `java-25-openjdk-devel` on Fedora. A version can be given as the package manager writes it, for example `git=1:2.47.3-0+deb13u1` for `apt-get`.
* `value` is one package: letters, digits and `+ . _ : = ~ @ -`, starting with a letter or digit, at most 200 characters. Options such as `-y`, spaces and shell characters are rejected.
* `name` is required, at most 200 characters, and appears once in the list.
* Packages are installed as root, with network access. The steps themselves still run as `65534:65534` without network, except through the proxy described under **Network for steps**.
* All dependencies are installed together, in one step, before the checkout is copied in, so every job and step can use them. `dependencies` on a job or a step is rejected.
* A package that does not exist, or a container without a supported package manager, fails the build with `==> Could not install …` or `==> Cannot install dependencies …`.
* The package manager's own output is kept out of the log unless the installation fails; then it is shown before `==> Could not install …`. Notes that packages print after installing, such as Alpine's Podman note about `/etc/subuid` and cgroups, therefore do not appear.
* Dependencies are always up to date. The package manager reads fresh package metadata on every build, never what the image cached, and installs the newest version. A package the image already has is upgraded. The log shows the version each one ended up at, for example `==> Installed: jq 1.7.1-6+deb13u4`. To stay on one version, give it in `value`.
* Packages are downloaded on every build. A `container` image that already has them starts faster.

### The container image

`container` names an image that is already on the build host. Admins pull images and allow them on the **Images** page. The build never pulls an image itself.

The image can be named in several ways. With `docker.io/library/alpine:3.23` (ID `164b5c6a230f`) as the only local Alpine image, all of these name it:

| `container` | Meaning |
|--------|---------|
| `alpine` | The official image on Docker Hub, any tag |
| `alpine:3.23` | The official image with that tag |
| `docker.io/library/alpine` | The full repository name, any tag |
| `docker.io/library/alpine:3.23` | The full name, as the **Images** page lists it |
| `164b5c6a230f` | The image ID, or a prefix of it of at least 12 characters |

* A name without a registry, such as `alpine` or `valkey/valkey`, means Docker Hub. An image from another registry is written in full, for example `quay.io/fedora/fedora:43`.
* A name without a tag is fine when one image of that repository is present. If several are present, `latest` is used if present; otherwise the build fails and lists the tags to choose from.
* Digest references (`alpine@sha256:…`) are not supported; use the image ID.
* The image must be allowed on the **Images** page under any of its names; the workflow may name it differently.
* A missing image fails the build with `Image … is not available on the build host`, and one that is not allowed with `Image … is not allowed`.

The build starts from exactly the image ID it found, so it uses that image even if a tag is moved during the build. With Podman the ID is tagged `localhost/cisys-build-<build>-base` for this build only, and the Dockerfile's first line says which ID the tag points to; with Docker the Dockerfile starts `FROM` the ID.

### Tools in every build image

Every build image contains `git`, `make`, `podman` and `podman-compose`. The build installs those the base image lacks, as root, with the image's package manager: `apk`, `apt-get`, `dnf`, `microdnf`, `yum` or `zypper`. The package names are the command names. The build fails if a tool cannot be installed, for example on an image without a supported package manager (such as a distroless image), or where the distribution does not package one of them. On Red Hat Enterprise Linux and UBI images, for instance, `podman-compose` is only in EPEL.

The base image also needs `sh`. Installing the tools downloads packages on every build. A base image that already contains them starts faster.

`podman` and `podman-compose` are installed, but containers cannot yet be started from a step: steps run as the unprivileged user `65534:65534`, with no subordinate UID range, no direct network, and inside the build's own container storage.

### Artifacts

`artifacts` lists files and directories to keep after the build, for passed and failed builds alike:

```yaml
artifacts:
  - name: Test results
    path: target/surefire-reports
  - name: Jars
    path: target/*.jar
```

| Key | Required | Meaning |
|-----|----------|---------|
| `artifacts` | no | Top level only. At most 20 entries. |
| `artifacts[].name` | yes | At most 200 characters, once in the list. |
| `artifacts[].path` | yes | A file or directory relative to `/workspace`. A directory is kept with everything below it. `*` is allowed in the last part only and, as in the shell, does not match a leading dot. |

* `path` is letters, digits and `. _ + @ -`, separated by `/`, with no `..`, `.` or empty parts, not starting with `/` or `-`, at most 1000 characters.
* The paths are collected when a step fails, before the build stops, and after the last step, before its files are removed. The step's exit code and the build's status do not change. A build that is cancelled or times out keeps no artifacts.
* A path that does not exist is a log line, `==> Artifact not found: …`, not a failure.
* The build installs `tar` with the other tools, and the steps' files are archived as `65534:65534`. Symbolic links are kept as links in the archive and then skipped (`==> Artifact skipped: … (symbolic link)`), so nothing outside `/workspace` is read through one. Hard links, devices and other special files are skipped as well.
* The log ends with `==> Artifacts: N files, M MiB`. A build stores at most the artifact limits, 100 MiB and 1000 files by default, which admins change under **Settings** → **General**; beyond that the rest is left out, the log shows `==> Artifacts truncated at …`, and the build page says so.
* Artifacts are listed on the build page, each with its size and a download button, plus **Download all** as a ZIP file. Downloading needs a signed-in user who can see the build, also on a public project. Files are always downloaded, never shown in the browser.
* Artifacts are kept with their build and deleted with it by retention or when the project is deleted; a pinned build keeps them.
* Artifacts work with Podman only. With Docker, a build whose workflow has `artifacts` fails with `Artifacts are not supported with docker`.
* The build mounts a directory at `/run/cisys-artifacts` for the archive. Steps can write there too; what is stored is checked the same way, but the space a step uses there while the build runs is not limited.

## How a workflow is built

A build turns the workflow into a shared preparation Containerfile and one isolated Containerfile per job, and builds them with Podman (or Docker):

1. **Read.** The backend fetches the branch and records its commit ID. It reads `.cisys/workflows/ci.yml` and stores the text with the build, then validates it.
2. **Base.** `container` is looked up among the local images, and the image starts from its ID (see **The container image**). Nothing is pulled.
   The build log then shows the generated Dockerfiles, as they were written, under `==> Dockerfile.prepare:` and each job's `Dockerfile` heading alongside the command that builds it under `==> Command:`, so a failing step can be read against exactly what ran. With Podman every `RUN` is a quoted heredoc (`RUN <<'CISYS'` … `CISYS`), so the file reads as the shell it runs: the tool installation, the dependencies (passed as `set -- 'name' 'package' …`), the environment file and each step. Nothing in it is expanded by the builder. If a line of a step equals the delimiter, that `RUN` uses `CISYS_1` instead. Docker's legacy builder has no heredocs, so with Docker each `RUN` is in the JSON exec form. Neither contains a secret: the backend clones the branch itself.
3. **Tools, dependencies and checkout (shared preparation).** `git`, `make`, `podman` and `podman-compose` are installed as root if the image lacks them, then the workflow's `dependencies`. This preparation step has network access, writes `/etc/cisys-environment` and copies the checkout (and project cache, if enabled) into `/workspace` once per build, owned by `65534:65534`.
4. **Checkout details.** A build started by hand is **on the branch being tested**; automatic, scheduled and pull request builds check out the exact commit, with a detached `HEAD`. The checkout keeps its `.git` directory but is shallow, one commit deep, so `git status`, `git log -1` and `git rev-parse HEAD` work and older history is not there. `HOME` is `/tmp`.
5. **Isolated jobs.** Each job runs sequentially in dependency order in its own isolated container started from the prepared image, as `65534:65534`, in `/workspace`, **without network** (except through the egress proxy, see **Network for steps**), with the workflow's, the job's and the step's `environment` variables set. Each job records its own status (`QUEUED`, `RUNNING`, `PASSED`, `FAILED`, `CANCELLED`, `SKIPPED`), timeout, exit code and log.
6. **Result.** If a job fails or times out, subsequent jobs are marked `SKIPPED` and the build stops with status `FAILED` and that job's exit code (none on timeout). When every job succeeds, the build is `PASSED`.
7. **Cleanup.** Each job's final step removes the files the steps wrote under `/workspace`, `/tmp` and `/var/tmp` (`==> Removing the files the steps wrote`), and the preparation and job images are removed when the build ends. The build and per-job logs, the workflow text, the commit ID and the base image digest are kept.

The whole image build has the build timeout, ten minutes by default. Individual jobs can also set a shorter `timeout` in minutes; whichever expires first stops the job. Admins set the build timeout under **Settings** → **Builds**; see **Builds**.

### Steps and shells

* Each `run` step runs in a new `sh -c`, so a `cd` or a variable set in a step does not carry over to the next step; use `environment` for variables every step needs. Files written to `/workspace` or `/tmp` do carry over.
* In a job **without** `wait` steps, each step is its own `RUN`, a shell of its own. A process started in the background ends when its step ends.
* A job **with** a `wait` step runs as one `RUN`. A service started in the background by one step, such as `make platform-start`, therefore keeps running for the later steps of that job and stops when the job ends.
* A `wait` step checks the kernel's listening sockets (`/proc/net/tcp` and `/proc/net/tcp6`) once a second, for up to five minutes, so it needs only `sh` and `grep`. If the port is not listening by then, the step fails.

### Network for steps

By default, steps cannot reach the network. A step that downloads dependencies, such as `mvn package` or `npm install` without a local cache, fails. Either use a base image that already has them, or have an admin allow the registries under **Settings > Network**.

That page lists the allowed hosts like the **Projects** page lists projects: each host has a name, and admins add, edit and remove hosts one at a time. **Templates** add every host a well-known registry needs in one click: npm, Yarn, Maven Central, Gradle, PyPI, crates.io, Go modules, RubyGems and GitHub. A template skips hosts that are already on the list.

Once the list has hosts, every step gets a proxy for HTTPS:

* The step itself still has no network. The only way out is a socket to the backend's egress proxy. Each step starts `socat` on `127.0.0.1:3128` to forward to it, and the build installs `socat` along with the other tools.
* The build log shows what the network allows and what was used: `==> Network: HTTPS through the proxy to …` lists the allowed hosts and ports when the build starts, `==> Network connected: host:port (address)` appears once for each destination a step reached, and `==> Network denied: host:port (reason)` for each refusal. A tool that ignores the proxy never reaches it; it fails with an unknown host instead, as the step has no DNS.
* Each step first checks that it can reach the socket. If it cannot, the step fails with `==> Network proxy unreachable: /run/cisys/proxy.sock: …` and the reason, rather than with errors from `npm` or Maven.
* On SELinux hosts, such as Fedora and Red Hat Enterprise Linux, a container may not connect to a socket that the backend serves. Builds with network therefore run without SELinux labels (`--security-opt=label=disable`). They are still rootless, without privileges, as `65534:65534` and without network of their own. Builds without network keep their labels.
* `ALL_PROXY`, `HTTP_PROXY`, `FTP_PROXY` and `NO_PROXY` (in both cases) are cleared, and `HTTPS_PROXY` and `https_proxy` are set to `http://127.0.0.1:3128`, so `npm`, `pip`, `cargo`, `curl` and Git over HTTPS use the proxy. Java tools such as Maven and Gradle get `-Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=3128` through `JAVA_TOOL_OPTIONS`, plus `-Daether.connector.http.useSystemProperties=true`, without which Maven ignores the proxy and fails with `Unknown host repo.maven.apache.org`. Maven Central is `repo.maven.apache.org`; add it under **Settings** → **Network**.
* Only HTTPS goes through, on port 443 unless the server sets other ports in `cisys.build.network.ports`. Plain HTTP, SSH and other ports are refused. A refused connection is shown in the log as `==> Network denied: host:port (reason)`.
* The proxy allows hosts on the list only, or every public host with `*`. It never connects to loopback, private, link-local or metadata addresses (such as `169.254.169.254`), the backend host's own addresses, or the database and Keycloak hosts, even when a listed name resolves to one of them.
* This works with Podman only. With Docker, a build fails with `Network access is not supported with docker` while the list has hosts.

| Entry | Allows |
|-------|--------|
| `registry.npmjs.org` | That host only |
| `*.maven.org` | Every subdomain of `maven.org`, but not `maven.org` itself |
| `151.101.0.0/16` | Public addresses in the range, when a step connects to an address directly |
| `*` or `all` | Every public host (the **All public hosts** template) |

Private, loopback and link-local addresses and ranges cannot be entered. An empty list means no network.

`*` is still not unrestricted networking: protected addresses, the backend and its services stay unreachable, and only the allowed ports go through. But a step can then send data to any public host, so prefer naming the registries a build needs.

## Private repositories

A private repository is fetched with the credential an admin set on the project, or with the token of the project's team. The backend uses it for its own fetch only. The image build does not receive it, so it is not written into a layer, the Containerfile, the build arguments or the log, and steps cannot read it. See **Private Git repositories** in the **Builds** chapter.

Never put secrets in a workflow file, because each build stores the file and shows it on the build page.

## Build reports

A workflow can ask for reports, which run after the jobs against the build's checkout. A report never changes the build's status: a report that fails or times out is noted in the build log and the build keeps its result. Each report is a tab on the build page, labelled with its `name`, which must be unique in the workflow. Reports run for passed, failed and timed-out builds, but not for cancelled ones, and they read the backend's checkout, so files the steps wrote are not visible to them. A report that runs a program, such as `orangu`, is stopped after 10 minutes, only its first 1 MiB of output is kept, and a non-zero exit fails the report. A stored report is cut at 16 MiB, and its tab says so. A workflow has at most 20 reports; a type is a lowercase name of at most 50 characters (`[a-z][a-z0-9-]*`), and option values are text of at most 4000 characters. A type that is not set up is skipped, with `Report … skipped` in the build log. Report programs run on the cisys server with its plugins and database, so a remote build does not run them and has no report tabs.

```yaml
reports:
  list:
    - name: List
  orangu:
    - name: Review
      prompt: /auto_review
```

* `list` lists the workflow's dependencies and the files of the checkout.
* `orangu` runs `orangu -p "<prompt>"` in the checkout and keeps what it prints, such as the review of `/auto_review`. `prompt` is required. The program runs on the cisys host, not in the build container, with no input. It runs only when an admin has set up the type under **Settings** → **Reports**, and never for a pull request build.

A report program gets only these environment variables of cisys: `PATH`, `HOME`, `USER`, `LANG`, `LC_ALL` and `TMPDIR`. The rest, such as database passwords and tokens, are left out. This only filters the environment: the program still runs as the OS user of cisys and can read whatever that user can, including the files under `HOME`.

### Settings > Reports

Admins set up report types under **Settings** → **Reports**: the type (the key under `reports`), the installed Java class that runs it, and its variables, one `key=value` per line. The `orangu` class takes `path`, the path to the orangu executable; without it `orangu` is looked up on the `PATH` of cisys. The path is set here and cannot be set from a workflow. A type without a setting uses the built-in class of the same name, except a type that runs a program on the host, such as `orangu`, which is skipped.

| Method | Path | Result |
| :----- | :--- | :----- |
| GET | `/api/report-plugins` | The configured types and the installed classes |
| PUT | `/api/report-plugins/{type}` | Sets the class and variables of a type |
| DELETE | `/api/report-plugins/{type}` | Removes the setting of a type |

All three are for admins. A class that is not an installed report type answers `400`.

## On the build page

The build page shows the workflow file the build read, under **Workflow**, and the Dockerfile the build generated from it, under **Dockerfile** (with Docker, the preparation file comes first). A queued build shows *Not read yet* and *Not generated yet*. A build that failed before it got that far shows *None*. Entries with more than one line show only their first line; the arrow in front of it unfolds the rest. **Image** shows the full name of the base image the build found, for example `docker.io/library/alpine:3.23`, followed by its digest in parentheses when known.

## Limits

* One workflow file per branch, at a fixed path. Builds start from the web UI, from new commits and pull requests (**Settings** → **Builds**), and from a project's schedules; the settings and schedules, not the workflow file, decide when builds run and which branches are watched.
* All jobs run one after another in dependency order, each in an isolated container from a shared preparation image. Jobs do not run in parallel yet.
* Steps reach the network only through the HTTPS proxy, for the hosts an admin allowed, and there are no per-step timeouts or per-step caches. A project can keep one cache directory between builds, at `$HOME/.cisys/<project>`; it is saved only when every step passed, and never by a pull request build. See **Cache** in the **Projects** chapter.
* Build containers have memory, CPU and process limits, and checkouts have size and file limits; see **Builds**.
* `dependencies` names one package per entry for the container's distribution; there is no per-distribution choice of package names in a single workflow.
