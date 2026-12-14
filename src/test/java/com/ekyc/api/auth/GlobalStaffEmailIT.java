package com.ekyc.api.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.api.common.IntegrationTestSecrets;
import com.ekyc.api.common.RedisTestContainer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * Proves that a staff address is ONE person in the WHOLE system.
 *
 * <p><strong>THE RULE.</strong> One email address may exist once in the entire platform —
 * not once per bank, not once per role. {@code uq_users_email_global} is the guarantee;
 * the application check is the friendly answer; and the two together must produce the
 * SAME 409 whichever of them fires.
 *
 * <p><strong>WHY THE RULE IS GLOBAL AND NOT PER-BANK.</strong> It is not a style
 * preference. The login path resolves a user by email ALONE when no tenant is supplied,
 * and it had to defend itself against the ambiguity by refusing an email held at two
 * banks. So the platform already behaved as if the email were globally unique while the
 * schema permitted the opposite — and a customer who typed an address two banks shared
 * was told "the login is broken", with nothing in the message to explain it.
 *
 * <p><strong>THE EIGHT THINGS THIS FILE GUARDS.</strong>
 *
 * <ol>
 *   <li><strong>A DUPLICATE ACROSS TWO BANKS IS REFUSED.</strong> The whole rule.</li>
 *   <li><strong>A DIFFERENT CASE IS THE SAME ADDRESS.</strong> The normalisation is
 *       part of the rule, not a convenience — {@code Admin@Bank.com} and
 *       {@code admin@bank.com} are one person.</li>
 *   <li><strong>THE SAME ADDRESS WITH A DIFFERENT ROLE IS STILL A DUPLICATE.</strong>
 *       A maker and an administrator cannot both be the same person at two banks.</li>
 *   <li><strong>A UNIQUE ADDRESS IS ACCEPTED.</strong> A rule that refuses everything is
 *       not a rule.</li>
 *   <li><strong>A REFUSED BANK ONBOARDING LEAVES NO BANK.</strong> The tenant is created
 *       on one pool and the invitation on another, so the guarantee is ORDERING.</li>
 *   <li><strong>TWO CONCURRENT CREATIONS LEAVE ONE USER.</strong> The check is advisory;
 *       the index is the guarantee.</li>
 *   <li><strong>THE MESSAGE DOES NOT NAME THE OWNER.</strong> The refusal must not
 *       become a way of discovering the staff of every other bank.</li>
 *   <li><strong>A RE-INVITE AT THE SAME BANK IS STILL ALLOWED.</strong> A bank corrects
 *       a mistake by re-issuing — and the refusal must not get in the way of that.</li>
 * </ol>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@ExtendWith(RedisTestContainer.Extension.class)
class GlobalStaffEmailIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static final String PASSWORD = "a-long-enough-password";

    /**
     * The first bank.
     */
    private static final UUID BANK_A = UUID.fromString("aaaa0001-0000-0000-0000-000000000001");

    /**
     * The second bank — the one that tries to take the first bank's administrator.
     */
    private static final UUID BANK_B = UUID.fromString("aaaa0002-0000-0000-0000-000000000002");

    /**
     * The platform administrator's own anchor tenant.
     */
    private static final UUID PLATFORM_TENANT =
            UUID.fromString("aaaa0003-0000-0000-0000-000000000003");

    private static final String PLATFORM_ADMIN = "platform.admin@ekyc.local";

    /**
     * The address both banks fight over.
     */
    private static final String SHARED = "shared.admin@bank.test";

    /**
     * The addresses this file creates or invites.
     *
     * <p>Named so the cleanup and the tests cannot disagree about which addresses are the
     * test's own.
     */
    private static final List<String> OWN_ADDRESSES = List.of(
            SHARED,
            "mixed.case@bank.test",
            "role.clash@bank.test",
            "unique.one@bank.test",
            "unique.two@bank.test",
            "reinvite@bank.test",
            "onboard.admin@bank.test",
            "platform.admin@ekyc.local");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        RedisTestContainer.configure(registry);
        registry.add("ekyc.datasources.url", POSTGRES::getJdbcUrl);
        registry.add("ekyc.datasources.owner-username", POSTGRES::getUsername);
        registry.add("ekyc.datasources.owner-password", POSTGRES::getPassword);
        registry.add("ekyc.datasources.owner-usernames.shared", () -> "ekyc_shared_owner");
        registry.add("ekyc.datasources.owner-passwords.shared", () -> "ekyc_local_dev");
        registry.add("spring.datasource.url", () -> POSTGRES.getJdbcUrl());
        registry.add("spring.datasource.username", () -> POSTGRES.getUsername());
        registry.add("spring.datasource.password", () -> POSTGRES.getPassword());

        registry.add("ekyc.jwt.secret", () -> IntegrationTestSecrets.JWT_SECRET);
        registry.add("ekyc.jwt.issuer", () -> "ekyc-api");
        registry.add("ekyc.encryption.master-key",
                () -> IntegrationTestSecrets.ENCRYPTION_MASTER_KEY);
        registry.add("ekyc.environment", () -> "SANDBOX");
    }

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private com.ekyc.api.auth.PasswordService passwordService;

    private final ObjectMapper json = new ObjectMapper();

    // -------------------------------------------------------------------------
    //  The fixture
    // -------------------------------------------------------------------------

    @BeforeEach
    void seed() throws SQLException {
        try (Connection connection = ownerConnection()) {

            insertClient(connection, BANK_A);
            insertClient(connection, BANK_B);
            insertClient(connection, PLATFORM_TENANT);

            insertBranch(connection, BANK_A, "MAIN", "ACTIVE");
            insertBranch(connection, BANK_B, "MAIN", "ACTIVE");

            clearInvitations(connection);
            clearUsers(connection);

            // THE PLATFORM ADMINISTRATOR — the only role that may create a bank.
            insertUser(connection, PLATFORM_TENANT, PLATFORM_ADMIN, "PLATFORM_ADMIN");

            // BANK A HOLDS THE ADDRESS. It is a TENANT_ADMIN — the highest privilege a
            // tenant staff member can hold, so a duplicate of it is the most valuable
            // thing to prove is refused.
            //
            // AND IT IS THE ONLY HOLDER. The index forbids a second one, so the fixture
            // CANNOT seed the duplicate it needs to test against — a fixture that tried
            // would fail with the very constraint under test, and the failure would look
            // like a broken fixture rather than a working rule.
            //
            // So the duplicate is PROVOKED THROUGH THE API — which is where the rule
            // lives anyway. A rule that only holds against a raw INSERT is not the rule
            // the platform ships.
            insertUser(connection, BANK_A, SHARED, "TENANT_ADMIN");

            // NOTHING ELSE IS HELD. Every other address in this file is created by a
            // test, through the API — because a bank created that way brings its own
            // administrator, and a fixture that seeded the same address here would make
            // the test's own creation collide with it.
        }
    }

    private void clearInvitations(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM auth.user_invitations")) {
            statement.executeUpdate();
        }
    }

    /**
     * Deletes the users this file creates.
     *
     * <p><strong>THE TENANT IS PART OF THE KEY.</strong> The address is globally unique
     * now, but a delete that matched on the address alone would still reach into the
     * other bank — and the fixture would be asserting on rows it had already destroyed.
     */
    private void clearUsers(Connection connection) throws SQLException {
        for (UUID clientId : List.of(BANK_A, BANK_B, PLATFORM_TENANT)) {
            for (String email : OWN_ADDRESSES) {
                try (PreparedStatement statement = connection.prepareStatement(
                        "DELETE FROM auth.user_roles WHERE user_id IN "
                                + "(SELECT id FROM auth.users "
                                + "WHERE client_id = ? AND email = ?)")) {
                    statement.setObject(1, clientId);
                    statement.setString(2, email);
                    statement.executeUpdate();
                }
                try (PreparedStatement statement = connection.prepareStatement(
                        "DELETE FROM auth.refresh_tokens WHERE user_id IN "
                                + "(SELECT id FROM auth.users "
                                + "WHERE client_id = ? AND email = ?)")) {
                    statement.setObject(1, clientId);
                    statement.setString(2, email);
                    statement.executeUpdate();
                }
                try (PreparedStatement statement = connection.prepareStatement(
                        "DELETE FROM auth.users WHERE client_id = ? AND email = ?")) {
                    statement.setObject(1, clientId);
                    statement.setString(2, email);
                    statement.executeUpdate();
                }
            }
        }
    }

    private void insertClient(Connection connection, UUID clientId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                """
                INSERT INTO client.clients (id, name, environment, contact_email)
                VALUES (?, ?, 'SANDBOX', 'it@bank.test')
                ON CONFLICT (id) DO UPDATE SET name = EXCLUDED.name
                """)) {
            statement.setObject(1, clientId);
            statement.setString(2, "IT Bank " + clientId);
            statement.executeUpdate();
        }
    }

    private void insertBranch(Connection connection, UUID clientId, String code, String status)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                """
                INSERT INTO client.tenant_branches (client_id, code, name, name_en, status)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (client_id, code) DO UPDATE SET status = EXCLUDED.status
                """)) {
            statement.setObject(1, clientId);
            statement.setString(2, code);
            statement.setString(3, "Branch " + code);
            statement.setString(4, "Branch " + code);
            statement.setString(5, status);
            statement.executeUpdate();
        }
    }

    /**
     * Gives a bank a branch, so that a maker can be hired at it.
     *
     * @param clientId the bank
     * @param code     the bank's own identifier for the branch
     */
    private void insertBranchFor(UUID clientId, String code) {
        try (Connection connection = ownerConnection()) {
            insertBranch(connection, clientId, code, "ACTIVE");
        } catch (SQLException exception) {
            throw new IllegalStateException("could not create the branch", exception);
        }
    }

    private void insertUser(Connection connection, UUID clientId, String email, String role)
            throws SQLException {
        deleteUser(connection, clientId, email);

        UUID userId = UUID.randomUUID();

        try (PreparedStatement statement = connection.prepareStatement(
                """
                INSERT INTO auth.users
                    (id, client_id, email, password_hash, must_change_password, status)
                VALUES (?, ?, ?, ?, false, 'ACTIVE')
                """)) {
            statement.setObject(1, userId);
            statement.setObject(2, clientId);
            statement.setString(3, email);
            statement.setString(4, passwordService.hash(PASSWORD));
            statement.executeUpdate();
        }

        try (PreparedStatement statement = connection.prepareStatement(
                """
                INSERT INTO auth.user_roles (client_id, user_id, role)
                VALUES (?, ?, ?)
                """)) {
            statement.setObject(1, clientId);
            statement.setObject(2, userId);
            statement.setString(3, role);
            statement.executeUpdate();
        }
    }

    private void deleteUser(Connection connection, UUID clientId, String email)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM auth.user_roles WHERE user_id IN "
                        + "(SELECT id FROM auth.users WHERE client_id = ? AND email = ?)")) {
            statement.setObject(1, clientId);
            statement.setString(2, email);
            statement.executeUpdate();
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM auth.users WHERE client_id = ? AND email = ?")) {
            statement.setObject(1, clientId);
            statement.setString(2, email);
            statement.executeUpdate();
        }
    }

    private static Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    // -------------------------------------------------------------------------
    //  The rule
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("an address already held at ANOTHER bank is refused with a 409")
    void anAddressAlreadyHeldAtAnotherBankIsRefused() throws Exception {
        // BANK A HOLDS THE ADDRESS. BANK B'S ADMINISTRATOR TRIES TO HIRE THE SAME PERSON.
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);

        ResponseEntity<String> response = post("/dashboard/v1/platform/tenants",
                """
                {"name":"Bank B","environment":"SANDBOX","contactEmail":"b@bank.test",
                 "adminEmail":"%s"}
                """.formatted(SHARED), token);

        assertThat(response.getStatusCode())
                .as("one address is one person in the whole system")
                .isEqualTo(HttpStatus.CONFLICT);

        assertThat(errorCodeOf(response)).isEqualTo("auth.duplicate_email");
    }

    @Test
    @DisplayName("the SAME address in a DIFFERENT case is refused")
    void theSameAddressInADifferentCaseIsRefused() throws Exception {
        // THE NORMALISATION IS PART OF THE RULE. The address is compared after trim and
        // lowercase, so the two spellings are one address — and the index says the same
        // thing, because it is built on lower(btrim(email)).
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);

        ResponseEntity<String> response = post("/dashboard/v1/platform/tenants",
                """
                {"name":"Bank B","environment":"SANDBOX","contactEmail":"b@bank.test",
                 "adminEmail":"SHARED.ADMIN@BANK.TEST"}
                """, token);

        assertThat(response.getStatusCode())
                .as("case does not make a new address")
                .isEqualTo(HttpStatus.CONFLICT);

        assertThat(errorCodeOf(response)).isEqualTo("auth.duplicate_email");
    }

    @Test
    @DisplayName("the SAME address with a DIFFERENT role is refused")
    void theSameAddressWithADifferentRoleIsRefused() throws Exception {
        // THE ROLE DOES NOT MAKE A NEW PERSON. Bank A holds the address as a
        // TENANT_ADMIN; a bank that wants the same human as a MAKER is still asking for
        // the same human.
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);

        // THE ROLE IS THE DIFFERENCE, AND IT IS THE ONLY DIFFERENCE. Bank C's
        // administrator holds the address as a MAKER — the LOWEST role a tenant staff
        // member can hold — and Bank A holds it as a TENANT_ADMIN. Two banks, two
        // roles, one address, and the second one is refused.
        ResponseEntity<String> created = post("/dashboard/v1/platform/tenants",
                """
                {"name":"Bank C","environment":"SANDBOX","contactEmail":"c@bank.test",
                 "adminEmail":"role.clash@bank.test"}
                """, token);

        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.OK);

        UUID bankC = newTenantIdOf(created);

        // BANK C'S ADMINISTRATOR HIRES SOMEONE WHO ALREADY HOLDS THE ADDRESS — but at
        // BANK A, and at a DIFFERENT role from the one Bank A gave them.
        //
        // THE ADMINISTRATOR ACCEPTS THEIR INVITATION FIRST. A bank's first administrator
        // arrives as an INVITATION, not as a user — they choose their own password when
        // they accept. So the test accepts it, exactly as the administrator would, and
        // only then has there a staff token to act with.
        String adminToken = signUpTenantAdmin("role.clash@bank.test", bankC,
                inviteTokenOf(created));

        // A MAKER IS HIRED AT A BRANCH, AND THE BANK HAS TO OFFER ONE. A bank created
        // through this endpoint brings no branches — the seeder is what gives a bank its
        // branches — so the test gives it one.
        insertBranchFor(bankC, "MAIN");

        ResponseEntity<String> response = post("/dashboard/v1/client/staff/invitations",
                """
                {"email":"%s","role":"MAKER","branchCode":"MAIN"}
                """.formatted(SHARED), adminToken);

        assertThat(response.getStatusCode())
                .as("the address is held at another bank, whatever the role")
                .isEqualTo(HttpStatus.CONFLICT);

        assertThat(errorCodeOf(response)).isEqualTo("auth.duplicate_email");

        // AND THE ROLE-CLASH ADDRESS ITSELF IS REFUSED AT A SECOND BANK, which is the
        // same rule seen from the other side.
        ResponseEntity<String> second = post("/dashboard/v1/platform/tenants",
                """
                {"name":"Bank C2","environment":"SANDBOX","contactEmail":"c2@bank.test",
                 "adminEmail":"role.clash@bank.test"}
                """, token);

        assertThat(second.getStatusCode())
                .as("the maker's address is as taken as the administrator's")
                .isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    @DisplayName("a UNIQUE address is accepted")
    void aUniqueAddressIsAccepted() throws Exception {
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);

        ResponseEntity<String> response = post("/dashboard/v1/platform/tenants",
                """
                {"name":"Bank D","environment":"SANDBOX","contactEmail":"d@bank.test",
                 "adminEmail":"unique.one@bank.test"}
                """, token);

        assertThat(response.getStatusCode())
                .as("a rule that refused everything would not be a rule")
                .isEqualTo(HttpStatus.OK);

        assertThat(invitationCountAnywhere("unique.one@bank.test"))
                .as("and the administrator really was invited — a bank's first "
                        + "administrator arrives as a promise, not as a user")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("a REFUSED bank onboarding leaves NO bank and NO invitation behind")
    void aRefusedBankOnboardingLeavesNoBankBehind() throws Exception {
        // THE TENANT IS CREATED ON THE CLIENT POOL AND THE INVITATION IS WRITTEN ON THE
        // AUTH POOL — two pools, two transactions, so no @Transactional can make them one
        // atomic unit. The guarantee is therefore ORDERING: the address is checked BEFORE
        // the bank is created.
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);

        int banksBefore = clientCount();

        ResponseEntity<String> response = post("/dashboard/v1/platform/tenants",
                """
                {"name":"Should Not Exist","environment":"SANDBOX","contactEmail":"x@bank.test",
                 "adminEmail":"%s"}
                """.formatted(SHARED), token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        assertThat(clientCount())
                .as("a refused onboarding must leave no half-made bank for the platform "
                        + "administrator to clean up")
                .isEqualTo(banksBefore);

        assertThat(invitationCountAnywhere(SHARED))
                .as("and no invitation either — the address was refused, so nothing was "
                        + "promised")
                .isZero();
    }

    @Test
    @DisplayName("the refusal does NOT name the bank or the role that holds the address")
    void theRefusalDoesNotNameTheOwner() throws Exception {
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);

        ResponseEntity<String> response = post("/dashboard/v1/platform/tenants",
                """
                {"name":"Bank E","environment":"SANDBOX","contactEmail":"e@bank.test",
                 "adminEmail":"%s"}
                """.formatted(SHARED), token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        String message = errorMessageOf(response);

        assertThat(message)
                .as("the message must say what to do")
                .isEqualTo("This email is already in use. Use a different email.");

        // AND IT MUST NOT SAY WHO HOLDS IT. The caller is authenticated, but naming the
        // owning bank and the holder's role would let them walk the platform's staff one
        // address at a time.
        assertThat(message)
                .as("the refusal must not name the owning bank")
                .doesNotContain("IT Bank");

        assertThat(message)
                .as("nor the holder's role")
                .doesNotContain("TENANT_ADMIN")
                .doesNotContain("MAKER")
                .doesNotContain("CHECKER");

        assertThat(errorDetailsOf(response))
                .as("nor the details may carry the owner")
                .doesNotContain("IT Bank")
                .doesNotContain("TENANT_ADMIN");
    }

    @Test
    @DisplayName("a RE-INVITE at the SAME bank is still allowed")
    void aReInviteAtTheSameBankIsStillAllowed() throws Exception {
        // THE CORRECTION PATH. A bank invites somebody, hires them at the wrong role,
        // and re-issues the invitation with the right one. The address is the bank's own
        // pending promise, and refusing that would tell the admin "this email is already
        // in use" about an email nobody uses.
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);

        ResponseEntity<String> created = post("/dashboard/v1/platform/tenants",
                """
                {"name":"Bank F","environment":"SANDBOX","contactEmail":"f@bank.test",
                 "adminEmail":"reinvite@bank.test"}
                """, token);

        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.OK);

        UUID bank = newTenantIdOf(created);
        String adminToken = signUpTenantAdmin("reinvite@bank.test", bank,
                inviteTokenOf(created));

        // THE BANK NEEDS A BRANCH — a maker is hired at one.
        insertBranchFor(bank, "MAIN");

        ResponseEntity<String> first = post("/dashboard/v1/client/staff/invitations",
                """
                {"email":"reinvite.worker@bank.test","role":"MAKER","branchCode":"MAIN"}
                """, adminToken);

        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);

        // THE RE-INVITE — the same address, a different role, the same bank.
        ResponseEntity<String> second = post("/dashboard/v1/client/staff/invitations",
                """
                {"email":"REINVITE.WORKER@bank.test","role":"CHECKER","branchCode":"MAIN"}
                """, adminToken);

        assertThat(second.getStatusCode())
                .as("a bank correcting its own invitation is not a duplicate")
                .isEqualTo(HttpStatus.OK);

        assertThat(invitationCount(bank, "reinvite.worker@bank.test"))
                .as("and it UPDATED the invitation rather than making a second one")
                .isEqualTo(1);

        assertThat(invitationRole(bank, "reinvite.worker@bank.test"))
                .as("carrying the corrected role")
                .isEqualTo("CHECKER");
    }

    @Test
    @DisplayName("TWO CONCURRENT creations of the same address leave ONE user")
    void twoConcurrentCreationsLeaveOneUser() throws Exception {
        // THE RACE. Both requests read "the address is free" before either writes. The
        // check cannot stop that — only the index can — and the index's violation has to
        // come back as the SAME 409 the check would have produced, not as a 500.
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);

        ExecutorService pool = Executors.newFixedThreadPool(2);

        try {
            Callable<ResponseEntity<String>> attempt = () -> post(
                    "/dashboard/v1/platform/tenants",
                    """
                    {"name":"Race Bank","environment":"SANDBOX","contactEmail":"r@bank.test",
                     "adminEmail":"race.target@bank.test"}
                    """,
                    token);

            List<Future<ResponseEntity<String>>> attempts = new ArrayList<>();
            attempts.add(pool.submit(attempt));
            attempts.add(pool.submit(attempt));

            int ok = 0;
            int conflict = 0;
            for (Future<ResponseEntity<String>> future : attempts) {
                HttpStatus status = HttpStatus.valueOf(future.get().getStatusCode().value());
                if (status == HttpStatus.OK) {
                    ok++;
                } else if (status == HttpStatus.CONFLICT) {
                    conflict++;
                }
            }

            assertThat(ok)
                    .as("exactly one of the two must succeed")
                    .isEqualTo(1);

            assertThat(conflict)
                    .as("and the other must be the friendly 409, not a 500")
                    .isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }

        assertThat(invitationCountAnywhere("race.target@bank.test"))
                .as("and there is ONE promise, not two")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("the DATABASE itself refuses a second user at the same address")
    void theDatabaseItselfRefusesASecondUserAtTheSameAddress() throws Exception {
        // THE INDEX IS THE GUARANTEE, AND IT IS PROVED BY GOING AROUND THE APPLICATION.
        // A direct INSERT is what the check cannot prevent — so the database has to
        // refuse it too, or the rule would hold only as long as nobody wrote raw SQL.
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        """
                        INSERT INTO auth.users
                            (id, client_id, email, password_hash, must_change_password, status)
                        VALUES (?, ?, ?, 'not-a-real-hash', false, 'ACTIVE')
                        """)) {
            statement.setObject(1, UUID.randomUUID());
            statement.setObject(2, BANK_B);
            statement.setString(3, "SHARED.ADMIN@BANK.TEST");

            // The address is the one seeded at BANK_A, in another case — and the
            // normalisation is the index's too, because it is built on
            // lower(btrim(email)). So the raw INSERT is refused for exactly the reason
            // the API refuses it, and no application code is involved.
            org.junit.jupiter.api.Assertions.assertThrows(
                    SQLException.class, statement::executeUpdate);
        }
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * The tenant id of a newly created bank, read from the creation response.
     */
    private UUID newTenantIdOf(ResponseEntity<String> created) throws Exception {
        return UUID.fromString(dataOf(created).get("tenant").get("id").asText());
    }

    /**
     * The invitation token of a newly created bank, read from the creation response.
     *
     * <p><strong>THE TOKEN IS SHOWN ONCE.</strong> Only its hash is stored, so this is the
     * only moment the plaintext exists — and the only way into the administrator's
     * account, because the address-only sign-up is gone.
     */
    private String inviteTokenOf(ResponseEntity<String> created) throws Exception {
        return dataOf(created).get("inviteToken").asText();
    }

    /**
     * How many users hold this address ANYWHERE in the platform.
     */
    private int userCountAnywhere(String email) throws SQLException {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT count(*) FROM auth.users WHERE lower(btrim(email)) = "
                                + "lower(btrim(?))")) {
            statement.setString(1, email);
            try (ResultSet results = statement.executeQuery()) {
                results.next();
                return results.getInt(1);
            }
        }
    }

    /**
     * How many PENDING invitations hold this address ANYWHERE in the platform.
     */
    private int invitationCountAnywhere(String email) throws SQLException {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT count(*) FROM auth.user_invitations "
                                + "WHERE accepted_at IS NULL "
                                + "AND lower(btrim(email)) = lower(btrim(?))")) {
            statement.setString(1, email);
            try (ResultSet results = statement.executeQuery()) {
                results.next();
                return results.getInt(1);
            }
        }
    }

    private int invitationCount(UUID clientId, String email) throws SQLException {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT count(*) FROM auth.user_invitations "
                                + "WHERE client_id = ? AND accepted_at IS NULL "
                                + "AND lower(btrim(email)) = lower(btrim(?))")) {
            statement.setObject(1, clientId);
            statement.setString(2, email);
            try (ResultSet results = statement.executeQuery()) {
                results.next();
                return results.getInt(1);
            }
        }
    }

    private String invitationRole(UUID clientId, String email) throws SQLException {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT role FROM auth.user_invitations "
                                + "WHERE client_id = ? AND accepted_at IS NULL "
                                + "AND lower(btrim(email)) = lower(btrim(?))")) {
            statement.setObject(1, clientId);
            statement.setString(2, email);
            try (ResultSet results = statement.executeQuery()) {
                return results.next() ? results.getString(1) : null;
            }
        }
    }

    /**
     * How many banks exist.
     */
    private int clientCount() throws SQLException {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT count(*) FROM client.clients")) {
            try (ResultSet results = statement.executeQuery()) {
                results.next();
                return results.getInt(1);
            }
        }
    }

    /**
     * Accepts a bank's first-administrator invitation, exactly as the administrator would.
     *
     * <p><strong>THE ADMINISTRATOR HAS NO PASSWORD YET.</strong> A bank's first
     * administrator is INVITED — the invitation carries a token and no password, and the
     * invitee chooses their own password when they accept. So a test that needs a tenant
     * administrator's token has to accept the invitation first, and this is that.
     *
     * <p><strong>THE TOKEN COMES FROM THE BANK'S OWN CREATION RESPONSE.</strong> The
     * platform shows that token once, to the administrator it created the bank for — and
     * there is no second door. The address-only sign-up that used to exist is gone, so
     * this helper takes the token rather than an address and a password.
     *
     * @param email         the address the invitation names
     * @param clientId      the tenant the invitation was issued at
     * @param inviteToken   the token the platform returned once
     * @return the access token the acceptance returned
     */
    private String signUpTenantAdmin(String email, UUID clientId, String inviteToken)
            throws Exception {
        ResponseEntity<String> response = post("/api/v1/auth/accept-invite",
                "{\"invitationToken\":\"" + inviteToken + "\","
                        + "\"password\":\"" + PASSWORD + "\"}", null);

        assertThat(response.getStatusCode())
                .as("the administrator must be able to accept their own invitation")
                .isEqualTo(HttpStatus.OK);

        return dataOf(response).get("accessToken").asText();
    }

    private String loginAs(String email, UUID clientId) throws Exception {
        ResponseEntity<String> response = post("/api/v1/auth/login",
                "{\"clientId\":\"" + clientId + "\","
                        + "\"email\":\"" + email + "\","
                        + "\"password\":\"" + PASSWORD + "\"}", null);

        assertThat(response.getStatusCode())
                .as("the fixture must produce a user who can actually log in")
                .isEqualTo(HttpStatus.OK);

        return dataOf(response).get("accessToken").asText();
    }

    private ResponseEntity<String> post(String path, String body, String bearerToken) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (bearerToken != null) {
            headers.set("Authorization", "Bearer " + bearerToken);
        }
        return rest.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers),
                String.class);
    }

    private JsonNode dataOf(ResponseEntity<String> response) throws Exception {
        return json.readTree(response.getBody()).get("data");
    }

    private String errorCodeOf(ResponseEntity<String> response) throws Exception {
        JsonNode error = json.readTree(response.getBody()).get("error");
        return error == null ? null : error.get("code").asText();
    }

    private String errorMessageOf(ResponseEntity<String> response) throws Exception {
        JsonNode error = json.readTree(response.getBody()).get("error");
        return error == null ? null : error.get("message").asText();
    }

    private String errorDetailsOf(ResponseEntity<String> response) throws Exception {
        JsonNode error = json.readTree(response.getBody()).get("error");
        if (error == null || error.get("details") == null) {
            return "";
        }
        return error.get("details").toString();
    }
}
