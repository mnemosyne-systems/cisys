/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THIS FILE CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ArtifactBodyCapTest {
  @Test
  void theCapTracksTheEffectiveLocalLimit() {
    assertEquals(2L * 1024 * 1024, BuilderAuthFilter.artifactBodyCap(1));
    assertEquals(101L * 1024 * 1024, BuilderAuthFilter.artifactBodyCap(100));
    assertEquals(151L * 1024 * 1024, BuilderAuthFilter.artifactBodyCap(150));
    assertEquals(1024L * 1024, BuilderAuthFilter.artifactBodyCap(0));
    assertTrue(
        BuilderAuthFilter.artifactBodyCap(150) > 120L * 1024 * 1024,
        "a larger local limit must allow a body the old 100 MiB default rejected");
  }
}
