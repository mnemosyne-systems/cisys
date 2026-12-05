/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THIS PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CisysAdminTest {
  @TempDir Path home;

  private final ByteArrayOutputStream out = new ByteArrayOutputStream();
  private final ByteArrayOutputStream err = new ByteArrayOutputStream();

  private Path file() {
    return home.resolve(".cisys").resolve("master.key");
  }

  private int run(Map<String, String> env, boolean root, Supplier<char[]> prompt, String... args) {
    return CisysAdmin.run(
        args,
        env,
        root,
        prompt,
        new PrintStream(out, true, StandardCharsets.UTF_8),
        new PrintStream(err, true, StandardCharsets.UTF_8));
  }

  private Map<String, String> env() {
    return Map.of(CisysAdmin.FILE_ENV, file().toString());
  }

  private String storedKey() throws IOException {
    String line = Files.readAllLines(file()).get(0);
    return new String(Base64.getDecoder().decode(line), StandardCharsets.UTF_8);
  }

  @Test
  void generatesAKey() throws IOException {
    assertEquals(0, run(env(), false, null, "master-key", "-g"));
    assertTrue(out.toString().contains(file().toString()));
    assertEquals(MasterKey.GENERATED_CHARS, storedKey().length());
    assertFalse(out.toString().contains(storedKey()), "the key is never printed");
  }

  @Test
  void takesTheKeyFromTheEnvironment() throws IOException {
    Map<String, String> env =
        Map.of(CisysAdmin.FILE_ENV, file().toString(), CisysAdmin.KEY_ENV, "from-the-environment");
    assertEquals(0, run(env, false, null, "master-key"));
    assertEquals("from-the-environment", storedKey());
  }

  @Test
  void promptsForTheKey() throws IOException {
    assertEquals(0, run(env(), false, "typed-at-the-prompt"::toCharArray, "master-key"));
    assertEquals("typed-at-the-prompt", storedKey());
  }

  @Test
  void refusesRoot() {
    assertEquals(1, run(env(), true, null, "master-key", "-g"));
    assertTrue(err.toString().contains("root"));
    assertFalse(Files.exists(file()));
  }

  @Test
  void refusesToOverwriteAKey() throws IOException {
    assertEquals(0, run(env(), false, null, "master-key", "-g"));
    String first = storedKey();
    assertEquals(1, run(env(), false, null, "master-key", "--generate"));
    assertTrue(err.toString().contains("already exists"));
    assertEquals(first, storedKey());
  }

  @Test
  void rejectsAShortKey() {
    Map<String, String> env =
        Map.of(CisysAdmin.FILE_ENV, file().toString(), CisysAdmin.KEY_ENV, "short");
    assertEquals(1, run(env, false, null, "master-key"));
    assertTrue(err.toString().contains("at least"));
    assertFalse(Files.exists(file()));
  }

  @Test
  void needsAKeySource() {
    assertEquals(1, run(env(), false, null, "master-key"));
    assertFalse(Files.exists(file()));
  }

  @Test
  void printsUsageForUnknownArguments() {
    assertEquals(2, run(env(), false, null));
    assertEquals(2, run(env(), false, null, "rotate"));
    assertEquals(2, run(env(), false, null, "master-key", "-x"));
    assertTrue(err.toString().contains(CisysAdmin.USAGE));
    assertFalse(Files.exists(file()));
  }
}
