/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THIS PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * Writes the master key file named by {@code cisys.master-key-file} in the test properties, with
 * the modes the cipher requires, before any Quarkus test starts. A Git checkout cannot keep mode
 * 0600, so the file is created here rather than committed.
 */
@QuarkusTestResource(TestMasterKey.class)
public class TestMasterKey implements QuarkusTestResourceLifecycleManager {
  static final Path FILE = Path.of("target", "test-master-key", "master.key");

  @Override
  public Map<String, String> start() {
    try {
      if (Files.notExists(FILE)) {
        MasterKey.create(FILE, "cisys-test-master-key");
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return Map.of();
  }

  @Override
  public void stop() {}
}
