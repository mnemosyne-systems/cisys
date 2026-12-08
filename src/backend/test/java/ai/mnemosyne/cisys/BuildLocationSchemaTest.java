/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import java.lang.reflect.Field;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.eclipse.microprofile.config.ConfigProvider;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

/**
 * Phase 2 schema: the additive build/project columns that let a build carry a location and, later,
 * a remote owner. The tests read the database directly so they fail before the migration exists.
 */
@QuarkusTest
class BuildLocationSchemaTest {

  @org.junit.jupiter.api.AfterEach
  void cleanSyntheticData() {
    update("delete from build where requestedby = 'location-schema'");
    update("delete from project where ownersubject = 'location-schema-owner'");
  }

  private static Set<String> columns(String table) {
    @SuppressWarnings("unchecked")
    Set<String> names =
        new java.util.HashSet<>(
            Build.getEntityManager()
                .createNativeQuery(
                    "select column_name from information_schema.columns"
                        + " where table_schema = current_schema() and table_name = ?1")
                .setParameter(1, table)
                .getResultList());
    Set<String> lower = new java.util.HashSet<>();
    for (Object name : names) {
      lower.add(String.valueOf(name).toLowerCase(Locale.ROOT));
    }
    return lower;
  }

  private static String dataType(String table, String column) {
    return String.valueOf(
        Build.getEntityManager()
            .createNativeQuery(
                "select data_type from information_schema.columns"
                    + " where table_schema = current_schema() and table_name = ?1"
                    + " and column_name = ?2")
            .setParameter(1, table)
            .setParameter(2, column)
            .getSingleResult());
  }

  private static void update(String sql, Object... params) {
    QuarkusTransaction.requiringNew()
        .run(() -> {
          var query = Build.getEntityManager().createNativeQuery(sql);
          for (int i = 0; i < params.length; i++) {
            query.setParameter(i + 1, params[i]);
          }
          query.executeUpdate();
        });
  }

  private static Long insertProject() {
    String name = "location-schema-" + UUID.randomUUID();
    return ((Number)
            Build.getEntityManager()
                .createNativeQuery(
                    "insert into project"
                        + " (id, name, ownersubject, privaterepository, repositoryurl)"
                        + " values (nextval('project_seq'), ?1, 'location-schema-owner', false, ?2)"
                        + " returning id")
                .setParameter(1, name)
                .setParameter(2, "https://github.com/octocat/" + name + ".git")
                .getSingleResult())
        .longValue();
  }

  @Test
  void phaseTwoColumnsExistWithExpectedTypes() {
    Set<String> build = columns("build");
    for (String column :
        new String[] {
          "location",
          "ownerid",
          "ownersession",
          "executionackedat",
          "leaseexpiresat",
          "deadlineat",
          "failurereason",
          "logincomplete"
        }) {
      assertTrue(build.contains(column), "build." + column + " is missing");
    }
    assertTrue(columns("project").contains("buildlocation"), "project.buildlocation is missing");

    assertEquals("bigint", dataType("build", "ownerid"));
    assertEquals("character varying", dataType("build", "ownersession"));
    assertEquals("timestamp with time zone", dataType("build", "executionackedat"));
    assertEquals("timestamp with time zone", dataType("build", "leaseexpiresat"));
    assertEquals("timestamp with time zone", dataType("build", "deadlineat"));
    assertEquals("boolean", dataType("build", "logincomplete"));
  }

  @Test
  void databaseDefaultsAreLocalAndLogComplete() {
    Long project = insertProject();
    assertEquals("LOCAL", scalarString("select buildlocation from project where id = ?1", project));

    Long build =
        ((Number)
                Build.getEntityManager()
                    .createNativeQuery(
                        "insert into build"
                            + " (id, projectid, requestedby, status, number, trigger)"
                            + " values (nextval('build_seq'), ?1, 'location-schema', 'QUEUED', 1,"
                            + " 'MANUAL') returning id")
                    .setParameter(1, project)
                    .getSingleResult())
            .longValue();
    assertEquals("LOCAL", scalarString("select location from build where id = ?1", build));
    assertEquals(
        Boolean.FALSE, scalarBoolean("select logincomplete from build where id = ?1", build));
  }

  @Test
  void entitiesExposeLocationFields() throws Exception {
    // Hibernate's enhancer narrows entity fields to protected for dirty tracking, so use declared.
    Field buildLocation = Build.class.getDeclaredField("location");
    buildLocation.setAccessible(true);
    assertTrue(buildLocation.getType().isEnum(), "Build.location must be an enum");
    Object local = null;
    for (Object constant : buildLocation.getType().getEnumConstants()) {
      if ("LOCAL".equals(((Enum<?>) constant).name())) {
        local = constant;
      }
    }
    assertNotNull(local, "Build.Location.LOCAL must exist");
    assertEquals(local, buildLocation.get(new Build()), "a new build starts LOCAL");

    Field projectLocation = Project.class.getDeclaredField("buildLocation");
    projectLocation.setAccessible(true);
    assertTrue(projectLocation.getType().isEnum(), "Project.buildLocation must be an enum");
    assertEquals(local, projectLocation.get(new Project()), "a new project builds LOCAL");
  }

  @Test
  void repeatableMigrationAppliesToAFreshSchema() {
    String schema = "fresh_" + UUID.randomUUID().toString().replace('-', '_');
    var config = ConfigProvider.getConfig();
    String url = config.getValue("quarkus.datasource.jdbc.url", String.class);
    String user = config.getValue("quarkus.datasource.username", String.class);
    String password =
        config.getOptionalValue("quarkus.datasource.password", String.class).orElse("");
    try {
      Flyway.configure()
          .dataSource(url, user, password)
          .schemas(schema)
          .defaultSchema(schema)
          .locations("classpath:db/migration")
          .load()
          .migrate();
      for (String column : new String[] {"location", "requestedat", "ownerid", "ownersession"}) {
        Number present =
            (Number)
                Build.getEntityManager()
                    .createNativeQuery(
                        "select count(*) from information_schema.columns"
                            + " where table_schema = ?1 and table_name = 'build'"
                            + " and column_name = ?2")
                    .setParameter(1, schema)
                    .setParameter(2, column)
                    .getSingleResult();
        assertEquals(1L, present.longValue(), "fresh build." + column);
      }
      assertEquals(
          1L, constraintCount(schema, "build", "build_location_check"), "fresh location check");
      assertEquals(
          1L,
          constraintCount(schema, "project", "project_buildlocation_check"),
          "fresh project location check");
    } finally {
      update("drop schema if exists " + schema + " cascade");
    }
  }

  private static long constraintCount(String schema, String table, String name) {
    return ((Number)
            Build.getEntityManager()
                .createNativeQuery(
                    "select count(*) from pg_constraint c"
                        + " join pg_class t on t.oid = c.conrelid"
                        + " join pg_namespace n on n.oid = t.relnamespace"
                        + " where n.nspname = ?1 and t.relname = ?2 and c.conname = ?3")
                .setParameter(1, schema)
                .setParameter(2, table)
                .setParameter(3, name)
                .getSingleResult())
        .longValue();
  }

  private static String scalarString(String sql, Object param) {
    return String.valueOf(
        Build.getEntityManager().createNativeQuery(sql).setParameter(1, param).getSingleResult());
  }

  private static Boolean scalarBoolean(String sql, Object param) {
    return (Boolean)
        Build.getEntityManager().createNativeQuery(sql).setParameter(1, param).getSingleResult();
  }
}
