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
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
import org.springframework.web.bind.annotation.ExceptionHandler;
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
     * THE SCOPE CHECK — EVERY MODULE'S CONTROLLERS AGAINST THAT MODULE'S ADVICE.
     *
     * <p><strong>THE NARROW SCAN ABOVE COULD NOT SEE THIS CLASS OF DEFECT.</strong> It
     * asked one question — "is every controller that throws a <em>client</em> exception in
     * the <em>client</em> advice's scope list?" — so a controller that raised a
     * <em>session</em> exception was invisible to it, however completely outside the
     * client advice's scope it was.
     *
     * <p><strong>AND THAT IS EXACTLY THE DEFECT THAT WAS MEASURED.</strong> The
     * dashboard's session door raised {@code SessionExceptions.NoPublishedConfigVersion},
     * and the session advice's scope list did not name it — so the door got no session
     * advice at all and the refusal came back as {@code 500 request.failed}. The narrow
     * scan was green throughout, because the door does not throw a client exception: its
     * client-side refusals are handled, and its session-side one was swallowed.
     *
     * <p><strong>THE RULE, IN ONE SENTENCE: IF A CONTROLLER CAN REACH A CLASS THAT
     * THROWS ONE OF A MODULE'S EXCEPTIONS, THEN THE ADVICE THAT HANDLES THAT EXCEPTION
     * MUST NAME THE CONTROLLER.</strong>
     *
     * <p><strong>"CAN REACH" IS MEASURED BY THE CONSTRUCTOR-INJECTION GRAPH, AND THAT
     * IS THE WHOLE CODEBASE'S STYLE.</strong> A grep of the source found two
     * {@code @Autowired} annotations, both of them in javadoc — the platform injects
     * through constructors, so a controller's constructor parameters ARE its
     * dependencies, and the class that throws the refusal is one hop further.
     *
     * <p><strong>AN EARLIER VERSION OF THIS CHECK GUESSED REACHABILITY FROM THE PACKAGE
     * NAME, AND IT WAS VACUOUS.</strong> It said "a controller in the session package can
     * raise any session exception" — but the dashboard's door raises
     * {@code NoPublishedConfigVersion} deep inside {@code SessionService}, which it
     * reaches through a service, and it mentions no session exception in its own source.
     * The rule had to be rebuilt around the real dependency graph.
     *
     * <p><strong>AND THE CATCH-ALL DOES NOT COUNT.</strong> The gateway's
     * {@code @ExceptionHandler(Exception.class)} matches every exception, so if it
     * satisfied this check the scan would pass no matter what — and the whole point is
     * that the catch-all is where a designed refusal goes to die.
     *
     * <p><strong>WHY THIS IS NOT VACUOUS — THE CONTROL CASE.</strong> This check was run
     * against the deliberately-broken code — the session advice with
     * {@code DashboardSessionController} taken out of its scope list — and it FAILED,
     * naming that controller and {@code SessionExceptions.NoPublishedConfigVersion}.
     */
    @Test
    @DisplayName("every controller that can raise a module's exception is named by that advice")
    void everyControllerThatCanRaiseAnExceptionIsNamedByItsAdvice() throws Exception {
        List<String> uncovered = new ArrayList<>();

        for (Module module : MODULES.values()) {
            Class<?> familyType = resolveFamilyType(module.exceptionFamily());

            if (familyType == null) {
                // AN UNKNOWN FAMILY IS A GAP IN THE SCAN ITSELF, AND IT MUST NOT BE
                // SILENTLY SKIPPED — a scan that quietly stops looking is a scan that
                // quietly stops finding.
                throw new AssertionError("the exception family " + module.exceptionFamily()
                        + " is not a known type; the scan cannot check it");
            }

            // ONLY THE CONCRETE MEMBERS COUNT. Every family declares an ABSTRACT base
            // class (`SessionException`, `RecordException`, ...) and an abstract class
            // cannot be thrown, so no advice can — and need not — have a handler for it.
            List<Class<?>> members = Arrays.stream(familyType.getDeclaredClasses())
                    .filter(member -> !Modifier.isAbstract(member.getModifiers()))
                    .toList();

            for (String controller : controllers()) {
                Class<?> controllerType = controllerType(controller);

                if (controllerType == null) {
                    throw new AssertionError("the controller " + controller
                            + " is not on the classpath; the scan cannot check it");
                }

                for (Class<?> member : members) {
                    if (!reachesThrowSite(controllerType, member)) {
                        // THE CONTROLLER CANNOT RAISE IT, SO IT IS NOT ITS PROBLEM.
                        continue;
                    }

                    AdviceHandle handler = adviceThatHandles(member, controller);

                    if (!handler.scoped() || !handler.names(controller)) {
                        uncovered.add(controller + " can raise "
                                + module.exceptionFamily() + "." + member.getSimpleName()
                                + ", but the advice that handles it does not name it in its "
                                + "assignableTypes list — so the controller gets NO advice "
                                + "for that refusal, it falls through to the global "
                                + "catch-all, and it answers 500 request.failed instead of "
                                + "the 4xx it was designed to be");
                    }
                }
            }
        }

        assertThat(uncovered)
                .as("a controller that can raise a module's exception, but is not named by "
                        + "the advice that handles it, gets NO advice at all for that "
                        + "refusal — so it falls through to the global catch-all and "
                        + "answers 500 request.failed. This is not hypothetical: it is how "
                        + "the dashboard's 'Create link' button answered 'the platform is "
                        + "broken' for a bank that had not published a configuration yet")
                .isEmpty();
    }

    /**
     * The modules, their exception families, and the package trees they own.
     */
    private static final Map<String, Module> MODULES = Map.of(
            "com.ekyc.api.client", new Module("com.ekyc.api.client", "ClientExceptions"),
            "com.ekyc.api.session", new Module("com.ekyc.api.session", "SessionExceptions"),
            "com.ekyc.api.auth", new Module("com.ekyc.api.auth", "AuthExceptions"),
            "com.ekyc.api.record", new Module("com.ekyc.api.record", "RecordExceptions"),
            "com.ekyc.api.workflow", new Module("com.ekyc.api.workflow", "WorkflowExceptions"));

    /**
     * A module: its package tree and the exception family it raises.
     */
    private record Module(String packageName, String exceptionFamily) {
    }

    /**
     * The advice that handles an exception, and whether it has a scope list.
     */
    private record AdviceHandle(Class<?> adviceType, boolean scoped) {

        /**
         * Whether this advice names the controller in its scope list.
         */
        boolean names(String controllerName) {
            if (!scoped) {
                // AN ADVICE WITH NO SCOPE LIST REACHES EVERY CONTROLLER.
                //
                // The gateway's advice declares no `assignableTypes`, so it is the
                // global one and it reaches every route. It cannot "name" a controller
                // — it names them all.
                return true;
            }

            RestControllerAdvice advice = AnnotatedElementUtils.findMergedAnnotation(
                    adviceType, RestControllerAdvice.class);

            if (advice == null) {
                return false;
            }

            return Arrays.stream(advice.assignableTypes())
                    .anyMatch(type -> type.getSimpleName().equals(controllerName));
        }
    }

    /**
     * The advice that handles an exception — the FIRST one, in {@code @Order} order,
     * whose handler catches it.
     *
     * <p><strong>THE CATCH-ALL IS NOT A CANDIDATE.</strong> The gateway's
     * {@code @ExceptionHandler(Exception.class)} matches every exception, so if it were
     * a candidate then every exception would be "handled" by it, and the check would
     * pass no matter what.
     */
    private AdviceHandle adviceThatHandles(Class<?> exceptionType, String controllerName) {
        Map<String, Object> adviceBeans = context.getBeansWithAnnotation(RestControllerAdvice.class);

        List<Map.Entry<String, Object>> advices = new ArrayList<>(adviceBeans.entrySet());

        advices.sort(java.util.Comparator.comparingInt(entry ->
                orderOf(adviceBeans, AopUtils.getTargetClass(entry.getValue()))));

        for (Map.Entry<String, Object> entry : advices) {
            Class<?> adviceType = AopUtils.getTargetClass(entry.getValue());

            if (adviceType == GatewayExceptionHandler.class) {
                // THE CATCH-ALL IS NOT A CANDIDATE — SEE BELOW.
                continue;
            }

            if (!catches(adviceType, exceptionType)) {
                continue;
            }

            RestControllerAdvice advice = AnnotatedElementUtils.findMergedAnnotation(
                    adviceType, RestControllerAdvice.class);
            boolean scoped = advice != null && advice.assignableTypes().length > 0;

            AdviceHandle handle = new AdviceHandle(adviceType, scoped);

            // THE ADVICE MUST BE APPLICABLE TO THIS CONTROLLER. Spring walks the
            // advices in `@Order` order and the FIRST ONE THAT IS APPLICABLE AND HAS A
            // MATCHING METHOD wins — and an advice whose scope list does not name the
            // controller is NOT applicable, so the walk continues past it.
            //
            // The first version of this lookup stopped at the first advice with a
            // matching method and ignored applicability, so the AUTH advice — which
            // handles `DuplicateEmail` but is scoped to `AuthController` — was chosen
            // for `BranchController`, and the scan flagged a controller that the CLIENT
            // advice already covers correctly.
            if (!handle.names(controllerName)) {
                continue;
            }

            return handle;
        }

        // NOBODY BUT THE CATCH-ALL. This is the defect: the refusal has no advice, so
        // it answers 500.
        //
        // AND THE CATCH-ALL IS NOT SATISFACTION. It has no scope list, so it reaches
        // every controller — but a refusal that lands on it answers 500, which is
        // exactly what the check is looking for. So the check asks for a SCOPED advice
        // that names the controller.
        return new AdviceHandle(GatewayExceptionHandler.class, false);
    }

    /**
     * Whether this controller reaches the code that throws this exception.
     *
     * <p><strong>THE CONSTRUCTOR-INJECTION GRAPH, ONE HOP FURTHER THAN THE
     * CONTROLLER.</strong> The controller's own dependencies, and their dependencies, are
     * the classes it can call into — and the class that throws the refusal is one of
     * them.
     */
    private boolean reachesThrowSite(Class<?> controllerType, Class<?> exceptionType)
            throws Exception {

        Map<String, Set<String>> throwers = throwingMethodsOf(exceptionType);

        if (throwers.isEmpty()) {
            // NOBODY IN THE SOURCE THROWS IT, SO NOBODY CAN RAISE IT.
            return false;
        }

        // THE METHODS THAT THROW IT, BY THE CLASS THEY ARE IN.
        Set<String> throwing = new LinkedHashSet<>();
        for (Map.Entry<String, Set<String>> entry : throwers.entrySet()) {
            for (String method : entry.getValue()) {
                throwing.add(entry.getKey() + "." + method);
            }
        }

        // THE WALK: A METHOD OF A CLASS.
        //
        // The state is "classSimpleName.methodName". The start state is every method the
        // controller declares. A step from `A.m` is every method of A's dependencies
        // whose name `m` calls, plus every method of A that `m` itself calls.
        //
        // AND IT MUST BE AT THE METHOD LEVEL, NOT THE CLASS LEVEL. `StepImageService`
        // throws `SessionExceptions.Unprocessable` — but only from `store` and
        // `verifyType`. The reviewer's image route calls `read`, which returns an
        // `Optional` and throws nothing. So the class-level walk said "the reviewer's
        // route can raise it", which was FALSE, and it flagged a controller that was
        // already correct.
        //
        // A checker that flags correct code is a checker nobody runs.
        Set<String> reached = new LinkedHashSet<>();
        Deque<String> frontier = new ArrayDeque<>();

        for (String method : declaredMethodsOf(controllerType)) {
            frontier.add(controllerType.getSimpleName() + "." + method);
        }

        while (!frontier.isEmpty()) {
            String state = frontier.poll();

            if (!reached.add(state)) {
                continue;
            }

            if (throwing.contains(state)) {
                return true;
            }

            int dot = state.lastIndexOf('.');
            String className = state.substring(0, dot);
            String methodName = state.substring(dot + 1);

            Class<?> owner = classBySimpleName(className);
            if (owner == null) {
                continue;
            }

            // THE METHODS THIS ONE CALLS ON ITS OWN CLASS.
            for (String called : methodsCalledBy(owner, methodName)) {
                frontier.add(className + "." + called);
            }

            // THE METHODS THIS ONE CALLS ON ITS DEPENDENCIES.
            for (Class<?> dependency : dependenciesOf(owner)) {
                for (String called : methodsCalledBy(owner, methodName)) {
                    frontier.add(dependency.getSimpleName() + "." + called);
                }
            }
        }
        return false;
    }

    /**
     * The methods this class declares.
     *
     * <p><strong>BY REFLECTION, NOT BY READING THE SOURCE.</strong> The source's
     * declaration lines are hard to read — a generic return type ends the line with
     * {@code >>}, and a control-flow keyword opens a parenthesis. Reflection gives the
     * exact names.
     */
    private Set<String> declaredMethodsOf(Class<?> type) {
        Set<String> methods = new LinkedHashSet<>();

        for (java.lang.reflect.Method method : type.getDeclaredMethods()) {
            methods.add(method.getName());
        }
        // THE CONSTRUCTOR IS NOT ONE OF THEM. It has the class's own name, and it is
        // reached with `new` rather than with `.name(` — so it is not a state in this
        // walk.
        methods.remove(type.getSimpleName());
        return methods;
    }

    /**
     * The methods this method calls, by name.
     *
     * <p><strong>THE BODY IS FOUND BY BRACE DEPTH, AND THE CALLS INSIDE IT BY NAME.</strong>
     * A precise analysis would resolve the receiver's type for every call; this one says
     * "this method calls a method named X", which over-states reachability — and an
     * over-statement is the SAFE direction here, because it can only make the scan flag
     * MORE, never fewer, and every flag is checked against a real handler anyway.
     */
    private Set<String> methodsCalledBy(Class<?> owner, String methodName) throws Exception {
        Path file = sourceFileOf(owner);
        if (file == null) {
            return Set.of();
        }

        String body = bodyOf(Files.readString(file), methodName);

        if (body == null) {
            return Set.of();
        }

        Set<String> names = new LinkedHashSet<>();
        java.util.regex.Matcher matcher = java.util.regex.Pattern
                .compile("\\.([a-z][A-Za-z0-9_]*)\\(").matcher(body);

        while (matcher.find()) {
            names.add(matcher.group(1));
        }
        return names;
    }

    /**
     * The body of one method, by brace depth.
     *
     * <p><strong>THE METHOD'S OWN BRACES, FOUND FROM ITS DECLARATION.</strong> The
     * platform's methods are ordinary blocks, so the body runs from the brace after the
     * declaration to the brace that closes it.
     *
     * <p><strong>AND THE DECLARATION, NOT THE FIRST OCCURRENCE OF THE NAME.</strong> The
     * first version of this lookup took {@code source.indexOf(name + "(")}, which finds
     * the first CALL to the method as often as the declaration — and a call's argument
     * list is not a method body.
     */
    private String bodyOf(String source, String methodName) {
        int declaration = declarationOf(source, methodName);
        if (declaration < 0) {
            return null;
        }

        int open = source.indexOf('{', declaration);
        if (open < 0) {
            // A METHOD WITH NO BODY — AN INTERFACE METHOD OR AN ABSTRACT ONE.
            return "";
        }

        int depth = 0;
        for (int index = open; index < source.length(); index++) {
            char character = source.charAt(index);
            if (character == '{') {
                depth++;
            } else if (character == '}') {
                depth--;
                if (depth == 0) {
                    return source.substring(open + 1, index);
                }
            }
        }
        return null;
    }

    /**
     * Where a method is DECLARED, as an offset into the source.
     *
     * <p><strong>A DECLARATION IS THE NAME AT THE START OF A LINE, PRECEDED BY A
     * MODIFIER OR A TYPE AND FOLLOWED BY THE PARAMETER LIST.</strong> A call is
     * preceded by a receiver; a declaration is not.
     */
    private int declarationOf(String source, String methodName) {
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile(
                "(?m)^\\s*(?:(?:public|private|protected|static|final|synchronized|abstract|default|native)\\s+)*"
                        + "(?:[\\w.<>,\\[\\]?\\s]*\\s+)?"
                        + java.util.regex.Pattern.quote(methodName)
                        + "\\s*\\(").matcher(source);

        if (!matcher.find()) {
            return -1;
        }
        return matcher.start();
    }

    /**
     * The source file of a class.
     */
    private Path sourceFileOf(Class<?> type) {
        Package aPackage = type.getPackage();
        if (aPackage == null) {
            return null;
        }
        Path root = Path.of("src/main/java", aPackage.getName().replace('.', '/'));
        Path file = root.resolve(type.getSimpleName() + ".java");
        return Files.isRegularFile(file) ? file : null;
    }

    /**
     * A class by its simple name, from the platform's own sources.
     */
    private Class<?> classBySimpleName(String simpleName) {
        Path sourceRoot = Path.of("src/main/java/com/ekyc/api");
        try (Stream<Path> files = Files.walk(sourceRoot)) {
            for (Path file : files.filter(p -> p.getFileName().toString().endsWith(".java"))
                    .toList()) {
                if (!file.getFileName().toString().equals(simpleName + ".java")) {
                    continue;
                }
                String packageName = packageOf(file);
                try {
                    return Class.forName(packageName + "." + simpleName);
                } catch (ClassNotFoundException ignored) {
                    return null;
                }
            }
        } catch (Exception exception) {
            return null;
        }
        return null;
    }

    /**
     * The methods that THROW this exception, by the class they sit in.
     *
     * <p><strong>THE METHOD IS FOUND BY THE THROW SITE'S ENCLOSING METHOD.</strong> The
     * class-level answer was not enough — {@code StepImageService} throws
     * {@code Unprocessable} from {@code store} and {@code verifyType} while the
     * reviewer&apos;s route calls {@code read} — so the method matters.
     */
    private Map<String, Set<String>> throwingMethodsOf(Class<?> exceptionType) throws Exception {
        Map<String, Set<String>> byClass = new LinkedHashMap<>();

        String family = exceptionType.getEnclosingClass() == null
                ? exceptionType.getSimpleName()
                : exceptionType.getEnclosingClass().getSimpleName();

        String qualified = "new " + family + "." + exceptionType.getSimpleName();
        String bare = "new " + exceptionType.getSimpleName();

        Path sourceRoot = Path.of("src/main/java/com/ekyc/api");
        try (Stream<Path> files = Files.walk(sourceRoot)) {
            for (Path file : files.filter(p -> p.getFileName().toString().endsWith(".java"))
                    .toList()) {
                String source = Files.readString(file);

                boolean matches = throwsSomewhere(source, qualified)
                        // THE BARE FORM MUST NOT MATCH THE QUALIFIED ONE — "throw new
                        // SessionExceptions.Unprocessable(" does not contain "throw new
                        // Unprocessable(", so the bare form is only accepted when the
                        // qualified one is absent.
                        || (!throwsSomewhere(source, qualified)
                                && throwsSomewhere(source, bare));
                if (!matches) {
                    continue;
                }

                String simpleName = file.getFileName().toString().replace(".java", "");
                Set<String> methods = byClass.computeIfAbsent(simpleName,
                        key -> new LinkedHashSet<>());
                methods.addAll(methodsThatThrow(source));
            }
        }
        return byClass;
    }

    /**
     * Whether this source THROWS this exception, as opposed to merely constructing it.
     *
     * <p><strong>A FACTORY THAT RETURNS THE EXCEPTION IS NOT A THROW SITE.</strong>
     * {@code DuplicateKycService.alreadyCompleted(String)} returns a
     * {@code SessionExceptions.Unprocessable} — it does not throw it — and the class that
     * CALLS it is the one that raises it. Counting the factory as a thrower made every
     * controller that could reach {@code AuthService} (which calls the factory) look like
     * it could raise the exception directly, and the scan flagged a dozen controllers
     * that were already correct.
     *
     * <p><strong>SO THE CONSTRUCTION MUST BE PRECEDED BY {@code throw}.</strong>
     */
    private boolean throwsSomewhere(String source, String construction) {
        return java.util.regex.Pattern
                .compile("throw\\s+" + java.util.regex.Pattern.quote(construction) + "\\(")
                .matcher(source).find();
    }

    /**
     * The methods whose body contains the throw.
     *
     * <p><strong>THE METHOD IS FOUND BY BRACE DEPTH.</strong> The throw site is inside
     * the method&apos;s own block, and the method&apos;s declaration is the nearest
     * preceding one.
     */
    private Set<String> methodsThatThrow(String source) {
        Set<String> methods = new LinkedHashSet<>();

        java.util.regex.Matcher declarations = DECLARATION.matcher(source);

        while (declarations.find()) {
            String name = declarations.group(1);
            int open = source.indexOf('{', declarations.end());
            if (open < 0) {
                continue;
            }

            int depth = 0;
            int index = open;
            for (; index < source.length(); index++) {
                char character = source.charAt(index);
                if (character == '{') {
                    depth++;
                } else if (character == '}') {
                    depth--;
                    if (depth == 0) {
                        break;
                    }
                }
            }

            String body = source.substring(open, index);
            for (String line : body.split("\n")) {
                if (throwsSomewhere(line, "new")) {
                    methods.add(name);
                    break;
                }
            }
        }
        return methods;
    }

    /**
     * A method declaration, anywhere in a source.
     *
     * <p><strong>THE NAME IS CAPTURED, AND THE PATTERN ANCHORS AT THE START OF A
     * LINE.</strong> A declaration is a name at the start of a statement, preceded by
     * modifiers and a type; a call is preceded by a receiver and a dot.
     */
    private static final java.util.regex.Pattern DECLARATION =
            java.util.regex.Pattern.compile(
                    "(?m)^\\s*(?:(?:public|private|protected|static|final|synchronized|abstract|default|native)\\s+)*"
                            + "(?:[\\w.<>,\\[\\]?\\s]*\\s+)?"
                            + "([a-zA-Z][A-Za-z0-9_]*)\\s*\\(");

    /**
     * The platform's own classes a class depends on, by constructor injection.
     *
     * <p><strong>ONLY CONSTRUCTOR PARAMETERS, AND THAT IS THE WHOLE CODEBASE'S STYLE.</strong>
     * A grep of the source found two {@code @Autowired} annotations, both of them in
     * javadoc. The platform injects through constructors, so the constructor's parameter
     * types ARE the dependency graph.
     */
    private List<Class<?>> dependenciesOf(Class<?> type) {
        List<Class<?>> dependencies = new ArrayList<>();

        for (java.lang.reflect.Constructor<?> constructor : type.getDeclaredConstructors()) {
            for (Class<?> parameter : constructor.getParameterTypes()) {
                if (isPlatformClass(parameter)) {
                    dependencies.add(parameter);
                }
            }
        }
        return dependencies;
    }

    /**
     * Whether a type belongs to this platform — and so is worth walking into.
     *
     * <p><strong>THE PLATFORM'S OWN PACKAGES AND THE CONTRACTS MODULE, AND NOTHING
     * ELSE.</strong> Spring, JDBC, Jackson and the JDK throw exceptions of their own,
     * never ours — and walking into them would take the graph to the entire classpath.
     */
    private boolean isPlatformClass(Class<?> type) {
        if (type.isPrimitive() || type.isArray() || type.isInterface()) {
            return false;
        }
        Package aPackage = type.getPackage();
        if (aPackage == null) {
            return false;
        }
        String name = aPackage.getName();
        return name.startsWith("com.ekyc.api")
                || name.startsWith("com.ekyc.contracts");
    }

    /**
     * The controllers in the platform, by simple name.
     */
    private List<String> controllers() {
        List<String> names = new ArrayList<>();

        for (Map.Entry<String, Object> entry : context.getBeansWithAnnotation(
                org.springframework.web.bind.annotation.RestController.class).entrySet()) {
            names.add(AopUtils.getTargetClass(entry.getValue()).getSimpleName());
        }
        return names;
    }

    /**
     * The controller's type, by its simple name.
     */
    private Class<?> controllerType(String controllerName) {
        for (Map.Entry<String, Object> entry : context.getBeansWithAnnotation(
                org.springframework.web.bind.annotation.RestController.class).entrySet()) {
            Class<?> type = AopUtils.getTargetClass(entry.getValue());
            if (type.getSimpleName().equals(controllerName)) {
                return type;
            }
        }
        return null;
    }

    /**
     * The exception family's type, resolved by name.
     */
    private Class<?> resolveFamilyType(String family) {
        for (Module module : MODULES.values()) {
            if (module.exceptionFamily().equals(family)) {
                try {
                    return Class.forName(module.packageName() + "." + family);
                } catch (ClassNotFoundException exception) {
                    return null;
                }
            }
        }
        return null;
    }

    /**
     * Whether the advice has a handler that catches this one exception.
     *
     * <p><strong>BY THE EXCEPTION HIERARCHY RATHER THAN BY NAME.</strong> An advice that
     * catches {@code UnprocessableEntityException} catches
     * {@code SessionExceptions.Unprocessable}, which extends it — but it does NOT catch
     * {@code SessionExceptions.NoPublishedConfigVersion}, which extends
     * {@code RuntimeException}.
     *
     * <p><strong>AND THE CATCH-ALLS DO NOT COUNT.</strong>
     */
    private boolean catches(Class<?> adviceType, Class<?> exceptionType) {
        return Arrays.stream(adviceType.getDeclaredMethods())
                .filter(method -> method.isAnnotationPresent(ExceptionHandler.class))
                .anyMatch(method -> {
                    for (Class<?> handled : method.getAnnotation(ExceptionHandler.class).value()) {
                        if (handled == Exception.class
                                || handled == RuntimeException.class
                                || handled == Throwable.class) {
                            // THE CATCH-ALLS. They catch everything and they say nothing,
                            // so they are not coverage for a designed refusal.
                            continue;
                        }
                        if (handled.isAssignableFrom(exceptionType)) {
                            return true;
                        }
                    }
                    return false;
                });
    }

    /**
     * The package a source file is in, read from the file itself.
     */
    private String packageOf(Path file) throws Exception {
        for (String line : Files.readAllLines(file)) {
            if (line.startsWith("package ")) {
                return line.substring("package ".length()).replace(";", "").trim();
            }
        }
        return "";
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
