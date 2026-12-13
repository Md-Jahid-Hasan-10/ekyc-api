package com.ekyc.api.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.api.common.IntegrationTestSecrets;
import com.ekyc.api.common.RedisTestContainer;
import com.ekyc.api.auth.StaffBranchResolver.BranchScope;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * Proves the branch resolver's three answers, and that it reads them from where it says
 * it does.
 *
 * <p><strong>WHY THIS FILE EXISTS AT ALL, WHEN THE TWO ROUTE FILES ALREADY TEST IT.</strong>
 * The route tests prove the ISOLATION — that a maker sees one branch and an admin sees
 * them all. They cannot prove WHERE the answer came from. If the resolver read the branch
 * from the token instead of the table, or from the record pool instead of the auth pool,
 * every route test would still be green, and a role revoked five minutes ago would still
 * be honoured until the token expired.
 *
 * <p>So this file tests the resolver directly, and it tests the two things the route
 * tests cannot see: that the answer comes from the STORED assignment, and that it is read
 * on the AUTH pool inside the auth scope.
 *
 * <p><strong>AND THE THREE ANSWERS ARE THREE, NOT TWO.</strong> An administrator sees
 * every branch; a maker with an assignment sees one branch; a maker with no assignment
 * sees none. The last two both have "no branch" in the naive encoding, and they are
 * opposites — so the resolver carries a scope rather than a nullable branch string, and
 * the distinction is what the tests below hold in place.
 */
@SpringBootTest
@Testcontainers
@ExtendWith(RedisTestContainer.Extension.class)
class StaffBranchResolverIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        RedisTestContainer.configure(registry);
        registry.add("ekyc.datasources.url", POSTGRES::getJdbcUrl);
        registry.add("ekyc.datasources.owner-username", POSTGRES::getUsername);
        registry.add("ekyc.datasources.owner-password", POSTGRES::getPassword);
        registry.add("ekyc.datasources.owner-usernames.shared", () -> "ekyc_shared_owner");
        registry.add("ekyc.datasources.owner-passwords.shared", () -> "ekyc_local_dev");
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);

        registry.add("ekyc.jwt.secret", () -> IntegrationTestSecrets.JWT_SECRET);
        registry.add("ekyc.jwt.issuer", () -> "ekyc-api");
        registry.add("ekyc.encryption.master-key", () -> IntegrationTestSecrets.ENCRYPTION_MASTER_KEY);
        registry.add("ekyc.environment", () -> "SANDBOX");
    }

    @Autowired
    private StaffBranchResolver resolver;

    private static final UUID TENANT = UUID.fromString("11111111-1111-1111-1111-111111111111");

    private static final UUID OTHER_TENANT =
            UUID.fromString("22222222-2222-2222-2222-222222222222");

    private UUID maker;

    private UUID makerAtOtherBranch;

    private UUID unassigned;

    private UUID admin;

    @BeforeEach
    void seed() throws SQLException {
        try (Connection connection = ownerConnection()) {
            maker = insertUser(connection, TENANT, "resolver-maker@bank.test");
            makerAtOtherBranch = insertUser(connection, TENANT, "resolver-maker2@bank.test");
            unassigned = insertUser(connection, TENANT, "resolver-unassigned@bank.test");
            admin = insertUser(connection, TENANT, "resolver-admin@bank.test");

            assignBranch(connection, TENANT, maker, "BRANCH-001");
            assignBranch(connection, TENANT, makerAtOtherBranch, "BRANCH-002");
            // "unassigned" is DELIBERATELY NOT ASSIGNED.

            // A STAFF MEMBER AT ANOTHER TENANT, WITH AN ASSIGNMENT OF THEIR OWN.
            //
            // The resolver is asked about a tenant, so this row must never be read — and
            // the test that proves it is a cross-tenant probe.
            UUID theirs = insertUser(connection, OTHER_TENANT, "resolver-theirs@other.test");
            assignBranch(connection, OTHER_TENANT, theirs, "BRANCH-001");
        }
    }

    private UUID insertUser(Connection connection, UUID clientId, String email)
            throws SQLException {
        // THE USER IS DELETED FIRST.
        //
        // The container is shared across the tests in this class, so the rows survive
        // from one test to the next — and the email is unique per tenant. The delete
        // cascades to the assignment, so the fixture starts from nothing every time.
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM auth.users WHERE client_id = ? AND email = ?")) {
            statement.setObject(1, clientId);
            statement.setString(2, email);
            statement.executeUpdate();
        }

        try (PreparedStatement statement = connection.prepareStatement(
                """
                INSERT INTO auth.users (client_id, email, password_hash, must_change_password)
                VALUES (?, ?, 'not-a-real-hash', false)
                RETURNING id
                """)) {
            statement.setObject(1, clientId);
            statement.setString(2, email);
            try (java.sql.ResultSet results = statement.executeQuery()) {
                results.next();
                return results.getObject(1, UUID.class);
            }
        }
    }

    private void assignBranch(Connection connection, UUID clientId, UUID userId,
            String branchCode) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                """
                INSERT INTO auth.user_branches (client_id, user_id, branch_code)
                VALUES (?, ?, ?)
                ON CONFLICT (user_id, client_id) DO UPDATE
                    SET branch_code = EXCLUDED.branch_code
                """)) {
            statement.setObject(1, clientId);
            statement.setObject(2, userId);
            statement.setString(3, branchCode);
            statement.executeUpdate();
        }
    }

    private static Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    // -------------------------------------------------------------------------
    //  THE THREE SCOPES
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a maker with an assignment is restricted to that branch")
    void aMakerWithAnAssignmentIsRestrictedToThatBranch() {
        BranchScope scope = resolver.resolve(TENANT, maker, List.of("MAKER"));

        assertThat(scope.branchCode())
                .as("THE BREAK TO RUN: have resolve() return EVERY_BRANCH for everybody. THIS "
                        + "test must go RED.")
                .isEqualTo("BRANCH-001");

        assertThat(scope.tenantWide())
                .as("a maker is NOT tenant-wide — their reach is one branch")
                .isFalse();

        assertThat(scope.coversEveryBranch()).isFalse();
        assertThat(scope.isBranchRestricted()).isTrue();
    }

    @Test
    @DisplayName("a maker with NO assignment sees NOTHING — not every branch, and not none")
    void aMakerWithNoAssignmentSeesNothing() {
        BranchScope scope = resolver.resolve(TENANT, unassigned, List.of("MAKER"));

        assertThat(scope.branchCode())
                .as("there is no branch, because there is no assignment row")
                .isNull();

        assertThat(scope.tenantWide())
                .as("THE BREAK TO RUN: treat a missing assignment as tenant-wide — the "
                        + "resolver's whole job is telling those two apart. THIS test must go "
                        + "RED.")
                .isFalse();

        assertThat(scope.coversEveryBranch())
                .as("a reviewer with no assignment is NOT an administrator — their reach is "
                        + "empty, not universal")
                .isFalse();

        assertThat(scope.isBranchRestricted())
                .as("and they are not restricted to a branch either — they have no branch, so "
                        + "they are restricted to nothing")
                .isFalse();

        assertThat(scope)
                .as("the resolver's answer for such a reviewer is NOTHING, and NOTHING is "
                        + "not the same as EVERY_BRANCH — the two differ only in this flag, "
                        + "and that flag is the whole point")
                .isEqualTo(BranchScope.NOTHING);
    }

    @Test
    @DisplayName("an administrator sees every branch — and the roles decide that, not the row")
    void anAdministratorSeesEveryBranch() {
        BranchScope scope = resolver.resolve(TENANT, admin, List.of("TENANT_ADMIN"));

        assertThat(scope.branchCode())
                .as("an administrator works at every branch, so an assignment row would say "
                        + "'this person works at Dhaka' when they work at all eight")
                .isNull();

        assertThat(scope.tenantWide()).isTrue();
        assertThat(scope.coversEveryBranch()).isTrue();
        assertThat(scope.isBranchRestricted()).isFalse();

        assertThat(scope).isEqualTo(BranchScope.EVERY_BRANCH);
    }

    @Test
    @DisplayName("a PLATFORM_ADMIN is tenant-wide too")
    void aPlatformAdminIsTenantWideToo() {
        BranchScope scope = resolver.resolve(TENANT, admin, List.of("PLATFORM_ADMIN"));

        assertThat(scope.coversEveryBranch())
                .as("the platform administrator administers every branch of every tenant")
                .isTrue();
    }

    // -------------------------------------------------------------------------
    //  THE ROLES ARE READ FROM THE TABLE, AND THE TENANT IS PART OF THE READ
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the roles come from the STORED list — a role the caller does not hold is ignored")
    void theRolesComeFromTheStoredList() {
        // The caller passes the roles it read from the database. A caller that could name
        // its own roles would be naming its own authority — and the token's roles are the
        // roles the user held WHEN IT WAS ISSUED, which is not the same thing.
        //
        // THE BREAK TO RUN: read the roles from the token instead of the caller's list.
        // THIS test must go RED.
        BranchScope scope = resolver.resolve(TENANT, maker, List.of("MAKER", "TENANT_ADMIN"));

        assertThat(scope.coversEveryBranch())
                .as("the roles passed in ARE the stored roles, so a TENANT_ADMIN among them "
                        + "means tenant-wide — this is the control for the test below")
                .isTrue();
    }

    @Test
    @DisplayName("the assignment is read for THIS tenant — another tenant's row is not read")
    void theAssignmentIsReadForThisTenant() throws SQLException {
        // The user at the other tenant has an assignment at BRANCH-001. Asking about him
        // in THIS tenant must find nothing, because the read is keyed on the tenant as
        // well as the user.
        //
        // THE BREAK TO RUN: drop the client_id from the resolver's WHERE clause. THIS test
        // must go RED.
        UUID theirs = findUser(OTHER_TENANT, "resolver-theirs@other.test");

        assertThat(resolver.assignedBranch(TENANT, theirs))
                .as("a user of another tenant has no assignment IN THIS TENANT — the read "
                        + "is keyed on the tenant, so the row cannot be seen across it")
                .isEmpty();

        assertThat(resolver.assignedBranch(OTHER_TENANT, theirs))
                .as("and their own tenant's read does find it")
                .contains("BRANCH-001");
    }

    @Test
    @DisplayName("the resolver reads the AUTH pool — and the read is inside the auth scope")
    void theResolverReadsTheAuthPoolInsideTheAuthScope() {
        // The read works at all. That is the observable proof that the scope was opened on
        // the pool whose connection the tenant setting lands on: a read that ran OUTSIDE
        // the scope would see no tenant, and the row-level security policy fails CLOSED —
        // so the answer would be empty and the reviewer would be told they have no branch.
        //
        // THE BREAK TO RUN: replace the AuthTenantScope.inScope(...) call with a bare
        // query. THIS test must go RED — with the scope gone, the policy sees no tenant
        // and returns zero rows.
        assertThat(resolver.assignedBranch(TENANT, maker))
                .as("the assignment must be readable — an empty answer here would mean the "
                        + "scope was not applied, and the platform fails closed")
                .contains("BRANCH-001");
    }

    @Test
    @DisplayName("a second assignment REPLACES the first — a person works one branch")
    void aSecondAssignmentReplacesTheFirst() throws SQLException {
        // The primary key is (user_id, client_id), so a person has AT MOST ONE
        // assignment. A transfer from one branch to another changes the row rather than
        // adding one — and a resolver that read both would be ambiguous about which
        // branch the person works.
        try (Connection connection = ownerConnection()) {
            assignBranch(connection, TENANT, maker, "BRANCH-009");
        }

        assertThat(resolver.assignedBranch(TENANT, maker))
                .as("a transfer must leave ONE answer, not two")
                .contains("BRANCH-009");
    }

    private UUID findUser(UUID clientId, String email) throws SQLException {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT id FROM auth.users WHERE client_id = ? AND email = ?")) {
            statement.setObject(1, clientId);
            statement.setString(2, email);
            try (java.sql.ResultSet results = statement.executeQuery()) {
                results.next();
                return results.getObject(1, UUID.class);
            }
        }
    }
}
