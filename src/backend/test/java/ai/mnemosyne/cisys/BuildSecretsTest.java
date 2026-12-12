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
import java.util.Set;
import org.junit.jupiter.api.Test;

class BuildSecretsTest {
  static final String WORKFLOW =
      """
      name: publish

      container: alpine:3.23

      environment:
        - name: NPM_TOKEN
          secret: NPM_TOKEN

      jobs:
        - job: Publish
          steps:
            - name: Publish
              environment:
                - name: OTHER
                  secret: OTHER_TOKEN
              run: npm publish
      """;

  static final String BASE = "0".repeat(64);

  @Test
  void workflowListsItsSecrets() {
    assertEquals(Set.of("NPM_TOKEN", "OTHER_TOKEN"), Workflow.parse(WORKFLOW).secrets());
  }

  @Test
  void stepsReadSecretsFromMounts() {
    Workflow w = Workflow.parse(WORKFLOW);
    String file = w.containerfile(BASE, false, null, w.secrets());
    String mount = "--mount=type=secret,id=NPM_TOKEN,uid=65534,gid=65534,mode=0400 ";
    assertTrue(file.contains("export NPM_TOKEN=\"$(cat /run/secrets/NPM_TOKEN 2>/dev/null)\""));
    assertTrue(file.contains(mount));
    assertFalse(w.containerfile(BASE, false, null).contains("--mount"));
  }

  @Test
  void valueAndSecretAreExclusive() {
    String both = WORKFLOW.replace("secret: NPM_TOKEN", "secret: NPM_TOKEN\n    value: plain");
    assertThrows(Workflow.InvalidWorkflowException.class, () -> Workflow.parse(both));
  }

  @Test
  void masksValuesAndTheirLines() {
    byte[][] masks = {
      "two\nlines".getBytes(StandardCharsets.UTF_8),
      "lines".getBytes(StandardCharsets.UTF_8),
      "token".getBytes(StandardCharsets.UTF_8)
    };
    byte[] log = "a token, two\nlines and lines; tok".getBytes(StandardCharsets.UTF_8);
    byte[] out = BuildLogs.masked(log, masks);
    assertEquals("a ***, *** and ***; tok", new String(out, StandardCharsets.UTF_8));
  }

  @Test
  void findsAValueCutOffAtTheEnd() {
    byte[][] masks = {"SUPERSECRETVALUE".getBytes(StandardCharsets.UTF_8)};
    byte[] cut = "output SUPERSECRETVALU".getBytes(StandardCharsets.UTF_8);
    assertEquals(15, BuildLogs.cutOff(cut, masks));
    assertEquals(1, BuildLogs.cutOff("output S".getBytes(StandardCharsets.UTF_8), masks));
    assertEquals(0, BuildLogs.cutOff("output\n".getBytes(StandardCharsets.UTF_8), masks));
  }
}
