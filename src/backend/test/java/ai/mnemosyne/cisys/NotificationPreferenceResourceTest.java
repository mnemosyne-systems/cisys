/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.quarkus.test.security.jwt.Claim;
import io.quarkus.test.security.jwt.JwtSecurity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@QuarkusTest
class NotificationPreferenceResourceTest {
  private static final String PATH = "/api/profile/notifications";

  @BeforeEach
  @AfterEach
  void reset() {
    QuarkusTransaction.requiringNew().run(() -> NotificationPreference.deleteAll());
  }

  @Test
  void anonymousIs401() {
    given().get(PATH).then().statusCode(401);
    given()
        .contentType("application/json")
        .body("{\"myBuilds\":true,\"buildComments\":false,\"otherBuilds\":false}")
        .put(PATH)
        .then()
        .statusCode(401);
  }

  @Test
  @TestSecurity(user = "outsider", roles = "other")
  @JwtSecurity(claims = @Claim(key = "sub", value = "outsider-id"))
  void userWithoutCisysRoleIs403() {
    given().get(PATH).then().statusCode(403);
    given()
        .contentType("application/json")
        .body("{\"myBuilds\":true,\"buildComments\":false,\"otherBuilds\":false}")
        .put(PATH)
        .then()
        .statusCode(403);
  }

  @Test
  @TestSecurity(user = "member", roles = "member")
  @JwtSecurity(claims = @Claim(key = "sub", value = "member-a"))
  void defaultsToOffAndSavesAllThreeTogglesIndependently() {
    given()
        .get(PATH)
        .then()
        .statusCode(200)
        .body("myBuilds", equalTo(false))
        .body("buildComments", equalTo(false))
        .body("otherBuilds", equalTo(false))
        .body("emailConfigured", equalTo(true));

    given()
        .contentType("application/json")
        .body("{\"myBuilds\":true,\"buildComments\":false,\"otherBuilds\":false}")
        .put(PATH)
        .then()
        .statusCode(200)
        .body("myBuilds", equalTo(true))
        .body("buildComments", equalTo(false))
        .body("otherBuilds", equalTo(false))
        .body("emailConfigured", equalTo(true));

    given()
        .get(PATH)
        .then()
        .statusCode(200)
        .body("myBuilds", equalTo(true))
        .body("buildComments", equalTo(false))
        .body("otherBuilds", equalTo(false));

    given()
        .contentType("application/json")
        .body("{\"myBuilds\":false,\"buildComments\":true,\"otherBuilds\":false}")
        .put(PATH)
        .then()
        .statusCode(200)
        .body("myBuilds", equalTo(false))
        .body("buildComments", equalTo(true))
        .body("otherBuilds", equalTo(false));

    given()
        .contentType("application/json")
        .body("{\"myBuilds\":false,\"buildComments\":false,\"otherBuilds\":true}")
        .put(PATH)
        .then()
        .statusCode(200)
        .body("myBuilds", equalTo(false))
        .body("buildComments", equalTo(false))
        .body("otherBuilds", equalTo(true));

    given()
        .get(PATH)
        .then()
        .statusCode(200)
        .body("myBuilds", equalTo(false))
        .body("buildComments", equalTo(false))
        .body("otherBuilds", equalTo(true));
  }

  @Test
  @TestSecurity(user = "member", roles = "member")
  @JwtSecurity(claims = @Claim(key = "sub", value = "member-b"))
  void preferencesAreIsolatedPerSubject() {
    QuarkusTransaction.requiringNew()
        .run(() -> {
          NotificationPreference pref = new NotificationPreference();
          pref.subject = "member-a";
          pref.channel = EmailNotificationChannel.ID;
          pref.myBuilds = true;
          pref.buildComments = true;
          pref.otherBuilds = true;
          pref.persist();
        });
    given()
        .get(PATH)
        .then()
        .statusCode(200)
        .body("myBuilds", equalTo(false))
        .body("buildComments", equalTo(false))
        .body("otherBuilds", equalTo(false));
  }

  @Test
  @TestSecurity(user = "member", roles = "member")
  @JwtSecurity(claims = @Claim(key = "sub", value = "member-a"))
  void missingBodyOrFieldIs400() {
    given()
        .contentType("application/json")
        .body("{}")
        .put(PATH)
        .then()
        .statusCode(400)
        .body("error", notNullValue());
    given()
        .contentType("application/json")
        .body("{\"myBuilds\":true}")
        .put(PATH)
        .then()
        .statusCode(400)
        .body("error", notNullValue());
    given()
        .contentType("application/json")
        .body("{\"buildComments\":true}")
        .put(PATH)
        .then()
        .statusCode(400)
        .body("error", notNullValue());
    given()
        .contentType("application/json")
        .body("{\"myBuilds\":true,\"buildComments\":false}")
        .put(PATH)
        .then()
        .statusCode(400)
        .body("error", notNullValue());
    given()
        .contentType("application/json")
        .body("{\"otherBuilds\":true}")
        .put(PATH)
        .then()
        .statusCode(400)
        .body("error", notNullValue());
    given().contentType("application/json").put(PATH).then().statusCode(400);
  }
}
