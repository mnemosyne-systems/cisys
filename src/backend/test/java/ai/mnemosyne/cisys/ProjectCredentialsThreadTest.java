/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THIS PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.arc.Arc;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Resolves a team token with the real bean and database on a thread like the build executor's,
 * which has neither a transaction nor a request context.
 */
@QuarkusTest
class ProjectCredentialsThreadTest {
  @Inject ProjectCredentials credentials;
  @Inject CredentialCipher cipher;

  private Long teamId;
  private Long projectId;
  private String token;

  @BeforeEach
  void privateProjectWithATeamToken() {
    token = "team-token-" + UUID.randomUUID();
    teamId =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              Team team = new Team();
              team.name = "thread-team-" + UUID.randomUUID();
              team.ownerSubject = "lead-id";
              team.createdAt = Instant.now();
              team.persistAndFlush();
              team.tokenSecret = cipher.encrypt(token, team.id);
              return team.id;
            });
    projectId =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              Project project = new Project();
              String n = UUID.randomUUID().toString();
              project.name = "thread-" + n;
              project.repositoryUrl = "https://github.com/octocat/thread-" + n + ".git";
              project.ownerSubject = "lead-id";
              project.privateRepository = true;
              project.teamId = teamId;
              project.persist();
              return project.id;
            });
  }

  @AfterEach
  void deleteRows() {
    QuarkusTransaction.requiringNew()
        .run(() -> {
          Project.deleteById(projectId);
          Team.deleteById(teamId);
        });
  }

  @Test
  void theProjectTokenResolvesOnABuildThread() throws Exception {
    Project project = detachedProject();
    try (SecretValue resolved = onPlainThread(() -> credentials.token(project))) {
      assertTrue(resolved != null && resolved.contentEquals(token));
    }
  }

  @Test
  void aQueuedTeamReferenceResolvesOnABuildThread() throws Exception {
    Project project = detachedProject();
    String reference = ProjectCredentials.storedSecret(teamId);
    try (SecretValue resolved =
        onPlainThread(() -> credentials.token(project, reference, project.repositoryUrl))) {
      assertTrue(resolved != null && resolved.contentEquals(token));
    }
  }

  /** Loads the project the way BuildRunner does: in its own transaction, used after it ends. */
  private Project detachedProject() {
    return QuarkusTransaction.requiringNew().call(() -> Project.<Project>findById(projectId));
  }

  /**
   * Runs the task on a new thread. The test thread can have an active request context, which would
   * hide a lookup that needs one.
   */
  private static <T> T onPlainThread(Callable<T> task) throws Exception {
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      return executor
          .submit(() -> {
            assertFalse(QuarkusTransaction.isActive(), "no transaction on the build thread");
            assertFalse(
                Arc.container().requestContext().isActive(),
                "no request context on the build thread");
            return task.call();
          })
          .get(30, TimeUnit.SECONDS);
    } catch (ExecutionException e) {
      if (e.getCause() instanceof Exception cause) {
        throw cause;
      }
      if (e.getCause() instanceof Error error) {
        throw error;
      }
      throw e;
    } finally {
      executor.shutdownNow();
    }
  }
}
