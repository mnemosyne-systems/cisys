/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.quarkus.test.security.jwt.Claim;
import io.quarkus.test.security.jwt.JwtSecurity;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

@QuarkusTest
class ProjectSecretResourceTest {
  @Inject CredentialCipher cipher;

  private static Long project(String lead, ProjectMember.TeamRole role) {
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          Project p = new Project();
          String n = UUID.randomUUID().toString();
          p.name = "secrets-" + n;
          p.repositoryUrl = "https://github.com/org/secrets-" + n + ".git";
          p.ownerSubject = lead;
          p.persist();
          ProjectMember m = new ProjectMember();
          m.projectId = p.id;
          m.subject = lead;
          m.role = role;
          m.createdAt = Instant.now();
          m.persist();
          return p.id;
        });
  }

  private String stored(Long projectId, String name) {
    byte[] value =
        QuarkusTransaction.requiringNew()
            .call(() ->
                ProjectSecret.<ProjectSecret>find("projectId = ?1 and name = ?2", projectId, name)
                    .firstResult()
                    .value);
    return cipher.decrypt(value, ProjectSecret.context(projectId, name));
  }

  private static long count(Long projectId) {
    return QuarkusTransaction.requiringNew()
        .call(() -> ProjectSecret.count("projectId", projectId));
  }

  private static io.restassured.response.ValidatableResponse put(Long id, String secrets) {
    return given()
        .contentType(ContentType.JSON)
        .body("{\"secrets\":[" + secrets + "]}")
        .put("/api/projects/" + id + "/secrets")
        .then();
  }

  @Test
  @TestSecurity(user = "lead", roles = "lead")
  @JwtSecurity(claims = @Claim(key = "sub", value = "secret-lead-id"))
  void leadSetsKeepsAndRemovesWriteOnlySecrets() {
    Long id = project("secret-lead-id", ProjectMember.TeamRole.LEAD);
    String first = "npm-" + UUID.randomUUID();
    String response =
        put(id, "{\"name\":\"NPM_TOKEN\",\"value\":\"" + first + "\"}")
            .statusCode(200)
            .body("name", contains("NPM_TOKEN"))
            .extract()
            .asString();
    assertFalse(response.contains(first));
    assertEquals(first, stored(id, "NPM_TOKEN"));

    String other = "other-" + UUID.randomUUID();
    put(
            id,
            "{\"name\":\"NPM_TOKEN\",\"value\":null},{\"name\":\"OTHER\",\"value\":\""
                + other
                + "\"}")
        .statusCode(200)
        .body("name", contains("NPM_TOKEN", "OTHER"));
    assertEquals(first, stored(id, "NPM_TOKEN"));
    assertEquals(other, stored(id, "OTHER"));

    String listed =
        given().get("/api/projects/" + id + "/secrets").then().statusCode(200).extract().asString();
    assertTrue(listed.contains("OTHER"));
    assertFalse(listed.contains(other));

    put(id, "").statusCode(200).body("$", empty());
    assertEquals(0, count(id));
  }

  @Test
  @TestSecurity(user = "lead", roles = "lead")
  @JwtSecurity(claims = @Claim(key = "sub", value = "secret-lead-id"))
  void rejectsInvalidSecrets() {
    Long id = project("secret-lead-id", ProjectMember.TeamRole.LEAD);
    put(id, "{\"name\":\"1BAD\",\"value\":\"long-enough\"}").statusCode(400);
    put(id, "{\"name\":\"SHORT\",\"value\":\"abc\"}")
        .statusCode(400)
        .body("error", containsString("4 to"));
    put(id, "{\"name\":\"MISSING\",\"value\":null}")
        .statusCode(400)
        .body("error", containsString("needs a value"));
    put(id, "{\"name\":\"TWICE\",\"value\":\"value-1\"},{\"name\":\"TWICE\",\"value\":\"value-2\"}")
        .statusCode(400);
    assertEquals(0, count(id));
  }

  @Test
  @TestSecurity(user = "member", roles = "member")
  @JwtSecurity(claims = @Claim(key = "sub", value = "secret-member-id"))
  void memberCannotReadOrChangeSecrets() {
    Long id = project("secret-member-id", ProjectMember.TeamRole.MEMBER);
    given().get("/api/projects/" + id + "/secrets").then().statusCode(403);
    put(id, "{\"name\":\"NPM_TOKEN\",\"value\":\"member-value\"}").statusCode(403);
    assertEquals(0, count(id));
  }

  @Test
  @TestSecurity(user = "lead", roles = "lead")
  @JwtSecurity(claims = @Claim(key = "sub", value = "secret-lead-id"))
  void leadChangingTheRepositoryDeletesTheSecrets() {
    Long id = project("secret-lead-id", ProjectMember.TeamRole.LEAD);
    put(id, "{\"name\":\"NPM_TOKEN\",\"value\":\"lead-value\"}").statusCode(200);
    String name = QuarkusTransaction.requiringNew().call(() -> Project.<Project>findById(id).name);
    String url = "https://github.com/org/secrets-moved-" + UUID.randomUUID() + ".git";
    given()
        .contentType(ContentType.JSON)
        .body(
            "{\"name\":\""
                + name
                + "\",\"repositoryUrl\":\""
                + url
                + "\",\"privateRepository\":false}")
        .put("/api/projects/" + id)
        .then()
        .statusCode(200);
    assertEquals(0, count(id));
  }
}
