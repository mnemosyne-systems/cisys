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

import io.quarkus.test.junit.QuarkusTest;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Phase 3 builder registry schema: the builder, enrolment, and display-name columns. */
@QuarkusTest
class BuilderSchemaTest {

  private static Set<String> columns(String table) {
    @SuppressWarnings("unchecked")
    Set<String> names =
        new HashSet<>(
            Build.getEntityManager()
                .createNativeQuery(
                    "select column_name from information_schema.columns"
                        + " where table_schema = current_schema() and table_name = ?1")
                .setParameter(1, table)
                .getResultList());
    Set<String> lower = new HashSet<>();
    for (Object name : names) {
      lower.add(String.valueOf(name).toLowerCase(Locale.ROOT));
    }
    return lower;
  }

  @Test
  void builderTablesExist() {
    assertTrue(
        columns("builder")
            .containsAll(
                Set.of(
                    "id",
                    "name",
                    "status",
                    "credentialhash",
                    "version",
                    "slots",
                    "lastseenat",
                    "createdat",
                    "revokedat",
                    "activesession",
                    "sessionheartbeatat")),
        "builder columns: " + columns("builder"));
    assertTrue(
        columns("builderenrolment")
            .containsAll(
                Set.of("id", "builderid", "tokenhash", "expiresat", "usedat", "createdat")),
        "builderenrolment columns: " + columns("builderenrolment"));
    assertTrue(
        columns("build").contains("builderdisplayname"), "build.builderdisplayname is missing");
  }

  @Test
  void builderNamesAndCredentialHashesAreUnique() {
    assertEquals(
        1L,
        count(
            "select count(*) from pg_indexes where schemaname = current_schema()"
                + " and tablename = 'builder' and indexdef like '%UNIQUE%name%'"),
        "builder.name must be unique");
    assertEquals(
        1L,
        count(
            "select count(*) from pg_indexes where schemaname = current_schema()"
                + " and tablename = 'builder' and indexdef like '%credentialhash%'"),
        "builder.credentialhash must be indexed");
  }

  private static long count(String sql) {
    return ((Number) Build.getEntityManager().createNativeQuery(sql).getSingleResult()).longValue();
  }
}
