/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Runs a container runtime and turns its output into build logs. This is the part of build
 * execution that has no database, CDI, or HTTP dependency, so it can be shared with a remote
 * builder agent later.
 */
final class BuildRuntime {
  private static final System.Logger LOG = System.getLogger(BuildRuntime.class.getName());

  /** The same shape as {@link AllowedImage#PATTERN}, kept here so this class stays CDI-free. */
  private static final String IMAGE_NAME = "[A-Za-z0-9][A-Za-z0-9_./:@-]{0,200}";

  /** Runs a container runtime command. Replaced in tests so cleanup never reaches the host. */
  interface RuntimeCommand {
    Result run(List<String> args, int timeout, int limit) throws Exception;
  }

  final String runtime;
  final RuntimeCommand commands;
  private final boolean podman;
  private volatile String podmanVersion;

  BuildRuntime(String runtime, RuntimeCommand commands) {
    this(runtime, commands, isPodmanExecutable(runtime));
  }

  private static boolean isPodmanExecutable(String runtime) {
    if (runtime == null || runtime.isBlank()) {
      return false;
    }
    Path file = Path.of(runtime).getFileName();
    return file != null && "podman".equals(file.toString());
  }

  /** A seam for tests that run a fake runtime executable as Podman. */
  BuildRuntime(String runtime, RuntimeCommand commands, boolean podman) {
    this.runtime = runtime;
    this.commands = commands;
    this.podman = podman;
  }

  /** Whether this runs the Podman command line rather than the Docker one. */
  boolean podman() {
    return podman;
  }

  /** Podman 4's builder cannot read the heredocs in the generated Containerfiles. */
  void requireSupportedPodman() throws Exception {
    if (!podman) {
      return;
    }
    String v = podmanVersion;
    if (v == null) {
      Result r = command(List.of(runtime, "version", "--format", "{{.Client.Version}}"), 30, 4096);
      if (r.timeout() || r.code() != 0) {
        throw new IllegalStateException("Container command failed");
      }
      v = r.output().strip();
      podmanVersion = v;
    }
    if (!supportedPodman(v)) {
      throw new IllegalArgumentException(
          "Podman " + v + " is not supported; builds need Podman 5 or later");
    }
  }

  /** True from Podman 5 on, and for a version that cannot be read. */
  static boolean supportedPodman(String version) {
    Matcher m = Pattern.compile("^v?(\\d{1,4})\\.").matcher(version.strip());
    return !m.find() || Integer.parseInt(m.group(1)) >= 5;
  }

  /** The legacy builder enforces the resource flags; BuildKit accepts but ignores them. */
  static final Map<String, String> LEGACY_BUILDER = Map.of("DOCKER_BUILDKIT", "0");

  /** Resource flags understood by both the Docker legacy builder and Podman's build. */
  static List<String> resourceLimits(int memoryMib, int cpus, int pids) {
    return List.of(
        "--memory=" + memoryMib + "m",
        "--cpu-period=100000",
        "--cpu-quota=" + (cpus * 100_000L),
        "--ulimit=nproc=" + pids + ":" + pids);
  }

  /** Labels every image this runtime creates, so a later process can find its leftovers. */
  static final String BUILD_LABEL = "cisys.build";

  static final String BUILDER_LABEL = "cisys.builder";

  /** One image build command; the caller appends the build context last. */
  List<String> buildCommand(Path file, String tag, int[] limits) {
    return buildCommand(file, tag, limits, 0L, null);
  }

  List<String> buildCommand(Path file, String tag, int[] limits, long buildId, Long builderId) {
    List<String> build =
        new ArrayList<>(List.of(runtime, "build", "--no-cache", "-f", file.toString(), "-t", tag));
    if (buildId > 0) {
      build.add("--label=" + BUILD_LABEL + "=" + buildId);
    }
    if (builderId != null && builderId > 0) {
      build.add("--label=" + BUILDER_LABEL + "=" + builderId);
    }
    if (podman()) {
      build.addAll(List.of("--pull=never", "--layers=false", "--security-opt=no-new-privileges"));
    } else {
      // The legacy builder keeps the container of a failed step unless told otherwise.
      build.add("--force-rm");
    }
    build.addAll(resourceLimits(limits[2], limits[3], limits[4]));
    return build;
  }

  /**
   * Removes labelled containers and images that do not belong to a build still in {@code keep}. The
   * build labels are on the images; a Podman build's working containers cannot carry a label, so
   * they are matched by the build name of an orphaned labelled image.
   */
  void sweep(long builderId, java.util.Set<Long> keep) {
    if (runtime == null || builderId <= 0) {
      return;
    }
    java.util.Set<Long> orphaned = new java.util.LinkedHashSet<>();
    // Remove containers before images so a working container cannot keep an image busy.
    try {
      for (String name :
          listing(
              List.of(
                  runtime,
                  "ps",
                  "-a",
                  "--external",
                  "--filter",
                  "label=" + BUILDER_LABEL + "=" + builderId,
                  "--format",
                  "{{.Names}}"))) {
        long build = buildIdIn(name);
        if (build == 0 || !keep.contains(build)) {
          try {
            removeContainer(name);
          } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "Could not remove container " + name, e);
          }
        }
      }
    } catch (RuntimeException e) {
      LOG.log(System.Logger.Level.WARNING, "Could not list builder containers", e);
    }
    try {
      for (String name :
          listing(
              List.of(
                  runtime,
                  "images",
                  "--filter",
                  "label=" + BUILDER_LABEL + "=" + builderId,
                  "--format",
                  "{{.Repository}}:{{.Tag}}"))) {
        long build = buildIdIn(name);
        if (build > 0 && !keep.contains(build)) {
          orphaned.add(build);
          try {
            removeImage(name);
          } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "Could not remove image " + name, e);
          }
        }
      }
    } catch (RuntimeException e) {
      LOG.log(System.Logger.Level.WARNING, "Could not list builder images", e);
    }
    for (Long build : orphaned) {
      try {
        kill(build);
      } catch (RuntimeException e) {
        LOG.log(System.Logger.Level.WARNING, "Could not remove build " + build, e);
      }
    }
  }

  /** Removes the containers and images of one build, e.g. an id the server told us to kill. */
  void kill(long buildId) {
    if (runtime == null || buildId <= 0) {
      return;
    }
    try {
      for (String name :
          listing(
              List.of(
                  runtime,
                  "ps",
                  "-a",
                  "--external",
                  "--filter",
                  "name=^cisys-build-" + buildId + "(-|$)",
                  "--format",
                  "{{.Names}}"))) {
        if (buildIdIn(name) != buildId) {
          continue;
        }
        try {
          removeContainer(name);
        } catch (RuntimeException e) {
          LOG.log(System.Logger.Level.WARNING, "Could not remove container " + name, e);
        }
      }
    } catch (RuntimeException e) {
      LOG.log(System.Logger.Level.WARNING, "Could not list containers of build " + buildId, e);
    }
    if (systemdCgroups()) {
      try {
        stopSlice(slice(buildId));
      } catch (Exception e) {
        LOG.log(System.Logger.Level.WARNING, "Could not stop slice of build " + buildId, e);
      }
    }
    try {
      for (String id :
          listing(
              List.of(
                  runtime,
                  "images",
                  "--filter",
                  "label=" + BUILD_LABEL + "=" + buildId,
                  "--format",
                  "{{.ID}}"))) {
        try {
          removeImage(id);
        } catch (RuntimeException e) {
          LOG.log(System.Logger.Level.WARNING, "Could not remove image " + id, e);
        }
      }
    } catch (RuntimeException e) {
      LOG.log(System.Logger.Level.WARNING, "Could not list images of build " + buildId, e);
    }
  }

  private List<String> listing(List<String> command) {
    try {
      Result r = commands.run(command, 30, 1_000_000);
      if (r.timeout() || r.code() != 0) {
        throw new IllegalStateException("Listing failed: " + r.output().strip());
      }
      return r.output().lines().map(String::strip).filter(s -> !s.isEmpty()).toList();
    } catch (Exception e) {
      throw new IllegalStateException("Could not list labelled resources", e);
    }
  }

  /** The build id in a build container or image name, or 0 when it is not one of ours. */
  static long buildIdIn(String name) {
    java.util.regex.Matcher m = java.util.regex.Pattern.compile("cisys-build-(\\d+)").matcher(name);
    return m.find() ? parseLong(m.group(1)) : 0;
  }

  private static long parseLong(String value) {
    try {
      return Long.parseLong(value);
    } catch (NumberFormatException e) {
      return 0;
    }
  }

  /** The seconds left on a build budget, so the Docker preparation and steps share it. */
  static int remainingSeconds(long deadlineNanos) {
    long seconds = TimeUnit.NANOSECONDS.toSeconds(deadlineNanos - System.nanoTime());
    return (int) Math.max(1, seconds);
  }

  /** Containers a previous runner process left behind when it did not get to remove them. */
  List<String> staleContainers() {
    if (runtime == null) {
      return List.of();
    }
    try {
      // Podman lists the builder's working containers only with --external.
      List<String> ps = new ArrayList<>(List.of(runtime, "ps", "-a"));
      if (podman()) {
        ps.add("--external");
      }
      ps.addAll(List.of("--format", "{{.Names}}"));
      Result r = commands.run(ps, 15, 1_000_000);
      if (r.timeout() || r.code() != 0) {
        throw new IllegalStateException("Container listing failed");
      }
      return r.output()
          .lines()
          .map(String::strip)
          .filter(n -> n.startsWith("cisys-build-"))
          .toList();
    } catch (Exception e) {
      throw new IllegalStateException("Could not list containers", e);
    }
  }

  /** Removes one stale build container. */
  void removeContainer(String name) {
    try {
      Result r = commands.run(List.of(runtime, "rm", "-f", name), 15, 4096);
      if (r.timeout() || r.code() != 0) {
        throw new IllegalStateException("Container command failed");
      }
    } catch (Exception e) {
      throw new IllegalStateException("Could not remove container " + name, e);
    }
  }

  /** The tag of a build's base image, which Podman's working containers are named after. */
  static String baseTag(long id) {
    return "localhost/cisys-build-" + id + "-base";
  }

  void tag(String imageId, String tag) throws Exception {
    Result r = commands.run(List.of(runtime, "tag", imageId, tag), 30, 4096);
    if (r.timeout() || r.code() != 0) {
      throw new IllegalStateException("Could not tag the base image: " + r.output().strip());
    }
  }

  /**
   * The systemd slice of a build's {@code RUN} processes. Podman starts each in a scope of its own,
   * outside the build command's process tree, so a stopped build command leaves them running; the
   * slice stops them all.
   */
  static String slice(long id) {
    return "cisys-build-" + id + ".slice";
  }

  /** The parent slice of every build's slice. */
  static final String BUILDS_SLICE = "cisys-build.slice";

  private volatile Boolean systemdCgroups;

  /**
   * Whether Podman manages cgroups with systemd, so builds can run in a slice of their own. Probed
   * once per runtime instance, and {@link BuildRunner} keeps one instance for its whole process.
   */
  boolean systemdCgroups() {
    Boolean v = systemdCgroups;
    if (v == null) {
      synchronized (this) {
        v = systemdCgroups;
        if (v == null) {
          v = probeSystemdCgroups();
          systemdCgroups = v;
        }
      }
    }
    return v;
  }

  private boolean probeSystemdCgroups() {
    try {
      Result r =
          commands.run(List.of(runtime, "info", "--format", "{{.Host.CgroupManager}}"), 30, 4096);
      boolean v = !r.timeout() && r.code() == 0 && r.output().strip().equals("systemd");
      if (!v) {
        LOG.log(
            System.Logger.Level.INFO,
            "Podman does not use systemd cgroups; build processes are stopped with Podman");
      }
      return v;
    } catch (Exception e) {
      return false;
    }
  }

  /**
   * Stops a systemd slice, and so every process in it, of this user's manager. SIGKILL first so a
   * process that ignores SIGTERM cannot make the stop wait for its timeout.
   */
  void stopSlice(String slice) throws Exception {
    Result killed =
        commands.run(systemctl("kill", "--signal=SIGKILL", "--kill-whom=all", slice), 10, 4096);
    Result r = commands.run(systemctl("stop", slice), 10, 4096);
    // A slice that does not exist is already stopped; systemctl reports that as "not loaded".
    if ((r.timeout() || r.code() != 0) && !sliceMissing(r)) {
      throw new IllegalStateException("systemctl failed: " + r.output().strip());
    }
    if ((killed.timeout() || killed.code() != 0) && !sliceMissing(killed)) {
      LOG.log(
          System.Logger.Level.WARNING,
          "Could not kill the processes of " + slice + ": " + killed.output().strip());
    }
  }

  private static boolean sliceMissing(Result result) {
    if (result.timeout() || result.code() == 0) {
      return false;
    }
    String output =
        result.output() == null ? "" : result.output().toLowerCase(java.util.Locale.ROOT);
    return output.contains("not loaded")
        || output.contains("could not be found")
        || output.contains("does not exist")
        || output.contains("no such unit");
  }

  private static List<String> systemctl(String... args) {
    List<String> command = new ArrayList<>(List.of("systemctl"));
    if (!"root".equals(System.getProperty("user.name"))) {
      command.add("--user");
    }
    command.addAll(List.of(args));
    return command;
  }

  /**
   * Cleans up after one Podman build. A stopped, timed-out or cancelled build leaves its {@code
   * RUN} processes running, in {@code slice} when it is not null, and the builder's working
   * containers with everything the steps wrote. Stops those processes, removes the containers, then
   * the build's tag of its base image. Waits for the build command to exit first, so nothing is
   * removed under it.
   */
  void removeBase(String tag, String slice, Process build) {
    if (build != null) {
      try {
        build.waitFor(15, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
    if (slice != null) {
      try {
        stopSlice(slice);
      } catch (Exception e) {
        LOG.log(System.Logger.Level.WARNING, "Could not stop the processes of " + slice, e);
      }
    }
    String container = tag.substring(tag.indexOf('/') + 1) + "-working-container";
    try {
      Result r =
          commands.run(
              List.of(runtime, "ps", "-a", "--external", "-q", "--filter", "name=^" + container),
              15,
              1_000_000);
      if (r.timeout() || r.code() != 0) {
        throw new IllegalStateException("Container listing failed: " + r.output().strip());
      }
      for (String c : r.output().lines().map(String::strip).filter(l -> !l.isEmpty()).toList()) {
        removeContainer(c);
      }
    } catch (Exception e) {
      LOG.log(System.Logger.Level.WARNING, "Could not remove the build containers of " + tag, e);
    }
    try {
      removeImage(tag);
    } catch (Exception e) {
      LOG.log(System.Logger.Level.WARNING, "Could not remove the tag " + tag, e);
    }
  }

  /** Images of builds a previous runner process did not get to remove. */
  List<String> staleImages() {
    if (runtime == null) {
      return List.of();
    }
    try {
      Result r =
          commands.run(List.of(runtime, "images", "--format", "{{.Repository}}"), 15, 1_000_000);
      if (r.timeout() || r.code() != 0) {
        throw new IllegalStateException("Image listing failed");
      }
      return r.output()
          .lines()
          .map(String::strip)
          .filter(n -> n.matches("(localhost/)?cisys-build-[0-9]+(-prepare|-base|-job-[0-9]+)?"))
          .distinct()
          .toList();
    } catch (Exception e) {
      throw new IllegalStateException("Could not list images", e);
    }
  }

  /** A base tag is only untagged: the image it names may have no other name, and stays. */
  void removeImage(String name) {
    try {
      Result r =
          commands.run(
              name.endsWith("-base")
                  // With only the image, untag would remove every name of the image.
                  ? List.of(runtime, "untag", name, name)
                  : List.of(runtime, "rmi", "-f", name),
              60,
              4096);
      if (r.timeout() || r.code() != 0) {
        throw new IllegalStateException("Image command failed");
      }
    } catch (Exception e) {
      throw new IllegalStateException("Could not remove image " + name, e);
    }
  }

  /** Every local image with its full ID, for resolving a workflow's base image. */
  List<ImageReference.Local> localImages() throws Exception {
    Result r =
        command(
            List.of(
                runtime, "images", "--no-trunc", "--format", "{{.Repository}}\t{{.Tag}}\t{{.ID}}"),
            30,
            1_000_000);
    if (r.timeout() || r.code() != 0) {
      throw new IllegalStateException("Container command failed");
    }
    List<ImageReference.Local> images = new ArrayList<>();
    for (String line : r.output().split("\n")) {
      String[] f = line.strip().split("\t");
      if (f.length != 3) {
        continue;
      }
      String id = f[2].replace("sha256:", "");
      if (id.matches("[0-9a-f]{64}")) {
        images.add(new ImageReference.Local(f[0], f[1], id));
      }
    }
    return images;
  }

  record LocalImage(String name, String id, String size, String created) {}

  /** Lists the tagged images in the local container runtime. */
  List<LocalImage> images() throws Exception {
    Result r =
        command(
            List.of(
                runtime,
                "images",
                "--format",
                "{{.Repository}}\t{{.Tag}}\t{{.ID}}\t{{.Size}}\t{{.CreatedSince}}"),
            30,
            1000000);
    if (r.timeout() || r.code() != 0) {
      throw new IllegalStateException("Container command failed");
    }
    Map<String, LocalImage> images = new TreeMap<>();
    for (String line : r.output().split("\n")) {
      String[] f = line.split("\t");
      if (f.length < 5 || f[0].equals("<none>") || f[1].equals("<none>")) {
        continue;
      }
      String name = f[0] + ":" + f[1];
      if (!f[0].matches("(localhost/)?cisys-build-[0-9]+(-prepare|-base|-job-[0-9]+)?")
          && name.matches(IMAGE_NAME)) {
        images.putIfAbsent(name, new LocalImage(name, f[2], f[3], f[4]));
      }
    }
    return List.copyOf(images.values());
  }

  /**
   * Pulls an image into the local container runtime. Returns the runtime's output when the pull
   * fails.
   */
  Optional<String> pull(String name) throws Exception {
    Result r = command(List.of(runtime, "pull", name), 600, 8192);
    return r.code() == 0 && !r.timeout()
        ? Optional.empty()
        : Optional.of(r.timeout() ? "Pull timed out" : tail(r.output()));
  }

  /**
   * Removes an image from the local container runtime. Returns the runtime's output when the
   * removal fails.
   */
  Optional<String> remove(String name) throws Exception {
    Result r = command(List.of(runtime, "rmi", name), 60, 8192);
    return r.code() == 0 && !r.timeout()
        ? Optional.empty()
        : Optional.of(r.timeout() ? "Removal timed out" : tail(r.output()));
  }

  private static String tail(String s) {
    s = s.strip();
    return s.length() > 500 ? "…" + s.substring(s.length() - 500) : s;
  }

  static class Result {
    private final int code;
    private final boolean timeout;
    private final String output;

    Result(int code, boolean timeout, String output) {
      this.code = code;
      this.timeout = timeout;
      this.output = output;
    }

    int code() {
      return code;
    }

    boolean timeout() {
      return timeout;
    }

    String output() {
      return output;
    }
  }

  static Result command(List<String> args, int timeout, int limit) throws Exception {
    Process p = new ProcessBuilder(args).redirectErrorStream(true).start();
    p.getOutputStream().close();
    ByteArrayOutputStream buffer = new ByteArrayOutputStream();
    boolean[] truncated = {false};
    Thread reader =
        Thread.ofPlatform()
            .daemon(true)
            .start(() -> {
              try (var in = p.getInputStream()) {
                byte[] bytes = new byte[8192];
                int n;
                while ((n = in.read(bytes)) != -1) {
                  synchronized (buffer) {
                    int count = Math.min(n, limit - buffer.size());
                    buffer.write(bytes, 0, count);
                    if (count < n) {
                      truncated[0] = true;
                    }
                  }
                }
              } catch (IOException ignored) {
              }
            });
    try {
      boolean done = p.waitFor(timeout, TimeUnit.SECONDS);
      if (!done) {
        p.destroyForcibly();
        p.waitFor(5, TimeUnit.SECONDS);
      }
      reader.join(2000);
      synchronized (buffer) {
        return new Result(
            done ? p.exitValue() : -1,
            !done,
            buffer.toString(StandardCharsets.UTF_8)
                + (truncated[0] ? "\n[output truncated]\n" : ""));
      }
    } finally {
      if (p.isAlive()) {
        p.destroyForcibly();
      }
    }
  }

  static String checked(List<String> args, int timeout) throws Exception {
    Result r = command(args, timeout, 4096);
    if (r.timeout() || r.code() != 0) {
      throw new IllegalStateException("Container command failed");
    }
    return r.output();
  }

  String digest(String image) {
    try {
      String d =
          checked(
                  List.of(
                      runtime, "image", "inspect", "--format", "{{index .RepoDigests 0}}", image),
                  15)
              .trim();
      return d.length() <= 300 && d.matches("\\S+@sha256:[0-9a-f]{64}") ? d : null;
    } catch (Exception e) {
      return null;
    }
  }

  interface LogSink {
    void append(byte[] bytes, int off, int len);
  }

  /**
   * Passes the output of a Docker build on to the log, and remembers the image of the last step the
   * legacy builder committed, which it prints as {@code " ---> <id>"}. The first such line is the
   * image the build starts {@code FROM}, so it is not a step image.
   */
  static class StepImages implements LogSink {
    private static final Pattern IMAGE = Pattern.compile(" ---> ([0-9a-f]{12})");
    private final LogSink log;
    private final StringBuilder line = new StringBuilder();
    private String from;
    private String last;

    StepImages(LogSink log) {
      this.log = log;
    }

    @Override
    public void append(byte[] bytes, int off, int len) {
      for (int i = off; i < off + len; i++) {
        if (bytes[i] == '\n') {
          Matcher m = IMAGE.matcher(line);
          if (m.matches()) {
            if (from == null) {
              from = m.group(1);
            } else {
              last = m.group(1);
            }
          }
          line.setLength(0);
        } else if (line.length() < 64) {
          line.append((char) bytes[i]);
        }
      }
      log.append(bytes, off, len);
    }

    /** The image of the last step, or null when no step got that far. */
    String last() {
      return last;
    }
  }

  /**
   * Removes the image of the last step of a failed Docker build. The build never got its tag, so
   * removing the tags leaves that image, and the untagged images under it, behind. Only a dangling
   * image is removed, so an image anything else uses stays.
   */
  void removeStepImage(StepImages images) {
    String id = images == null ? null : images.last();
    if (id == null) {
      return;
    }
    try {
      Result r =
          commands.run(
              List.of(runtime, "images", "-q", "--no-trunc", "--filter", "dangling=true"),
              15,
              1_000_000);
      if (r.timeout() || r.code() != 0) {
        throw new IllegalStateException("Image listing failed");
      }
      if (r.output().lines().map(String::strip).anyMatch(l -> l.startsWith("sha256:" + id))) {
        Result rm = commands.run(List.of(runtime, "rmi", id), 60, 4096);
        if (rm.timeout() || rm.code() != 0) {
          throw new IllegalStateException("Image command failed");
        }
      }
    } catch (Exception e) {
      LOG.log(System.Logger.Level.WARNING, "Could not remove the step image " + id, e);
    }
  }

  static class Streamed {
    private final int code;
    private final boolean timeout;
    private final boolean truncated;
    private final long totalBytes;
    private final Throwable readerError;

    Streamed(int code, boolean timeout, boolean truncated, long totalBytes, Throwable readerError) {
      this.code = code;
      this.timeout = timeout;
      this.truncated = truncated;
      this.totalBytes = totalBytes;
      this.readerError = readerError;
    }

    int code() {
      return code;
    }

    boolean timeout() {
      return timeout;
    }

    boolean truncated() {
      return truncated;
    }

    long totalBytes() {
      return totalBytes;
    }

    Throwable readerError() {
      return readerError;
    }
  }

  /** A later stage only gets what earlier stages left, so one build stores at most maxBytes. */
  static long remainingLogBytes(long maxBytes, Streamed earlier) {
    return Math.max(0, maxBytes - earlier.totalBytes());
  }

  static Streamed stream(List<String> args, int timeout, LogSink sink, long maxBytes)
      throws Exception {
    return stream(args, timeout, sink, maxBytes, p -> {});
  }

  static Streamed stream(
      List<String> args, int timeout, LogSink sink, long maxBytes, Consumer<Process> started)
      throws Exception {
    return stream(args, timeout, sink, maxBytes, 30_000, 5_000, started);
  }

  /** As above, with extra environment variables for the container command. */
  static Streamed stream(
      List<String> args,
      int timeout,
      LogSink sink,
      long maxBytes,
      Consumer<Process> started,
      Map<String, String> environment)
      throws Exception {
    return stream(args, timeout, sink, maxBytes, 30_000, 5_000, started, environment);
  }

  static Streamed stream(
      List<String> args,
      int timeout,
      LogSink sink,
      long maxBytes,
      long drainMillis,
      long forceMillis)
      throws Exception {
    return stream(args, timeout, sink, maxBytes, drainMillis, forceMillis, p -> {});
  }

  /**
   * Output beyond maxBytes, or after the sink fails, is still read and discarded so the process
   * never blocks.
   */
  static Streamed stream(
      List<String> args,
      int timeout,
      LogSink sink,
      long maxBytes,
      long drainMillis,
      long forceMillis,
      Consumer<Process> started)
      throws Exception {
    return stream(args, timeout, sink, maxBytes, drainMillis, forceMillis, started, Map.of());
  }

  static Streamed stream(
      List<String> args,
      int timeout,
      LogSink sink,
      long maxBytes,
      long drainMillis,
      long forceMillis,
      Consumer<Process> started,
      Map<String, String> environment)
      throws Exception {
    ProcessBuilder builder = new ProcessBuilder(args).redirectErrorStream(true);
    builder.environment().putAll(environment);
    Process p = builder.start();
    p.getOutputStream().close();
    started.accept(p);
    InputStream raw = p.getInputStream();
    AtomicLong total = new AtomicLong();
    AtomicReference<Throwable> error = new AtomicReference<>();
    AtomicBoolean forced = new AtomicBoolean();
    Thread reader =
        Thread.ofPlatform()
            .daemon(true)
            .name("cisys-log-reader")
            .start(() -> {
              byte[] buf = new byte[8192];
              boolean sinkOk = true;
              int n;
              try {
                while ((n = raw.read(buf)) != -1) {
                  long before = total.getAndAdd(n);
                  int keep = (int) Math.max(0, Math.min(n, maxBytes - before));
                  if (keep > 0 && sinkOk) {
                    try {
                      sink.append(buf, 0, keep);
                    } catch (Throwable t) {
                      error.compareAndSet(null, t);
                      sinkOk = false;
                    }
                  }
                }
              } catch (Throwable t) {
                if (!forced.get()) {
                  error.compareAndSet(null, t);
                }
              }
            });
    try {
      boolean done = p.waitFor(timeout, TimeUnit.SECONDS);
      if (!done) {
        p.destroyForcibly();
        p.waitFor(5, TimeUnit.SECONDS);
      }
      reader.join(drainMillis);
      if (reader.isAlive()) {
        // Something still holds the pipe open, such as a background child.
        forced.set(true);
        p.descendants().forEach(ProcessHandle::destroyForcibly);
        try {
          raw.close();
        } catch (IOException ignored) {
        }
        reader.join(forceMillis);
      }
      Throwable err = error.get();
      if (err == null && reader.isAlive()) {
        err = new IllegalStateException("Log reader did not stop");
      }
      return new Streamed(
          done ? p.exitValue() : -1, !done, total.get() > maxBytes, total.get(), err);
    } finally {
      if (p.isAlive()) {
        p.destroyForcibly();
      }
    }
  }

  static void delete(Path dir) throws IOException {
    try (var files = Files.walk(dir)) {
      for (Path f : files.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(f);
      }
    }
  }
}
