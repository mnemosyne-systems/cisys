/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THIS PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import com.sun.security.auth.module.UnixSystem;
import java.io.Console;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.function.Supplier;

/**
 * The {@code cisys-admin} command. It runs without the application, so it needs no database or
 * configuration. {@code master-key} writes the master key file; the key comes from {@code -g}, the
 * {@code CISYS_MASTER_KEY} environment variable or a prompt.
 */
public final class CisysAdmin {
  static final String KEY_ENV = "CISYS_MASTER_KEY";
  static final String FILE_ENV = "CISYS_MASTER_KEY_FILE";
  static final String USAGE = "Usage: cisys-admin master-key [-g | --generate]";

  private CisysAdmin() {}

  /** Runs a command and exits with its status. */
  public static void main(String[] args) {
    Console console = System.console();
    Supplier<char[]> prompt = console == null ? null : () -> console.readPassword("Master key: ");
    System.exit(run(args, System.getenv(), isRoot(), prompt, System.out, System.err));
  }

  static int run(
      String[] args,
      Map<String, String> env,
      boolean root,
      Supplier<char[]> prompt,
      PrintStream out,
      PrintStream err) {
    if (root) {
      err.println("cisys-admin: Using the root account is not allowed");
      return 1;
    }
    boolean generate = args.length == 2 && ("-g".equals(args[1]) || "--generate".equals(args[1]));
    if (args.length == 0 || !"master-key".equals(args[0]) || (args.length > 1 && !generate)) {
      err.println(USAGE);
      return 2;
    }
    String key;
    if (generate) {
      key = MasterKey.generate();
    } else if (!blank(env.get(KEY_ENV))) {
      key = env.get(KEY_ENV);
    } else if (prompt != null) {
      char[] typed = prompt.get();
      if (typed == null) {
        return 1;
      }
      key = new String(typed);
      Arrays.fill(typed, '\0');
    } else {
      err.println("cisys-admin: no master key: use -g or set " + KEY_ENV);
      return 1;
    }
    Path file = blank(env.get(FILE_ENV)) ? MasterKey.defaultPath() : Path.of(env.get(FILE_ENV));
    try {
      MasterKey.create(file, key);
    } catch (IllegalArgumentException e) {
      err.println("cisys-admin: invalid master key: " + e.getMessage());
      return 1;
    } catch (FileAlreadyExistsException e) {
      err.println("cisys-admin: " + file + " already exists");
      return 1;
    } catch (MasterKey.MasterKeyException e) {
      err.println("cisys-admin: " + e.getMessage());
      return 1;
    } catch (IOException e) {
      err.println("cisys-admin: " + file + " cannot be written");
      return 1;
    }
    out.println("Created " + file);
    return 0;
  }

  private static boolean blank(String value) {
    return value == null || value.isBlank();
  }

  private static boolean isRoot() {
    try {
      return new UnixSystem().getUid() == 0;
    } catch (LinkageError e) {
      return false;
    }
  }
}
