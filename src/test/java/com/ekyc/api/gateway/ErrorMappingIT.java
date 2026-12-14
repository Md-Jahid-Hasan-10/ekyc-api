package com.ekyc.api.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.api.common.IntegrationTestSecrets;
import com.ekyc.api.client.ClientExceptionHandler;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.ApplicationContext;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import com.ekyc.api.common.RedisTestContainer;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * Proves that a module's designed refusal survives the platform's own exception handling.
 *
 * <p><strong>WHY THIS TEST EXISTS, AND WHY IT HAD TO BE AN INTEGRATION TEST.</strong>
 *
 * <p>The task 10.6 security scan measured this, on the running service:
 *
 * <pre>
 *   GET /api/v1/kyc-records/{id}     for a record that does not exist
 *       ->  HTTP 500  internal.error       (designed: 404 record.not_found)
 *
 *   GET /api/v1/kyc-records?status=NONSENSE
 *       ->  HTTP 500  internal.error       (designed: 422, naming the legal values)
 * </pre>
 *
 * <p><strong>THE EXISTING UNIT TEST COULD NOT HAVE CAUGHT IT, AND IT IS NOT A MATTER OF
 * COVERAGE.</strong> {@code GatewayExceptionHandlerTest} calls the handler methods
 * <em>directly</em>:
 *
 * <pre>
 *   ResponseEntity&lt;ApiResponse&lt;Void&gt;&gt; response =
 *           handler.handleNotFound(exception, request);
 * </pre>
 *
 * <p>That proves the handler <strong>builds</strong> a 404. It proves nothing about whether
 * the handler is ever <strong>reached</strong>.
 *
 * <p><strong>THE ROOT CAUSE.</strong> There are seven {@code @RestControllerAdvice} classes.
 * Spring's {@code ExceptionHandlerExceptionResolver} walks them in {@code @Order} order and
 * <strong>the first advice with a matching method wins</strong>. Exception-type specificity
 * is consulted <em>within</em> one advice and <strong>not</strong> across advice beans. The
 * global {@code GatewayExceptionHandler} holds an {@code @ExceptionHandler(Exception.class)},
 * which matches every exception — so with no explicit order it could be reached first and
 * swallow every module's refusal.
 *
 * <p><strong>SO THE ONLY WAY TO TEST THIS IS THROUGH THE DISPATCHER.</strong> A request must
 * travel the whole chain — filter, security chain, dispatcher, advice — and the status that
 * comes back is the thing that matters. Every test here goes over real HTTP.
 *
 * <p><strong>WHAT EACH TEST IS AIMED AT.</strong> Each one exercises a DIFFERENT module's
 * advice, because the defect was not in one advice but in the interaction between all of
 * them. A fix that made only the record module work would pass the first test and fail the
 * rest.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers

@ExtendWith(RedisTestContainer.Extension.class)
class ErrorMappingIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    @DynamicPropertySource
    static void datasourceProperties(DynamicPropertyRegistry registry) {
        RedisTestContainer.configure(registry);
        registry.add("ekyc.datasources.url", POSTGRES::getJdbcUrl);
        registry.add("ekyc.datasources.owner-username", POSTGRES::getUsername);
        registry.add("ekyc.datasources.owner-password", POSTGRES::getPassword);
        registry.add("ekyc.datasources.owner-usernames.shared", () -> "ekyc_shared_owner");
        registry.add("ekyc.datasources.owner-passwords.shared", () -> "ekyc_local_dev");
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("ekyc.encryption.master-key",
                () -> IntegrationTestSecrets.ENCRYPTION_MASTER_KEY);
    }

    /** The tenant under test. */
    private static final UUID TENANT = UUID.fromString("11111111-1111-1111-1111-111111111111");

    /** A tenant with no published config version and no records. */
    private static final UUID EMPTY_TENANT = UUID.fromString("22222222-2222-2222-2222-222222222222");

    private static final String KEY = "it-error-mapping-key";

    private static final String EMPTY_TENANT_KEY = "it-error-mapping-empty-key";

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private ApplicationContext context;

    /**
     * THE ORDERING CONTRACT, ASSERTED DIRECTLY (D140).
     *
     * <p><strong>WHY THIS TEST EXISTS, GIVEN THAT THE HTTP TESTS BELOW ALREADY COVER THE
     * BEHAVIOUR.</strong> The HTTP tests prove the <em>behaviour</em> — a missing record is a
     * 404, not a 500. They do not all prove the <em>cause</em>, and one of them cannot.
     *
     * <p><strong>THE PROBLEM WAS FOUND BY RUNNING IT, NOT BY REASONING ABOUT IT.</strong>
     * With the global advice's {@code @Order} in place and the <em>client</em> advice's
     * removed, {@code aMissingConfigVersionIsAFourOhFour} stayed <strong>green</strong>. The
     * record and session tests went red. The same defect, answered two different ways,
     * because {@code ControllerAdviceBean.findAnnotatedBeans} sorts with a
     * <strong>stable</strong> sort: advices that compare equal keep their
     * <strong>component-scan registration order</strong>, and {@code com.ekyc.api.client} is
     * scanned before {@code com.ekyc.api.gateway}.
     *
     * <p>So a test that only watches the behaviour would have let a client advice lose its
     * order and never noticed. This test removes the luck: it asserts the <em>invariant</em>
     * rather than one module's outcome.
     *
     * <p><strong>WHAT IT ASSERTS.</strong> Every module advice carries an order that is
     * strictly <em>ahead</em> of the global catch-all, and the catch-all is at the very
     * back. That is the whole fix, stated as a property of the context rather than as six
     * separate accidents.
     */
    @Test
    @DisplayName("every module advice is ordered ahead of the global catch-all")
    void everyModuleAdviceIsOrderedAheadOfTheGlobalCatchAll() {
        Map<String, Object> adviceBeans = context.getBeansWithAnnotation(RestControllerAdvice.class);

        int catchAllOrder = orderOf(adviceBeans, GatewayExceptionHandler.class);

        assertThat(catchAllOrder)
                .as("the global catch-all must be ordered last — it matches EVERY exception")
                .isEqualTo(Ordered.LOWEST_PRECEDENCE);

        List<String> unordered = new ArrayList<>();
        for (Map.Entry<String, Object> entry : adviceBeans.entrySet()) {
            Class<?> type = AopUtils.getTargetClass(entry.getValue());
            if (type == GatewayExceptionHandler.class) {
                continue;
            }
            int order = orderOf(adviceBeans, type);
            if (order == Ordered.LOWEST_PRECEDENCE) {
                unordered.add(type.getSimpleName());
            }
        }

        assertThat(unordered)
                .as("a module advice with NO order ties with the catch-all, and the tie-break "
                        + "is the component-scan order — so whether the module's refusal "
                        + "survives depends on which package its module lives in. Every "
                        + "module advice must carry an explicit order instead.")
                .isEmpty();
    }

    /**
     * The order Spring sees for one advice bean.
     *
     * <p>Read the way Spring reads it: an explicit {@code @Order}, and otherwise
     * {@code LOWEST_PRECEDENCE}. Reading it any other way would let this test disagree with
     * the container about what the order is.
     */
    private int orderOf(Map<String, Object> adviceBeans, Class<?> type) {
        Object bean = adviceBeans.values().stream()
                .filter(candidate -> AopUtils.getTargetClass(candidate) == type)
                .findFirst()
                .orElseThrow(() -> new AssertionError("no advice bean of type " + type.getName()));

        Integer declared = AnnotatedElementUtils.findMergedAnnotation(bean.getClass(), Order.class) == null
                ? null
                : AnnotatedElementUtils.findMergedAnnotation(bean.getClass(), Order.class).value();

        return declared == null ? Ordered.LOWEST_PRECEDENCE : declared;
    }

    /**
     * THE SCOPE LIST NAMES EVERY CONTROLLER THAT THROWS ONE OF THE CLIENT EXCEPTIONS.
     *
     * <p><strong>WHY THIS TEST EXISTS, GIVEN THAT THE HTTP TESTS ABOVE ALREADY COVER
     * THE BEHAVIOUR.</strong> The HTTP tests prove the <em>behaviour</em> — a missing
     * record is a 404, not a 500. They do not prove the <em>cause</em>, and one of them
     * cannot.
     *
     * <p><strong>THE GAP THIS TEST SEES, MEASURED ON THE RUNNING SERVICE.</strong> The
     * branch controller throws {@code ClientExceptions.NotFound} and
     * {@code ClientExceptions.Unprocessable} by name — it had done so all along, and the
     * client advice had handlers for both. But the advice's {@code assignableTypes} list
     * did not name {@link com.ekyc.api.client.BranchController}, and
     * {@code assignableTypes} is not a filter: it is the advice's <strong>applicability</strong>.
     * A controller that is not named there gets <strong>no advice at all</strong>, so its
     * designed refusal fell through to the global catch-all:
     *
     * <pre>
     *   POST /dashboard/v1/client/branches/RB4/close   (a branch that does not exist)
     *       -&gt;  HTTP 500  request.failed   (designed: 404 client.not_found)
     * </pre>
     *
     * <p><strong>WHY A BEHAVIOUR TEST ALONE COULD NOT CATCH THE REGRESSION.</strong> The
     * exception was correct and the handler was correct. What was wrong was a list of
     * class names — and a list can lose an entry with nothing else changing. So this test
     * asserts the <em>invariant</em>: every controller that throws a client exception is
     * named in the advice that handles it. That way the next controller added to the
     * module cannot be forgotten, and the check does not depend on somebody remembering
     * to write a behavioural test for every route.
     *
     * <p><strong>AND IT WORKS BY SEARCHING THE SOURCE, NOT BY A HARD-CODED LIST.</strong> A
     * hard-coded list of controllers would be the same list, spelled in a second place,
     * with the same forgetting problem — so this test finds the controllers itself and
     * fails with the NAME of the one that is missing.
     */
    @Test
    @DisplayName("every controller that throws a client exception is in the advice's scope list")
    void everyControllerThatThrowsAClientExceptionIsInTheScopeList() throws Exception {
        // THE WHOLE SOURCE TREE, NOT ONE PACKAGE.
        //
        // The scan used to read only `com/ekyc/api/client`, which meant a controller
        // OUTSIDE that package could throw a client exception and never be found. The
        // dashboard's session door does exactly that — it lives in `session/dashboard` and
        // refuses a missing staff token and an unacceptable customer reference by name —
        // and it was answered `500 internal.error` rather than the 422 it was designed
        // for, with nothing in the suite to notice.
        //
        // A scan that only covers the package the advice happens to live in is a scan
        // with a hole in it the shape of the package boundary.
        Path sourceRoot = Path.of("src/main/java/com/ekyc/api");
        assertThat(Files.isDirectory(sourceRoot))
                .as("the source root must be reachable for this check to mean anything")
                .isTrue();

        List<String> throwingControllers = new ArrayList<>();
        try (Stream<Path> files = Files.walk(sourceRoot)) {
            for (Path file : files.filter(p -> p.getFileName().toString().endsWith("Controller.java"))
                    .toList()) {
                String source = Files.readString(file);
                if (!source.contains("ClientExceptions.")) {
                    continue;
                }
                String controllerName = file.getFileName().toString()
                        .replace(".java", "");
                // The advice names the class, so the file name is the class name.
                if (!scopeListNames(controllerName)) {
                    throwingControllers.add(controllerName);
                }
            }
        }

        assertThat(throwingControllers)
                .as("a controller that throws a client exception but is NOT in the advice's "
                        + "assignableTypes list gets NO advice at all, so its designed "
                        + "refusal falls through to the global catch-all and answers "
                        + "500 internal.error instead of the 404 or 422 it was designed to be")
                .isEmpty();
    }

    /**
     * Whether the client advice's scope list names this controller.
     *
     * <p><strong>WHY IT IS READ FROM THE ANNOTATION AND NOT FROM THE SOURCE TEXT.</strong>
     * The list lives in the annotation, and the annotation is what the container reads.
     * A grep for the class name in the file would also match a mention in a comment or
     * in a javadoc {@code {@link}} — and a javadoc mention is not applicability. Reading
     * the annotation through Spring's own {@code AnnotatedElementUtils} makes the check
     * agree with the container by construction.
     */
    private boolean scopeListNames(String controllerName) {
        RestControllerAdvice advice =
                AnnotatedElementUtils.findMergedAnnotation(ClientExceptionHandler.class,
                        RestControllerAdvice.class);

        assertThat(advice)
                .as("the client advice must carry a scope list to be checked against")
                .isNotNull();

        Class<?>[] types = advice.assignableTypes();

        return Arrays.stream(types)
                .anyMatch(type -> type.getSimpleName().equals(controllerName));
    }

    @BeforeEach
    void seedTheTenants() {
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {

            insertClient(connection, TENANT, "IT Bank");
            insertClient(connection, EMPTY_TENANT, "IT Empty Bank");
            insertApiKey(connection, TENANT, KEY);
            insertApiKey(connection, EMPTY_TENANT, EMPTY_TENANT_KEY);
        } catch (SQLException exception) {
            throw new IllegalStateException("could not seed the tenant fixtures", exception);
        }
    }

    private void insertClient(Connection connection, UUID clientId, String name)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                """
                INSERT INTO client.clients (id, name, environment, contact_email)
                VALUES (?, ?, 'SANDBOX', 'it@bank.test')
                ON CONFLICT (id) DO UPDATE SET name = EXCLUDED.name
                """)) {
            statement.setObject(1, clientId);
            statement.setString(2, name);
            statement.executeUpdate();
        }
    }

    private void insertApiKey(Connection connection, UUID clientId, String plaintextKey)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                """
                INSERT INTO client.api_keys
                    (id, client_id, key_prefix, key_hash, environment, status)
                VALUES (?, ?, ?, ?, 'SANDBOX', 'ACTIVE')
                ON CONFLICT (key_hash) DO UPDATE
                    SET client_id = EXCLUDED.client_id, status = 'ACTIVE'
                """)) {
            statement.setObject(1, UUID.randomUUID());
            statement.setObject(2, clientId);
            statement.setString(3, plaintextKey.substring(0, 12));
            statement.setString(4, ApiKeyResolver.hashKey(plaintextKey));
            statement.executeUpdate();
        }
    }

    private HttpHeaders apiKeyHeaders(String key) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-API-Key", key);
        return headers;
    }

    /**
     * The same headers, plus the content type a JSON endpoint expects.
     *
     * <p>{@code TestRestTemplate} labels a {@code String} body {@code text/plain}, and a
     * JSON endpoint refuses that — which is a <strong>different</strong> refusal from the
     * one these tests are about. The content type has to be stated explicitly, or the
     * request never reaches the service.
     */
    private HttpHeaders jsonHeaders(String key) {
        HttpHeaders headers = apiKeyHeaders(key);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    // -----------------------------------------------------------------------
    //  The record module — the advice that was measurably swallowed.
    // -----------------------------------------------------------------------

    /**
     * A record that does not exist is a 404, and it says so.
     *
     * <p><strong>THIS IS THE TEST THAT FAILS WITHOUT THE FIX.</strong> The
     * {@code RecordExceptionHandler} has always mapped {@code RecordNotFound} to a 404 — but
     * before the fix the request came back <strong>500</strong>, because the global advice
     * swallowed it. The response body asserted here is the one the bank branches on.
     */
    @Test
    @DisplayName("a record that does not exist is a 404 with the record.not_found code")
    void aMissingRecordIsAFourOhFour() {
        ResponseEntity<String> response = rest.exchange(
                "/api/v1/kyc-records/00000000-0000-0000-0000-000000000000",
                HttpMethod.GET,
                new HttpEntity<>(apiKeyHeaders(KEY)),
                String.class);

        assertThat(response.getStatusCode())
                .as("a record that does not exist must not be a platform fault")
                .isEqualTo(HttpStatus.NOT_FOUND);

        assertThat(response.getBody())
                .as("the bank branches on error.code, so the code must be the designed one")
                .contains("record.not_found")
                .doesNotContain(GatewayExceptionHandler.UNMAPPED_FAILURE_CODE)
                .doesNotContain("An unexpected error occurred");
    }

    /**
     * An unknown filter value is a 422 that NAMES the legal values — not a 500.
     *
     * <p><strong>THIS IS THE MORE INTERESTING OF THE TWO, BECAUSE OF WHAT IT LOSES.</strong> The
     * 422's message is *"The status 'NONSENSE' is not one the platform knows. Valid values
     * are: IN_PROGRESS, FAILED, ABANDONED, PENDING_MAKER, PENDING_CHECKER, ACCEPTED,
     * REJECTED."* That message is the whole point of the refusal: it tells a bank integrator
     * exactly which values would have worked.
     *
     * <p>Behind a 500 with a generic message, <strong>that guidance is gone</strong>. A bank
     * that misspelled a status would read "the platform is broken" and file a support ticket
     * instead of fixing its integration.
     */
    @Test
    @DisplayName("an unknown status filter is a 422 that names the legal values")
    void anUnknownStatusFilterIsAFourTwentyTwo() {
        ResponseEntity<String> response = rest.exchange(
                "/api/v1/kyc-records?status=NONSENSE",
                HttpMethod.GET,
                new HttpEntity<>(apiKeyHeaders(KEY)),
                String.class);

        assertThat(response.getStatusCode())
                .as("an unknown filter value is a refusal, not a platform fault")
                .isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);

        assertThat(response.getBody())
                .as("the refusal must NAME the values that would have worked")
                .contains("NONSENSE")
                .contains("PENDING_MAKER")
                .doesNotContain(GatewayExceptionHandler.UNMAPPED_FAILURE_CODE);
    }

    // -----------------------------------------------------------------------
    //  The client module — a DIFFERENT advice, the same interaction.
    // -----------------------------------------------------------------------

    /**
     * A config version that does not exist is a 404.
     *
     * <p><strong>THIS EXERCISES A DIFFERENT ADVICE BEAN FOR THE SAME DEFECT.</strong> If the
     * fix only ordered the record advice ahead of the global one, this test would fail — and
     * that is the point: a fix that makes one module work and leaves the other five broken
     * is not a fix.
     *
     * <p><strong>IT PUBLISHES, BECAUSE THAT IS THE ENDPOINT THAT REACHES THE EXCEPTION.</strong>
     * The client module has no {@code GET /config-versions/{id}} — the only GET is
     * {@code /config-versions/active}, which is a different question (what is published
     * right now) and is answered by the F-05 test below. A GET on
     * {@code /config-versions/{id}} is a <strong>405</strong>, not a 404, and asserting a 404
     * there would be asserting a defect that does not exist.
     *
     * <p>The publish endpoint is the one that raises {@code ClientExceptions.NotFound} for a
     * version that is not there, and it takes no payload — the version is identified by the
     * path — so the request reaches the service rather than failing validation first.
     *
     * <p><strong>AND IT IS NOT, BY ITSELF, A SUFFICIENT CONTROL CASE (D140).</strong> When the
     * client's {@code @Order} was removed with everything else in place, this test stayed
     * <strong>green</strong> — the client's advice won the tie-break by component-scan
     * order, because {@code com.ekyc.api.client} is scanned before
     * {@code com.ekyc.api.gateway}. So this test alone could not tell a working fix from a
     * lucky one. {@link #everyModuleAdviceIsOrderedAheadOfTheGlobalCatchAll()} is the test
     * that can, and it is why that test exists.
     */
    @Test
    @DisplayName("a config version that does not exist is a 404 with the client.not_found code")
    void aMissingConfigVersionIsAFourOhFour() {
        ResponseEntity<String> response = rest.exchange(
                "/api/v1/client/config-versions/00000000-0000-0000-0000-000000000000/publish",
                HttpMethod.POST,
                new HttpEntity<>("", apiKeyHeaders(KEY)),
                String.class);

        assertThat(response.getStatusCode())
                .as("a config version that does not exist must not be a platform fault")
                .isEqualTo(HttpStatus.NOT_FOUND);

        assertThat(response.getBody())
                .contains("client.not_found")
                .doesNotContain(GatewayExceptionHandler.UNMAPPED_FAILURE_CODE);
    }

    // -----------------------------------------------------------------------
    //  The session module — a THIRD advice, and a refusal with a message.
    // -----------------------------------------------------------------------

    /**
     * Starting a journey with no published configuration is a 422, and it says what to do.
     *
     * <p>The session module's advice is {@code SessionExceptionHandler}, which maps
     * {@code NoPublishedConfigVersion} to a 422. Before the fix this came back as a 500,
     * and the message that tells the bank to publish a configuration version was lost.
     */
    @Test
    @DisplayName("a session with no published configuration is a 422, not a 500")
    void aSessionWithNoPublishedConfigIsAFourTwentyTwo() {
        ResponseEntity<String> response = rest.exchange(
                "/api/v1/kyc-sessions",
                HttpMethod.POST,
                new HttpEntity<>("{\"customerReference\":\"ERR-MAP-1\"}",
                        jsonHeaders(KEY)),
                String.class);

        assertThat(response.getStatusCode())
                .as("no published configuration is a refusal with a remedy, not a fault")
                .isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);

        assertThat(response.getBody())
                .doesNotContain(GatewayExceptionHandler.UNMAPPED_FAILURE_CODE)
                .doesNotContain("An unexpected error occurred");
    }

    // -----------------------------------------------------------------------
    //  The 405 — the same defect class, in the global advice itself.
    // -----------------------------------------------------------------------

    /**
     * The wrong HTTP method is a 405, and it carries the {@code Allow} header.
     *
     * <p>{@code GET /verify/v1/resume} was measured answering <strong>500</strong>. The
     * global advice handled the 404 case and not the 405 case, so the wrong-method refusal
     * fell through to its own catch-all — which is the same defect as above, one class
     * higher up.
     */
    @Test
    @DisplayName("the wrong HTTP method is a 405 with an Allow header")
    void theWrongMethodIsAFourOhFive() {
        ResponseEntity<String> response = rest.exchange(
                "/verify/v1/resume",
                HttpMethod.GET,
                new HttpEntity<>(apiKeyHeaders(KEY)),
                String.class);

        assertThat(response.getStatusCode())
                .as("a wrong method is not a platform fault")
                .isEqualTo(HttpStatus.METHOD_NOT_ALLOWED);

        assertThat(response.getHeaders().getFirst("Allow"))
                .as("a 405 without an Allow header tells the caller only that it was wrong")
                .isNotNull()
                .contains("POST");
    }

    // -----------------------------------------------------------------------
    //  The null-payload success — F-05.
    // -----------------------------------------------------------------------

    /**
     * "Do I have a published configuration?" answered with no is a 200, not a 500.
     *
     * <p>The endpoint called {@code ApiResponse.success(null, ...)}, and the envelope
     * <strong>refuses</strong> to carry a null payload — a good invariant — so the refusal
     * became a 500. The endpoint's own contract says the answer may be nothing, so the
     * empty success is the intended shape.
     */
    @Test
    @DisplayName("no published config version is an empty success, not a 500")
    void noPublishedConfigVersionIsAnEmptySuccess() {
        ResponseEntity<String> response = rest.exchange(
                "/api/v1/client/config-versions/active",
                HttpMethod.GET,
                new HttpEntity<>(apiKeyHeaders(EMPTY_TENANT_KEY)),
                String.class);

        assertThat(response.getStatusCode())
                .as("a tenant with no published version is a legitimate answer, not a fault")
                .isEqualTo(HttpStatus.OK);

        assertThat(response.getBody())
                .contains("\"error\":null")
                .doesNotContain(GatewayExceptionHandler.UNMAPPED_FAILURE_CODE);
    }

    // -----------------------------------------------------------------------
    //  The CSP — F-04.
    // -----------------------------------------------------------------------

    /**
     * The filter's strict policy and the interceptor's base policy are the SAME policy.
     *
     * <p><strong>WHY THIS TEST EXISTS.</strong> Two different pieces of code write the
     * Content-Security-Policy: {@code ContentSecurityPolicyFilter} on the way in, for a
     * request whose tenant was never established, and {@code FrameAncestorsInterceptor}
     * inside the dispatcher, for a tenant with no configured origins.
     *
     * <p>They are duplicated rather than shared because the interceptor's constant is
     * private and the two must be independently readable — but duplication without a test
     * is duplication with a drift risk, and the drift would be <strong>invisible</strong>:
     * a request refused by the security chain would carry one policy and a request that
     * reached the dispatcher would carry another, and both would look correct on their own.
     *
     * <p>This test is what makes the duplication safe.
     */
    @Test
    @DisplayName("the filter's strict policy and the interceptor's base policy are the same")
    void theFilterPolicyAndTheInterceptorPolicyAgree() {
        assertThat(ContentSecurityPolicyFilter.STRICT_POLICY)
                .as("a change to one policy that does not change the other means the same "
                        + "request gets two different policies depending on whether the "
                        + "security chain refused it")
                .isEqualTo(FrameAncestorsInterceptor.BASE_POLICY);
    }

    /**
     * The CSP is on the responses the security chain REFUSED, not only on the ones a
     * controller answered.
     *
     * <p>The measured defect was that the CSP was <strong>absent</strong> from every 401 and
     * every 404, because the interceptor that writes it runs inside the dispatcher and a
     * refused request never reaches the dispatcher.
     */
    @Test
    @DisplayName("the CSP is on a 401, which the security chain refuses before the dispatcher")
    void theCspIsOnARefusedRequest() {
        ResponseEntity<String> response = rest.exchange(
                "/api/v1/kyc-records",
                HttpMethod.GET,
                new HttpEntity<>(new HttpHeaders()),
                String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        assertThat(response.getHeaders().getFirst(FrameAncestorsInterceptor.CSP_HEADER))
                .as("the responses an attacker most wants to frame must carry the policy")
                .isNotNull()
                .contains("default-src 'self'")
                .contains("object-src 'none'")
                .contains("base-uri 'self'");
    }

    /**
     * The CSP is on a 404 too.
     *
     * <p>The id is a well-formed UUID on purpose. A non-UUID path segment fails
     * <em>binding</em> before the service is reached, and that is a 400 — a different
     * refusal, and not the one this test is about.
     */
    @Test
    @DisplayName("the CSP is on a 404")
    void theCspIsOnANotFound() {
        ResponseEntity<String> response = rest.exchange(
                "/api/v1/kyc-records/11111111-2222-3333-4444-555555555555",
                HttpMethod.GET,
                new HttpEntity<>(apiKeyHeaders(KEY)),
                String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        assertThat(response.getHeaders().getFirst(FrameAncestorsInterceptor.CSP_HEADER))
                .isNotNull()
                .contains("default-src 'self'");
    }
}
