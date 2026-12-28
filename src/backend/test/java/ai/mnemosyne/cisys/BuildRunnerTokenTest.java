/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BuildRunnerTokenTest {
  @TempDir Path tempDir;

  private static BuildRunner runnerWithPublicHost() {
    BuildRunner runner = new BuildRunner();
    runner.repositoryUrls =
        new RepositoryUrlValidator(
            host -> new java.net.InetAddress[] {java.net.InetAddress.getByName("140.82.112.3")},
            "github.com",
            Optional.of("443"),
            Optional.empty(),
            Optional.empty());
    return runner;
  }

  private Path createBareMirror(String name) throws Exception {
    Path work = tempDir.resolve(name + "-work");
    Path bare = tempDir.resolve(name + "-bare.git");
    try (Git git = Git.init().setInitialBranch("main").setDirectory(work.toFile()).call()) {
      Files.writeString(work.resolve("README.md"), "hello");
      git.add().addFilepattern("README.md").call();
      git.commit().setMessage("init").setAuthor("t", "t@example.com").call();
    }
    try (Git ignored =
        Git.cloneRepository()
            .setURI(work.toUri().toString())
            .setDirectory(bare.toFile())
            .setBare(true)
            .call()) {
      return bare;
    }
  }

  @Test
  void supplierIsNotInvokedWhenLocalMirrorExists() throws Exception {
    BuildRunner runner = runnerWithPublicHost();
    Path mirror = createBareMirror("mirror");
    Path workspace = tempDir.resolve("ws-mirror");
    AtomicInteger calls = new AtomicInteger();

    String rev =
        runner.prepareWorkspace(
            workspace,
            "https://github.com/org/private-repo.git",
            "main",
            () -> {
              calls.incrementAndGet();
              return SecretValue.of("ghp_should_not_be_resolved");
            },
            null,
            mirror,
            10,
            100,
            () -> false,
            false,
            null);

    assertEquals(40, rev.length());
    assertEquals(0, calls.get(), "local mirror checkout must not resolve token supplier");
  }

  @Test
  void supplierIsInvokedOnceAndClosedOnRemoteCloneAttempt() throws Exception {
    BuildRunner runner = runnerWithPublicHost();
    // Use an unreachable local port only if allowed; here we validate that the supplier is called
    // once and closed before/on Checkout failure (unknown host / blocked or unreachable).
    BuildRunner failingRunner = new BuildRunner();
    failingRunner.repositoryUrls =
        new RepositoryUrlValidator(
            host -> {
              throw new java.net.UnknownHostException(host);
            },
            "github.com",
            Optional.of("443"),
            Optional.empty(),
            Optional.empty());

    // First verify validation happens before tokenSupplier when host is unresolvable:
    AtomicInteger beforeValidation = new AtomicInteger();
    assertThrows(
        IllegalArgumentException.class,
        () ->
            failingRunner.prepareWorkspace(
                tempDir.resolve("ws-invalid"),
                "https://github.com/org/repo.git",
                "main",
                () -> {
                  beforeValidation.incrementAndGet();
                  return SecretValue.of("ghp_unused");
                },
                null,
                null,
                10,
                100,
                () -> false,
                false,
                null));
    assertEquals(0, beforeValidation.get());

    // Now allow validation to pass and fail during Checkout.fetch (invalid revision throws
    // IllegalArgumentException before touching the network, after tokenSupplier.get() & masking).
    AtomicInteger remoteCalls = new AtomicInteger();
    AtomicReference<SecretValue> resolvedRef = new AtomicReference<>();
    assertThrows(
        IllegalArgumentException.class,
        () ->
            runner.prepareWorkspace(
                tempDir.resolve("ws-remote"),
                "https://github.com/org/repo.git",
                "main",
                () -> {
                  remoteCalls.incrementAndGet();
                  SecretValue s = SecretValue.of("ghp_remote_secret_12345");
                  resolvedRef.set(s);
                  return s;
                },
                "not-a-sha",
                null,
                10,
                100,
                () -> false,
                false,
                null));
    assertEquals(1, remoteCalls.get(), "remote clone path must resolve token supplier once");
    assertFalse(
        resolvedRef.get().contentEquals("ghp_remote_secret_12345"),
        "SecretValue must be closed and zeroed after prepareWorkspace");
  }

  @Test
  void buildLogsMasksSecretValueWithoutOverwritingExistingMasks() {
    String gitToken = "ghp_git_token_secret_999";
    String workflowSecret = "npm_workflow_secret_888";
    byte[][] masks = new byte[0][];

    // Exercise BuildLogs.Writer masking logic directly via BuildLogs.masked + Writer-like flow:
    try (SecretValue secret = SecretValue.of(gitToken)) {
      byte[] raw = secret.utf8Bytes();
      masks = new byte[][] {raw, workflowSecret.getBytes(StandardCharsets.UTF_8)};
      byte[] out =
          BuildLogs.masked(
              ("Cloning with " + gitToken + " and publishing with " + workflowSecret)
                  .getBytes(StandardCharsets.UTF_8),
              masks);
      String text = new String(out, StandardCharsets.UTF_8);
      assertFalse(text.contains(gitToken));
      assertFalse(text.contains(workflowSecret));
      assertTrue(text.contains("***"));
    }
    String sanitized =
        SafeExceptions.format(
            "Build failed",
            new IllegalArgumentException(
                "https://x-access-token:"
                    + gitToken
                    + "@github.com/org/repo.git?token="
                    + gitToken
                    + " denied (Bearer "
                    + gitToken
                    + ")"));
    assertEquals(
        "Build failed (IllegalArgumentException: https://github.com/org/repo.git denied (Bearer ***))",
        sanitized);
    assertFalse(sanitized.contains(gitToken));
    assertEquals(List.of("a").size(), 1);
  }
}
