package com.ekyc.api.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ekyc.api.common.FlywayFactory;
import com.ekyc.api.common.SchemaDataSourceConfig;
import com.ekyc.api.common.SchemaDataSourceProperties;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * Proves the branch-on-invitation migration SURVIVES a deployment that already has
 * pending maker and checker invitations.
 *
 * <p><strong>WHY THIS IS A SEPARATE SUITE, AND NOT A CASE IN {@code AuthMigrationsIT}.</strong>
 * {@code AuthMigrationsIT} migrates in {@code @BeforeAll}, before any test can write a row.
 * The defect this suite exists to catch is a migration that is APPLIED TO A DATABASE THAT
 * ALREADY HAS DATA — so the data has to exist BEFORE the migration runs. A test that
 * migrates first and seeds afterwards cannot see the failure at all, because the
 * constraint is already in place and the seeded row is simply refused.
 *
 * <p><strong>THE FAILURE, MEASURED.</strong> The first version of
 * {@code auth/V12__add_branch_to_user_invitations.sql} added the CHECK constraint without
 * a backfill. Against the live database on 2026-12-13 it failed outright:
 *
 * <pre>
 * ERROR: check constraint "user_invitations_branch_role_check" of
 *        relation "user_invitations" is violated by some row
 * </pre>
 *
 * with eight pending MAKER and CHECKER invitations already in the table. The migration
 * could not be applied to a database that had hired a maker before this migration — and
 * every such database has one.
 *
 * <p><strong>SO THIS SUITE APPLIES THE MIGRATION TO A DATABASE THAT ALREADY HAS THE ROWS.</strong>
 * The rows are written as they would have been written BEFORE the branch rule existed —
 * a MAKER and a CHECKER with no branch, and an accepted MAKER with no branch — and then
 * the migration is applied. It has to succeed.
 */
@Testcontainers
class AuthBranchInvitationMigrationIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static final UUID TENANT = UUID.fromString("aaaaaaaa-0000-0000-0000-00000000000a");

    @BeforeAll
    static void migrateOverLegacyData() throws SQLException {
        // THE ORDER MATTERS, AND IT IS THE POINT OF THIS SUITE.
        //
        // Step 1: migrate the auth schema UP TO BUT NOT INCLUDING V12. Flyway's `target`
        // is what makes this possible — V11 is the last version before the branch rule,
        // and the schema at that version is the schema a DEPLOYED DATABASE HAS TODAY.
        //
        // Step 2: write the legacy rows — a pending MAKER, a pending CHECKER, an ACCEPTED
        // MAKER, and a pending TENANT_ADMIN — exactly as the pre-branch code wrote them.
        //
        // Step 3: apply V12. It has to succeed on that database.
        SchemaDataSourceProperties properties = new SchemaDataSourceProperties();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setOwnerUsername(POSTGRES.getUsername());
        properties.setOwnerPassword(POSTGRES.getPassword());
        properties.setOwnerUsernames(Map.of("auth", POSTGRES.getUsername()));
        properties.setOwnerPasswords(Map.of("auth", POSTGRES.getPassword()));

        Map<String, DataSource> ownerDataSources =
                new SchemaDataSourceConfig().schemaOwnerDataSources(properties);

        // STEP 1 — MIGRATE UP TO V11, WHICH IS THE LAST VERSION BEFORE THE BRANCH RULE.
        //
        // Flyway's `target` is what makes this possible, and it is what makes the test
        // mean something. The schema at V11 IS the schema a deployed database has today:
        // `auth.user_invitations` with no `branch_code` column and no branch rule.
        //
        // The Flyway instance is configured HERE rather than taken from `FlywayFactory`,
        // because the factory builds one instance with no target and the factory's
        // `validateOnMigrate(true)` is what would otherwise be checked against a
        // half-migrated history. The settings that matter are copied from the factory's
        // own `buildFlyway`: the same location, the same schema, and
        // `createSchemas(false)` — with it true, Flyway would create the auth schema
        // itself, owned by whichever role runs the migration, rather than by the owner
        // the grants assume.
        Flyway upToV11 = Flyway.configure()
                .dataSource(ownerDataSources.get("auth"))
                .locations("classpath:db/migration/auth")
                .schemas("auth")
                .defaultSchema("auth")
                .createSchemas(false)
                .validateOnMigrate(true)
                .outOfOrder(false)
                .target("11")
                .load();

        upToV11.migrate();

        // STEP 2 — THE LEGACY ROWS.
        //
        // WRITTEN AS THE PRE-BRANCH CODE WROTE THEM: no branch column, because there was
        // no branch column. A pending MAKER, a pending CHECKER, an ACCEPTED MAKER, and a
        // pending TENANT_ADMIN.
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "INSERT INTO auth.user_invitations (client_id, email, role, token_hash, "
                            + "expires_at) VALUES ('" + TENANT
                            + "', 'pending.maker@example.test', 'MAKER', 'hash-pending-maker', "
                            + "now() + interval '7 days')");
            statement.executeUpdate(
                    "INSERT INTO auth.user_invitations (client_id, email, role, token_hash, "
                            + "expires_at) VALUES ('" + TENANT
                            + "', 'pending.checker@example.test', 'CHECKER', "
                            + "'hash-pending-checker', now() + interval '7 days')");
            statement.executeUpdate(
                    "INSERT INTO auth.user_invitations (client_id, email, role, token_hash, "
                            + "expires_at, accepted_at) VALUES ('" + TENANT
                            + "', 'accepted.maker@example.test', 'MAKER', 'hash-accepted-maker', "
                            + "now() + interval '7 days', now())");
            statement.executeUpdate(
                    "INSERT INTO auth.user_invitations (client_id, email, role, token_hash, "
                            + "expires_at) VALUES ('" + TENANT
                            + "', 'pending.admin@example.test', 'TENANT_ADMIN', "
                            + "'hash-pending-admin', now() + interval '7 days')");
        }

        // STEP 3 — APPLY V12 OVER THAT DATABASE.
        //
        // The SAME instance, without the target — so it applies V12 and only V12, because
        // V1 to V11 are already recorded. And it has to SUCCEED. If it does not, the
        // @BeforeAll throws and every test in this suite fails, which is the point.
        new FlywayFactory()
                .schemaFlyways(ownerDataSources, properties)
                .get("auth")
                .migrate();
    }

    @Test
    @DisplayName("BREAK: the migration applies over PENDING maker and checker invitations")
    void theMigrationAppliesOverPendingMakerAndCheckerInvitations() throws SQLException {
        // THE ASSERTION IS THAT WE GOT HERE.
        //
        // The migration ran in @BeforeAll, and @BeforeAll failing fails every test in the
        // suite. So the fact that this test's body executes AT ALL is the proof that the
        // migration survived the legacy data. The body below is not the proof — it is the
        // reading of the state the migration left behind.
        assertThat(invitationBranch("pending.maker@example.test"))
                .as("a pending maker must have been given a branch, or the constraint "
                        + "would have refused the migration")
                .isNotNull()
                .isNotBlank();
    }

    @Test
    @DisplayName("BREAK: the backfill gives EVERY pending maker and checker a branch")
    void theBackfillGivesEveryPendingMakerAndCheckerABranch() throws SQLException {
        assertThat(invitationBranch("pending.maker@example.test")).isEqualTo("BRANCH-001");
        assertThat(invitationBranch("pending.checker@example.test")).isEqualTo("BRANCH-001");
    }

    @Test
    @DisplayName("BREAK: the backfill does NOT touch an administrator's invitation")
    void theBackfillDoesNotTouchAnAdministratorsInvitation() throws SQLException {
        // AN ADMINISTRATOR BELONGS TO NO BRANCH. Giving one would be a lie — see the
        // migration's header — and the constraint refuses it. So the backfill must skip
        // administrators, and this test proves it did.
        assertThat(invitationBranch("pending.admin@example.test"))
                .as("an administrator administers every branch, so a branch on them is a lie")
                .isNull();
    }

    @Test
    @DisplayName("BREAK: the backfill does NOT rewrite an ACCEPTED invitation")
    void theBackfillDoesNotRewriteAnAcceptedInvitation() throws SQLException {
        // AN ACCEPTED INVITATION IS HISTORY. The invitee exists; their real assignment is
        // written to auth.user_branches at acceptance. Rewriting the invitation would
        // rewrite a record of what was decided, and would invent a branch for a maker
        // whose assignment says something else.
        //
        // The CONSTRAINT exempts accepted invitations, which is what makes this possible.
        assertThat(invitationBranch("accepted.maker@example.test"))
                .as("an accepted invitation's branch is the ASSIGNMENT's fact, not the "
                        + "invitation's — and the backfill must not invent one")
                .isNull();
    }

    @Test
    @DisplayName("BREAK: the constraint refuses a NEW maker invitation with no branch")
    void theConstraintRefusesANewMakerInvitationWithNoBranch() {
        // THE RULE STILL BITES. The backfill is a migration's repair of the past, not an
        // exemption of the future: a maker invited NOW with no branch is still refused by
        // the schema, which is the second line of defence behind the service check.
        //
        // AND THE REFUSAL IS THE CONSTRAINT'S, NOT THE BACKFILL'S. The backfill already
        // ran — it ran during the migration — so this INSERT is not being repaired. It is
        // being refused, which is exactly what a schema rule is for.
        assertThatThrownBy(() -> {
            try (Connection connection = ownerConnection();
                    Statement statement = connection.createStatement()) {
                statement.executeUpdate(
                        "INSERT INTO auth.user_invitations (client_id, email, role, token_hash, "
                                + "expires_at) VALUES ('" + TENANT
                                + "', 'brand.new.maker@example.test', 'MAKER', "
                                + "'hash-brand-new', now() + interval '7 days')");
            }
        })
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .as("the failure must be the CHECK constraint")
                        .contains("user_invitations_branch_role_check"));
    }

    @Test
    @DisplayName("BREAK: the constraint refuses an administrator's invitation WITH a branch")
    void theConstraintRefusesAnAdministratorsInvitationWithABranch() throws SQLException {
        assertThatThrownBy(() -> {
            try (Connection connection = ownerConnection();
                    Statement statement = connection.createStatement()) {
                statement.executeUpdate(
                        "INSERT INTO auth.user_invitations (client_id, email, role, "
                                + "token_hash, expires_at, branch_code) VALUES ('" + TENANT
                                + "', 'admin.with.branch@example.test', 'TENANT_ADMIN', "
                                + "'hash-admin-branch', now() + interval '7 days', 'BRANCH-001')");
            }
        })
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .as("the failure must be the CHECK constraint")
                        .contains("user_invitations_branch_role_check"));
    }

    /**
     * Reads one invitation's branch, as the OWNER with the tenant stated explicitly.
     *
     * <p>The owner cannot read the table either — FORCE ROW LEVEL SECURITY applies to the
     * owner as well — so the read has to state the tenant it is reading.
     *
     * @param email the invited address
     * @return the branch the invitation names, or null if it names none
     */
    private static String invitationBranch(String email) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("SELECT set_config('app.client_id', '" + TENANT + "', false)");
            try (ResultSet resultSet = statement.executeQuery(
                    "SELECT branch_code FROM auth.user_invitations "
                            + "WHERE email = '" + email + "'")) {
                resultSet.next();
                return resultSet.getString("branch_code");
            }
        }
    }

    private static Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }
}
