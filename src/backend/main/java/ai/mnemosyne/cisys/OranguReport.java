/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import jakarta.enterprise.context.ApplicationScoped;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * The {@code orangu} report: runs {@code orangu -c "<config>" -p "<prompt>"} headless in the
 * checkout and keeps what it prints, such as the markdown of a {@code /auto_review}. The path to
 * orangu is the admin's {@code path} variable under Settings &gt; Reports; without it {@code
 * orangu} is looked up on the PATH of cisys. The configuration is the admin's {@code config}
 * variable, or the cisys user's {@code ~/.orangu/orangu.conf}; the checkout's own {@code
 * orangu.conf} is never used.
 */
@ApplicationScoped
public class OranguReport extends ExecuteReport {
  private final Path home;

  public OranguReport() {
    this(Path.of(System.getProperty("user.home")));
  }

  OranguReport(Path home) {
    this.home = home;
  }

  @Override
  public String type() {
    return "orangu";
  }

  @Override
  protected List<String> command(Context context) {
    String prompt = context.options().get("prompt");
    if (prompt == null || prompt.isBlank()) {
      throw new IllegalArgumentException("the orangu report needs a prompt");
    }
    String path = context.variables().get("path");
    Path config = config(context.variables().get("config"), context.checkout());
    return List.of(
        path == null || path.isBlank() ? "orangu" : path, "-c", config.toString(), "-p", prompt);
  }

  /** The admin's config path, or the cisys user's default; it must be outside the checkout. */
  private Path config(String configured, Path checkout) {
    Path config;
    if (configured == null || configured.isBlank()) {
      config = home.resolve(".orangu").resolve("orangu.conf");
      if (!Files.isRegularFile(config)) {
        throw new IllegalArgumentException(
            "the orangu report needs a config: set the config variable under Settings > Reports,"
                + " or create "
                + config);
      }
    } else {
      config = Path.of(configured.strip());
    }
    if (!config.isAbsolute()) {
      throw new IllegalArgumentException(
          "the orangu report's config path must be absolute: " + config);
    }
    Path real;
    try {
      real = config.toRealPath();
    } catch (IOException e) {
      throw new IllegalArgumentException("the orangu report's config does not exist: " + config, e);
    }
    if (!Files.isRegularFile(real) || !Files.isReadable(real)) {
      throw new IllegalArgumentException(
          "the orangu report's config is not a readable file: " + config);
    }
    Path root;
    try {
      root = checkout.toRealPath();
    } catch (IOException e) {
      throw new IllegalArgumentException("the orangu report's checkout does not exist", e);
    }
    if (real.startsWith(root)) {
      throw new IllegalArgumentException(
          "the orangu report's config must not be inside the build checkout: " + config);
    }
    return real;
  }
}
