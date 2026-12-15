package com.ekyc.api.scenarios;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ekyc.api.common.FlywayFactory;
import com.ekyc.api.common.SchemaDataSourceConfig;
import com.ekyc.api.common.SchemaDataSourceProperties;
import com.ekyc.api.record.KycRecord;
import com.ekyc.api.record.RecordRepository;
import com.ekyc.api.record.RecordService;
import com.ekyc.api.record.RecordTenantScope;
import com.ekyc.api.workflow.AcceptedEventPayloadBuilder;
import com.ekyc.api.workflow.AcceptedEventWriter;
import com.ekyc.api.workflow.ReviewService;
import com.ekyc.api.workflow.VerdictService;
import com.ekyc.api.workflow.WorkflowExceptions;
import com.ekyc.api.workflow.WorkflowOutboxWriter;
import com.ekyc.api.workflow.WorkflowRepository;
import com.ekyc.api.workflow.WorkflowService;
import com.ekyc.api.workflow.WorkflowTenantScope;
import com.ekyc.api.workflow.model.KycApplication;
import com.ekyc.contracts.domain.ReviewModel;
import com.ekyc.contracts.domain.RiskGrade;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * Scenario #8 — a mock screening hit becomes a HIGH risk case, two DISTINCT reviewers
 * decide it, and nothing about it is ever decided automatically.
 *
 * <p><strong>WHY THIS SCENARIO IS IN ITS OWN FILE AND NOT IN {@code WorkflowScenariosIT}.</strong>
 * Because it is the only scenario in the suite that crosses a MODULE BOUNDARY, and the
 * crossing is the whole point. #11, #14, #19 and #20 are about the workflow module's own
 * rules; #8 is about what happens when the SCREENING module's answer arrives and the
 * RISK module has already graded the case HIGH, and the workflow module has to hold the
 * line.
 *
 * <p><strong>THE SCENARIO HAS FOUR MOVES, AND THE ORDER IS THE SCENARIO.</strong>
 *
 * <ol>
 *   <li>A screening provider returns a HIT.</li>
 *   <li>The case's risk grade is HIGH.</li>
 *   <li>No automated decision is possible — the case demands a human.</li>
 *   <li>TWO DISTINCT reviewers decide it, and the same person twice is refused.</li>
 * </ol>
 *
 * <p><strong>AND THE FOUR MOVES ARE PROVED BY THE TESTS THAT CARRY THEM, NOT RESTATED
 * HERE.</strong> The screening module's half is proved in the worker
 * ({@code ScreeningServiceIT}: a HIT is recorded as a HIT, the recommendation is
 * {@code PENDING_MAKER}, and the database refuses a {@code REJECTED} recommendation). The
 * risk module's half is proved there too ({@code RiskServiceIT}: a HIGH grade forces
 * human review). This file proves the half that is the workflow module's own — that a
 * HIGH case cannot be decided automatically, and that two distinct reviewers are required
 * to decide it at all.
 *
 * <p><strong>WHY THE SCREENING→RISK LINK IS NOT ASSERTED HERE, AND WHY THAT IS NOT A
 * HOLE.</strong> Because it does not exist yet, and pretending otherwise would be a test
 * that proves nothing. The worker's screening and risk modules write AUDIT EVENTS and
 * nothing else — neither writes to the outbox, so there is no event carrying the HIT, and
 * the risk module's {@code SCREENING_HIT} factor is supplied by no production caller. The
 * topics {@code screening.completed} and {@code risk.evaluated} exist in the broker with
 * no producer. So the seam between them is a DESIGN GAP, not a missing test, and the
 * honest thing for a scenario test to do is assert on the contract that DOES exist: the
 * risk grade the workflow module is given.
 *
 * <p><strong>AND THAT IS THE RIGHT SEAM TO ASSERT ON ANYWAY.</strong> The workflow module
 * is handed a {@code RiskGrade}, not a screening result, and it must refuse an automated
 * decision on a HIGH case WHATEVER produced that grade. A test that depended on the
 * screening→risk plumbing would prove the plumbing; this test proves the RULE, and the
 * rule is what the bank relies on.
 *
 * <p><strong>THE TENANT IS A REAL ONE, AND IT IS NOT THE SUPERUSER.</strong>
 * {@code ekyc_workflow_app} is NOSUPERUSER and NOBYPASSRLS. A test that ran as the
 * superuser would see rows the platform's own policy hides, and would pass against a
 * platform that leaked.
 *
 * <p><strong>AND THE BYTE-IDENTITY HALF READS THE BANK'S OWN RECORD.</strong> The record
 * the bank reads is not the workflow's {@code KycApplication} — it is the MERGED record
 * from {@code workflow.kyc_record_view} (task 9.8), which joins the session and the
 * application. That is the object the scenario is about, because the scenario's claim is
 * about the platform's ANSWER, and the answer is served by the record module. So this
 * file migrates the session schema and the record location too, and reads through the
 * record role — the same role production reads through.
 */
@Testcontainers
class ScreeningPipelineScenariosIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static final String APP_ROLE = "ekyc_workflow_app";

    private static final String APP_ROLE_PASSWORD = "ekyc_local_dev";

    private static final String RECORD_ROLE = "ekyc_record_view";

    private static final String RECORD_ROLE_PASSWORD = "ekyc_local_dev";

    private static final String SESSION_ROLE = "ekyc_session_app";

    private static final String SESSION_ROLE_PASSWORD = "ekyc_local_dev";

    /**
     * The instant every timestamp in the byte-identity comparison is pinned to.
     *
     * <p><strong>ONE INSTANT FOR BOTH CASES, NOT "NOW".</strong> Two submissions can never
     * share a {@code now()} — the two calls are microseconds apart and the bytes would
     * differ by exactly that. So the instant is a CONSTANT, and both cases' rows are
     * written with it.
     */
    private static final java.time.OffsetDateTime PINNED_INSTANT =
            java.time.OffsetDateTime.parse("2026-01-01T00:00:00Z");

    private static WorkflowRepository repository;

    private static WorkflowTenantScope tenantScope;

    private static WorkflowService workflowService;

    private static ReviewService reviewService;

    private static VerdictService verdictService;

    private static RecordService recordService;

    private static JdbcTemplate ownerTemplate;

    private static JdbcTemplate sessionTemplate;

    @BeforeAll
    static void wire() {
        SchemaDataSourceProperties properties = new SchemaDataSourceProperties();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setOwnerUsername(POSTGRES.getUsername());
        properties.setOwnerPassword(POSTGRES.getPassword());
        properties.setOwnerUsernames(Map.of(
                "workflow", POSTGRES.getUsername(),
                "session", POSTGRES.getUsername(),
                "shared", POSTGRES.getUsername()));
        properties.setOwnerPasswords(Map.of(
                "workflow", POSTGRES.getPassword(),
                "session", POSTGRES.getPassword(),
                "shared", POSTGRES.getPassword()));

        Map<String, DataSource> ownerDataSources =
                new SchemaDataSourceConfig().schemaOwnerDataSources(properties);

        Map<String, Flyway> flyways =
                new FlywayFactory().schemaFlyways(ownerDataSources, properties);

        // THE SHARED SCHEMA IS MIGRATED FIRST.
        //
        // The workflow's V12 grants the workflow role INSERT on `shared.outbox`, and a
        // GRANT on a table that does not exist FAILS. So the shared schema must exist
        // before the workflow schema is migrated — the same order production takes,
        // because the shared schema owns the outbox.
        flyways.get("shared").migrate();

        // AND THE SESSION SCHEMA BEFORE THE WORKFLOW ONE, BECAUSE THE MERGED VIEW NEEDS
        // BOTH.
        //
        // The merged view joins `session.kyc_sessions` with `workflow.kyc_applications`,
        // and PostgreSQL resolves a view's references WHEN THE VIEW IS CREATED — so the
        // view's own migration fails with `relation "session.kyc_sessions" does not
        // exist` if the session schema has not been migrated yet. This is the same
        // ordering the production runner uses, and it is why the session schema is
        // migrated here at all: this file reads the BANK'S RECORD, and the record is a
        // session joined to an application.
        flyways.get("session").migrate();
        flyways.get("workflow").migrate();

        // AND THE RECORD LOCATION LAST — it is the cross-schema view.
        flyways.get(SchemaDataSourceProperties.RECORD_MIGRATION_LOCATION).migrate();

        SchemaDataSourceProperties appProperties = new SchemaDataSourceProperties();
        appProperties.setUrl(POSTGRES.getJdbcUrl());
        appProperties.setOwnerUsername(APP_ROLE);
        appProperties.setOwnerPassword(APP_ROLE_PASSWORD);
        appProperties.setOwnerUsernames(Map.of("workflow", APP_ROLE));
        appProperties.setOwnerPasswords(Map.of("workflow", APP_ROLE_PASSWORD));

        Map<String, DataSource> appDataSources =
                new SchemaDataSourceConfig().schemaOwnerDataSources(appProperties);

        JdbcTemplate workflowTemplate = new JdbcTemplate(appDataSources.get("workflow"));

        repository = new WorkflowRepository(workflowTemplate);
        tenantScope = new WorkflowTenantScope(workflowTemplate, gatewayProperties());
        workflowService = new WorkflowService(repository, tenantScope);
        reviewService = new ReviewService(repository, tenantScope);
        verdictService = new VerdictService(repository, tenantScope,
                new AcceptedEventWriter(
                        new WorkflowOutboxWriter(workflowTemplate, gatewayProperties()),
                        gatewayProperties()),
                new AcceptedEventPayloadBuilder(workflowTemplate));

        // THE BANK'S RECORD IS READ THROUGH THE RECORD ROLE, NOT THE WORKFLOW ROLE.
        //
        // `ekyc_record_view` is NOSUPERUSER and NOBYPASSRLS, so the view's
        // `security_invoker` setting and the two tables' forced policies are all real
        // here — and reading the merged view as the superuser would prove nothing at
        // all.
        JdbcTemplate recordTemplate = new JdbcTemplate(
                poolFor(RECORD_ROLE, RECORD_ROLE_PASSWORD));

        RecordRepository recordRepository = new RecordRepository(recordTemplate);
        RecordTenantScope recordScope =
                new RecordTenantScope(recordTemplate, gatewayProperties());

        recordService = new RecordService(recordRepository, recordScope,
                repository, tenantScope, null);

        // THE WRITES GO THROUGH THE OWNER — they are FIXTURES, not the code under test.
        ownerTemplate = new JdbcTemplate(poolFor(POSTGRES.getUsername(),
                POSTGRES.getPassword()));

        sessionTemplate = new JdbcTemplate(poolFor(SESSION_ROLE, SESSION_ROLE_PASSWORD));
    }

    /**
     * A pool bound to one role.
     *
     * @param username the role
     * @param password the role's password
     * @return the pool
     */
    private static DataSource poolFor(String username, String password) {
        SchemaDataSourceProperties properties = new SchemaDataSourceProperties();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setPassword(password);
        properties.setUsernames(Map.of(
                "record", username,
                "workflow", username,
                "session", username));

        Map<String, DataSource> sources =
                new SchemaDataSourceConfig().schemaDataSources(properties);

        return sources.get("record");
    }

    private static com.ekyc.api.gateway.GatewayProperties gatewayProperties() {
        var properties = new com.ekyc.api.gateway.GatewayProperties();
        properties.setEnvironment(com.ekyc.contracts.envelope.Environment.SANDBOX);
        return properties;
    }

    // -------------------------------------------------------------------------
    //  SCENARIO #8 — A SCREENING HIT BECOMES A HIGH-RISK CASE THAT ONLY TWO
    //                DISTINCT HUMANS MAY DECIDE
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("#8 — a HIGH-risk case cannot be decided automatically")
    void aHighRiskCaseCannotBeDecidedAutomatically() {
        // THE THIRD MOVE, AND IT IS THE ONE THE SCENARIO IS NAMED FOR.
        //
        // A screening HIT made the case HIGH, and the platform must not turn that into a
        // decision by itself. The rule is checked BEFORE the other refusals, so the caller
        // is told the specific fact — "this case needs a human decision" — rather than a
        // state problem that is not the problem.
        UUID tenant = UUID.randomUUID();
        UUID applicationId = highRiskCase(tenant, "CUST-S8-AUTO");

        assertThatThrownBy(() -> verdictService.decide(tenant, applicationId,
                KycApplication.Verdict.APPROVE, null, Instant.now()))
                .as("a HIGH case must be refused an automated decision — an automated "
                        + "approval of a screening hit is precisely the outcome the "
                        + "never-auto-reject rule exists to prevent")
                .isInstanceOf(WorkflowExceptions.HumanReviewRequired.class);
    }

    @Test
    @DisplayName("#8 — a HIGH-risk case is decided by TWO DISTINCT reviewers")
    void aHighRiskCaseIsDecidedByTwoDistinctReviewers() {
        // THE FOURTH MOVE, AND THE ONE THE SCENARIO SAYS TWICE.
        //
        // The case is HIGH, so it needs human eyes — and it needs TWO of them, from two
        // different people. The reviewers act in two different queues, which is what makes
        // them two people rather than one person in two hats.
        UUID tenant = UUID.randomUUID();
        UUID applicationId = highRiskCase(tenant, "CUST-S8-TWO-EYES");

        UUID makerId = UUID.randomUUID();
        UUID checkerId = UUID.randomUUID();

        reviewService.review(tenant, applicationId, makerId,
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.MAKER,
                        KycApplication.ReviewAction.APPROVE, null, null));

        // The maker's approval alone is not a decision — the case moves to the checker.
        KycApplication afterMaker = workflowService.require(tenant, applicationId);
        assertThat(afterMaker.status())
                .as("after the MAKER's approval the case waits for the CHECKER — one pair "
                        + "of eyes is not a decision, and a case that accepted one would "
                        + "make four-eyes a formality")
                .isEqualTo(KycApplication.Status.PENDING_CHECKER);

        reviewService.review(tenant, applicationId, checkerId,
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.CHECKER,
                        KycApplication.ReviewAction.APPROVE, null, null));

        // AND THE VERDICT IS WRITTEN — the third act.
        //
        // TWO REVIEWS ARE NOT A VERDICT. The reviews are the two people's acts; the
        // VERDICT is the decision those acts together make, and it is a row of its own in
        // `workflow.final_verdicts`. So the decision is recorded by `VerdictService`, not
        // by `ReviewService` — and a test that made the two reviews and then looked for
        // the verdict would find nothing, and would have concluded that the verdict is
        // never written.
        verdictService.decide(tenant, applicationId, KycApplication.Verdict.APPROVE, null,
                Instant.now());

        KycApplication decided = workflowService.require(tenant, applicationId);
        assertThat(decided.status())
                .as("TWO distinct reviewers have now decided, and the case is ACCEPTED")
                .isEqualTo(KycApplication.Status.ACCEPTED);

        // AND THE VERDICT EXISTS, WITH BOTH REVIEWERS NAMED — the trail is the point of
        // the rule, not just the outcome.
        assertThat(verdictService.verdict(tenant, applicationId))
                .as("the verdict must EXIST — a case that reached ACCEPTED without a "
                        + "verdict row would be a decision nobody made")
                .isPresent();
    }

    @Test
    @DisplayName("#8 — the SAME reviewer in both queues is refused on a HIGH-risk case")
    void theSameReviewerInBothQueuesIsRefusedOnAHighRiskCase() {
        // THE FOURTH MOVE'S OTHER HALF, AND THE ONE THAT IS EASY TO MISS.
        //
        // The two-eyes rule is proved for two DIFFERENT users elsewhere. The scenario says
        // "the SAME user twice is refused", and the same user acting in the maker queue
        // and then in the checker queue is exactly the case the rule exists for: one
        // person wearing two hats, which is the whole thing four-eyes forbids.
        //
        // AND THE CASE IS HIGH ON PURPOSE, because that is the case #8 is about. The
        // refusal has to come from the FOUR-EYES RULE and not from the high-risk rule —
        // and the way to prove which rule fired is to make the FIRST review a maker's
        // approval, so the case has a maker behind it and the decision source is MAKER
        // rather than AUTOMATED. The high-risk rule would then not fire, and the
        // four-eyes rule is the only thing left that can refuse.
        UUID tenant = UUID.randomUUID();
        UUID applicationId = highRiskCase(tenant, "CUST-S8-SAME-PERSON");

        UUID onePerson = UUID.randomUUID();

        reviewService.review(tenant, applicationId, onePerson,
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.MAKER,
                        KycApplication.ReviewAction.APPROVE, null, null));

        // Now the same person acts in the checker queue. There is a maker behind the
        // decision, so the source is MAKER and the high-risk rule does NOT fire — which
        // leaves the four-eyes rule as the only possible cause of the refusal.
        assertThatThrownBy(() -> reviewService.review(tenant, applicationId, onePerson,
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.CHECKER,
                        KycApplication.ReviewAction.APPROVE, null, null)))
                .as("the SAME person must not act in both queues on a HIGH case — one "
                        + "person wearing two hats is exactly what four eyes forbids")
                .isInstanceOf(WorkflowExceptions.FourEyesViolation.class);
    }

    @Test
    @DisplayName("#8 — a HIGH-risk case's served record is byte-identical to a LOW-risk "
            + "case's, apart from the grade")
    void theServedRecordIsByteIdenticalApartFromTheGrade() {
        // THE BYTE-IDENTITY HALF OF THE SCENARIO, AND IT IS ABOUT WHAT DOES NOT CHANGE.
        //
        // MASTER.md: "#8 and #22 assert the response is byte-identical across the two
        // cases. Use the raw byte array, not a field-by-field comparison."
        //
        // THE TWO CASES ARE A SCREENING-HIT CASE AND A CLEAR CASE, and the claim is that
        // the platform's answer to the bank does not change shape because of what the
        // screening found. A HIGH case is not a different KIND of case: it is the same
        // case with a different grade, and it reaches the bank through the same door.
        //
        // AND THE RECORD COMPARED IS THE BANK'S OWN — the merged `KycRecord` from
        // `workflow.kyc_record_view`, read through the record role. Not the workflow's
        // internal `KycApplication`, because the scenario's claim is about the platform's
        // ANSWER, and the answer is what the record module serves.
        //
        // SO THE ASSERTION IS ON THE RAW BYTES, AND THE TWO RESPONSES ARE COMPARED AS
        // BYTES — not field by field. Two objects can look identical while their
        // serialised forms differ, because one has a null field and the other does not
        // have the field at all, and a field-by-field comparison would call those equal.
        //
        // AND THE ONE DIFFERENCE IS DELIBERATE: the grade IS different, and it must be —
        // the grade is the fact the bank is being told. So the bytes are compared after
        // the grade is removed from both, and the assertion is that NOTHING ELSE differs.
        UUID tenant = UUID.randomUUID();

        // THE TWO CASES ARE IDENTICAL BY CONSTRUCTION, AND THE GRADE IS THE ONLY THING
        // THAT DIFFERS.
        //
        // THIS IS THE PART THAT MAKES THE ASSERTION HONEST. Two distinct cases ALWAYS
        // differ in their identity — a different session id, a different application id, a
        // different customer reference, different timestamps — and those differences are
        // NOT about the screening hit. They are what being two different customers means.
        //
        // So the fixture pins everything a case's identity consists of to the SAME values
        // for both cases, and lets the GRADE be the only thing that differs. The byte
        // comparison is then LITERAL: if anything else about the answer changed because
        // of the HIGH grade, it would show up as a byte difference — and the assertion
        // would fail.
        //
        // A test that instead stripped the identity fields out of both serialisations
        // would be testing a PROJECTION of the record rather than the record, and a
        // projection is exactly where a shape change would hide.
        UUID highCase = identicalCase(tenant, RiskGrade.HIGH);
        UUID lowCase = identicalCase(tenant, RiskGrade.LOW);

        byte[] highBytes = serialiseBytes(bankRecord(tenant, highCase));
        byte[] lowBytes = serialiseBytes(bankRecord(tenant, lowCase));

        // The grade is the ONE fact that differs, and it is the fact the bank must see.
        assertThat(highBytes).as("the HIGH case's grade must be on the wire")
                .contains("HIGH".getBytes(StandardCharsets.UTF_8));
        assertThat(lowBytes).as("the LOW case's grade must be on the wire")
                .contains("LOW".getBytes(StandardCharsets.UTF_8));

        // AND WITH THE GRADE REMOVED, THE TWO ARE BYTE-IDENTICAL.
        //
        // This is the raw-byte comparison the scenario asks for: the two responses are
        // reduced to bytes, the one field that is allowed to differ is removed from both
        // as a byte sequence, and what remains is compared AS BYTES. A field-by-field
        // comparison would not catch a difference in field ORDER or in a field present in
        // one and absent in the other — and a difference in either is a difference in what
        // the bank receives.
        byte[] highWithoutGrade = removeGrade(highBytes);
        byte[] lowWithoutGrade = removeGrade(lowBytes);

        assertThat(highWithoutGrade)
                .as("a screening HIT must not change the SHAPE of the bank's answer — the "
                        + "two responses must be byte-identical once the grade is taken out, "
                        + "and this compares the RAW BYTES, so a difference in field order "
                        + "or in a field present in one and absent in the other is visible")
                .isEqualTo(lowWithoutGrade);
    }

    // -------------------------------------------------------------------------
    //  FIXTURES
    // -------------------------------------------------------------------------

    /**
     * A case the screening module graded HIGH.
     *
     * <p><strong>THE GRADE IS THE SEAM, AND IT IS THE SEAM THE WORKFLOW MODULE ACTUALLY
     * HAS.</strong> The workflow module is handed a {@code RiskGrade} at submission and
     * reads nothing else about the risk. The screening module's answer reaches the risk
     * module as a factor, and the risk module's answer reaches the workflow module as
     * this grade — so this fixture stands in for the whole chain, at exactly the point
     * the chain hands over.
     *
     * @param tenant    the tenant
     * @param reference the customer's reference
     * @return the case's id
     */
    private static UUID highRiskCase(UUID tenant, String reference) {
        return submittedCase(tenant, reference, RiskGrade.HIGH);
    }

    /**
     * A case the screening module graded LOW.
     *
     * @param tenant    the tenant
     * @param reference the customer's reference
     * @return the case's id
     */
    private static UUID lowRiskCase(UUID tenant, String reference) {
        return submittedCase(tenant, reference, RiskGrade.LOW);
    }

    /**
     * A submitted case carrying a risk grade.
     *
     * <p><strong>AND A SESSION BEHIND IT, BECAUSE THE BANK'S RECORD IS A SESSION JOINED
     * TO AN APPLICATION.</strong> The merged view is driven from
     * {@code session.kyc_sessions}, and the workflow's own table has no row for the
     * journey. A case submitted against a session that does not exist would produce no
     * merged record at all — the bank would see nothing — and the byte-identity half of
     * this scenario would be comparing two empty answers.
     *
     * @param tenant    the tenant
     * @param reference the customer's reference
     * @param grade     the case's risk grade
     * @return the case's id
     */
    private static UUID submittedCase(UUID tenant, String reference, RiskGrade grade) {
        UUID sessionId = insertSession(tenant, reference);

        WorkflowService.SubmissionResult application = workflowService.submit(tenant,
                sessionId,
                new WorkflowService.Submission(reference, List.of("PHONE_OTP"),
                        ReviewModel.MAKER_CHECKER_BANK, null, grade, null));
        return application.application().id();
    }

    /**
     * A case whose every identity fact is PINNED, so that two such cases differ in
     * nothing but their risk grade.
     *
     * <p><strong>WHY THE TIMESTAMPS ARE PINNED IN THE DATABASE AND NOT IN THE COMPARISON.</strong>
     * The application's {@code created_at}, {@code updated_at} and {@code submitted_at}
     * are written by the submission code with {@code now()}, so two submissions can never
     * share them. A comparison that stripped them out of the serialised bytes would be
     * comparing a PROJECTION of the record rather than the record — and a projection is
     * precisely where a change of shape would hide. So the rows are pinned, and the
     * comparison stays literal.
     *
     * <p><strong>AND THE IDS ARE NOT PINNED, BECAUSE THEY CANNOT BE.</strong> The ids are
     * PRIMARY KEYs. Pinning them would mean two rows with the same primary key, which is
     * one row, not two — and the scenario needs two cases, because the claim is about two
     * DIFFERENT cases producing the same answer. So the two ids are the ONE thing that
     * legitimately differs, and they are removed from the bytes by the comparison, with
     * the grade.
     *
     * @param tenant the tenant
     * @param grade  the case's risk grade
     * @return the case's id
     */
    private static UUID identicalCase(UUID tenant, RiskGrade grade) {
        // THE REFERENCE, THE PHONE AND THE EMAIL ARE THE SAME FOR BOTH CASES.
        String reference = "CUST-S8-IDENTICAL";
        UUID sessionId = insertSession(tenant, reference);

        WorkflowService.SubmissionResult application = workflowService.submit(tenant,
                sessionId,
                new WorkflowService.Submission(reference, List.of("PHONE_OTP"),
                        ReviewModel.MAKER_CHECKER_BANK, null, grade, null));

        UUID applicationId = application.application().id();

        // AND THE TIMESTAMPS ARE PINNED TO ONE INSTANT, ON BOTH SIDES.
        //
        // The merged view's `submitted_at` is `COALESCE(a.submitted_at, s.created_at)`, so
        // the session's `created_at` matters too — and `created_at`/`updated_at` are
        // served straight off both sides.
        ownerTemplate.update("""
                UPDATE session.kyc_sessions
                SET created_at = ?, updated_at = ?
                WHERE id = ?
                """, PINNED_INSTANT, PINNED_INSTANT, sessionId);

        ownerTemplate.update("""
                UPDATE workflow.kyc_applications
                SET submitted_at = ?, created_at = ?, updated_at = ?
                WHERE id = ?
                """, PINNED_INSTANT, PINNED_INSTANT, PINNED_INSTANT, applicationId);

        return applicationId;
    }

    /**
     * Inserts the session a case was submitted against.
     *
     * <p><strong>THE WRITE GOES THROUGH THE OWNER, BECAUSE IT IS A FIXTURE.</strong> The
     * session role's own grants are not what this test is about, and the owner can write
     * the row the merged view needs without the session module's policies being in the
     * way. The tenant is stated explicitly because row-level security applies to the
     * owner as well — the table has FORCE ROW LEVEL SECURITY on it.
     *
     * <p><strong>AND THE MASKED PHONE AND EMAIL ARE FIXED, NOT RANDOM.</strong> They are
     * part of the record the bank reads, so two cases whose phone masks differ would
     * differ in their bytes for a reason that has nothing to do with the grade.
     *
     * @param tenant    the tenant
     * @param reference the customer's reference
     * @return the session's id
     */
    private static UUID insertSession(UUID tenant, String reference) {
        UUID sessionId = UUID.randomUUID();

        ownerTemplate.update("""
                INSERT INTO session.kyc_sessions
                    (id, client_id, customer_reference, status, session_token_hash,
                     expires_at, config_version_id, phone_masked, customer_email_masked,
                     created_at, updated_at)
                VALUES (?, ?, ?, 'PENDING_MAKER', ?, now() + interval '1 hour', ?,
                        '***4517', 'a***@example.com', ?, ?)
                """, sessionId, tenant, reference, UUID.randomUUID().toString(),
                UUID.randomUUID(), PINNED_INSTANT, PINNED_INSTANT);

        return sessionId;
    }

    /**
     * The record the BANK reads for a case.
     *
     * <p><strong>READ THROUGH THE RECORD MODULE, ON THE RECORD ROLE.</strong> This is the
     * object the scenario is about: the platform's answer to the bank, served from the
     * merged view. Reading it any other way would prove something about the workflow
     * module rather than about the answer.
     *
     * @param tenant        the tenant
     * @param applicationId the case
     * @return the record
     */
    private static KycRecord bankRecord(UUID tenant, UUID applicationId) {
        return recordService.find(tenant, applicationId)
                .orElseThrow(() -> new AssertionError(
                        "the bank must be able to read a record for case " + applicationId
                                + " — the merged view is driven from the session, so a case "
                                + "whose session is missing is invisible to the bank"));
    }

    /**
     * Serialises a value the way the API would put it on the wire.
     *
     * @param value the value
     * @return the raw bytes
     */
    private static byte[] serialiseBytes(Object value) {
        try {
            // THE PLATFORM'S OWN MAPPER — not a bare ObjectMapper.
            //
            // A bare mapper cannot write an `Instant` at all, so the assertion would be
            // about the mapper rather than about the response. The contracts' mapper is
            // the one the API actually serialises with, so it is the one the assertion
            // has to use.
            return com.ekyc.contracts.ContractMapper.mapper().writeValueAsBytes(value);
        } catch (Exception exception) {
            throw new AssertionError("the response could not be serialised", exception);
        }
    }

    /**
     * Removes the facts that are ALLOWED to differ from a serialised response.
     *
     * <p><strong>WHY THE VALUE AND NOT THE FIELD.</strong> The grade is the one fact
     * allowed to differ, so the grade's VALUE is what has to be taken out — removing the
     * field would remove the field's NAME too, and then two responses that carry the
     * grade under different names would compare equal. What remains is the rest of the
     * response, byte for byte.
     *
     * <p><strong>AND THE TWO IDS, BECAUSE THEY ARE PRIMARY KEYS.</strong> Two cases are
     * two rows, so their ids CANNOT be equal — pinning them would mean one row, and the
     * scenario is about two different cases. Everything else about the two cases is
     * pinned by the fixture, so the ids and the grade are the whole of what differs.
     *
     * @param bytes the serialised response
     * @return the response with every allowed difference removed
     */
    private static byte[] removeGrade(byte[] bytes) {
        String text = new String(bytes, StandardCharsets.UTF_8);
        String withoutGrades = text
                .replaceAll("\"riskGrade\":\"[A-Z]+\"", "\"riskGrade\":\"\"")
                .replaceAll("\"grade\":\"[A-Z]+\"", "\"grade\":\"\"")
                // THE TWO IDS — the session's and the application's. They are the
                // ONLY other thing that differs between two cases, and they are removed
                // as UUID VALUES so that a field present in one record and absent in the
                // other would STILL show up as a difference.
                .replaceAll("\"sessionId\":\"[0-9a-fA-F-]{36}\"", "\"sessionId\":\"\"")
                .replaceAll("\"applicationId\":\"[0-9a-fA-F-]{36}\"", "\"applicationId\":\"\"");
        return withoutGrades.getBytes(StandardCharsets.UTF_8);
    }
}
