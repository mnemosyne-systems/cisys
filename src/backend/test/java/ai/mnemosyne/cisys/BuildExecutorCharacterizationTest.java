/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Pins the observable result of the local execution body before it moves out of {@link
 * BuildRunner}. These tests use a fake container runtime and a local repository, so they need no
 * network and no real container engine.
 */
@QuarkusTest
class BuildExecutorCharacterizationTest {
  @Inject BuildRunner runner;
  @Inject RepositoryMirror mirrors;
  @Inject BuildLogs logs;

  @TempDir Path temp;

  @org.junit.jupiter.api.BeforeEach
  void unwrap() {
    runner = io.quarkus.arc.ClientProxy.unwrap(runner);
  }

  private record Ran(long buildId, String log) {
    Build build() {
      return QuarkusTransaction.requiringNew().call(() -> Build.findById(buildId));
    }
  }

  private String script(boolean failSteps) throws Exception {
    Path script = temp.resolve("fake-runtime");
    Files.writeString(
        script,
        """
        #!/bin/sh
        case "$1" in
          images)
            for arg in "$@"; do
              if [ "$arg" = "-q" ]; then exit 0; fi
            done
            printf 'alpine\\t3.23\\t0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef\\n'
            ;;
          image)
            echo 'example/alpine@sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef'
            ;;
          build)
            if [ "%s" = "true" ]; then
              for arg in "$@"; do
                case "$arg" in
                  *Dockerfile.prepare) echo 'Step 1/2 : FROM alpine'; echo ' ---> aaaaaaaaaaaa'; exit 0;;
                esac
              done
              echo 'The command returned a non-zero code: 3'
              exit 3
            fi
            echo 'Successfully built'
            ;;
        esac
        exit 0
        """
            .formatted(failSteps));
    Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
    return script.toString();
  }

  private Ran run(String name, boolean failSteps) throws Exception {
    return run(name, false, null, failSteps);
  }

  private Ran run(String name, boolean privateRepository, String credentialRef, boolean failSteps)
      throws Exception {
    String unique = name + "-" + UUID.randomUUID();
    long projectId =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              Project p = new Project();
              p.name = unique;
              p.repositoryUrl = "https://example.invalid/" + unique + ".git";
              p.ownerSubject = "owner";
              p.privateRepository = privateRepository;
              p.credentialRef = credentialRef;
              p.persist();
              return p.id;
            });
    Path repo = mirrors.path(projectId);
    Files.createDirectories(repo);
    try (Git git = Git.init().setDirectory(repo.toFile()).setInitialBranch("main").call()) {
      Files.createDirectories(repo.resolve(".cisys/workflows"));
      Files.writeString(
          repo.resolve(Workflow.PATH),
          """
          name: main
          container: alpine:3.23
          jobs:
            - job: Test
              steps:
                - name: Test
                  run: echo ok
          """);
      git.add().addFilepattern(".").call();
      git.commit()
          .setMessage("workflow")
          .setAuthor("Test", "test@example.com")
          .setCommitter("Test", "test@example.com")
          .call();
    }
    long buildId =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              if (AllowedImage.findById("alpine:3.23") == null) {
                AllowedImage image = new AllowedImage();
                image.name = "alpine:3.23";
                image.persist();
              }
              Build b = new Build();
              b.projectId = projectId;
              b.repositoryUrl = "https://example.invalid/" + unique + ".git";
              b.number = Build.nextNumber(projectId);
              b.status = Build.Status.RUNNING;
              b.trigger = Build.Trigger.POLL;
              b.branch = "main";
              b.requestedBy = "test";
              b.requestedAt = Instant.now();
              b.startedAt = Instant.now();
              b.persist();
              return b.id;
            });
    runner.runtime = script(failSteps);
    runner.logMaxBytes = 1_000_000;
    try {
      Build build = QuarkusTransaction.requiringNew().call(() -> Build.findById(buildId));
      runner.execute(build);
    } finally {
      runner.runtime = "podman";
    }
    return new Ran(buildId, QuarkusTransaction.requiringNew().call(() -> logs.readAll(buildId)));
  }

  @Test
  void successfulExecutionIsPassedAndKeepsTheWorkflowFields() throws Exception {
    Ran ran = run("characterization-pass", false);
    Build build = ran.build();
    assertEquals(Build.Status.PASSED, build.status, ran.log());
    assertEquals(0, build.exitCode);
    assertEquals("main", build.branch);
    assertTrue(ran.log().contains("Workflow main on alpine:3.23"), ran.log());
    assertTrue(ran.log().contains("==> Dockerfile.prepare"), ran.log());
  }

  @Test
  void failingExecutionIsFailedWithItsExitCode() throws Exception {
    Ran ran = run("characterization-fail", true);
    Build build = ran.build();
    assertEquals(Build.Status.FAILED, build.status);
    assertEquals(3, build.exitCode);
    assertTrue(ran.log().contains("non-zero code: 3"), ran.log());
  }

  @Test
  void unresolvableCredentialFailsBeforeTheCheckoutDirectoryExists() throws Exception {
    Set<String> before = checkoutDirectories();
    Ran ran =
        run(
            "characterization-token",
            true,
            "CISYS_MISSING_" + UUID.randomUUID().toString().replace('-', '_'),
            false);
    Build build = ran.build();
    assertEquals(Build.Status.FAILED, build.status, ran.log());
    assertNull(build.exitCode);
    assertTrue(
        ran.log()
            .contains(
                "Build failed during checkout or container execution (IllegalStateException)"),
        ran.log());
    Set<String> leaked = checkoutDirectories();
    leaked.removeAll(before);
    assertTrue(leaked.isEmpty(), "temporary checkout directories leaked: " + leaked);
  }

  private static Set<String> checkoutDirectories() throws Exception {
    Path root = Path.of(System.getProperty("java.io.tmpdir"));
    try (Stream<Path> entries = Files.list(root)) {
      return new HashSet<>(
          entries
              .map(p -> p.getFileName().toString())
              .filter(n -> n.startsWith("cisys-"))
              .toList());
    }
  }
}
