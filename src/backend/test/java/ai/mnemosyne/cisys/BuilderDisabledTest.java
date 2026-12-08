/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THIS FILE CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static io.restassured.RestAssured.given;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The builder API is off by default; the whole prefix answers 404. */
@QuarkusTest
@TestProfile(BuilderDisabledTest.Disabled.class)
class BuilderDisabledTest {
  public static class Disabled implements QuarkusTestProfile {
    @Override
    public Map<String, String> getConfigOverrides() {
      return Map.of("cisys.builders.enabled", "false");
    }
  }

  @Test
  void builderEndpointsAreHidden() {
    given()
        .contentType("application/json")
        .body(Map.of("token", "anything"))
        .post("/api/builder/enrol")
        .then()
        .statusCode(404);
    given()
        .contentType("application/json")
        .body(Map.of("sessionId", "anything", "slots", 1))
        .post("/api/builder/claim")
        .then()
        .statusCode(404);
    given().get("/api/builder/builds/1/source").then().statusCode(404);
  }
}
