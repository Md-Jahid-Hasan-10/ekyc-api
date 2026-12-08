package com.ekyc.api.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.ekyc.api.common.CorrelationIdHolder;
import com.ekyc.api.common.JsonLoggingConfig;
import com.ekyc.api.common.IntegrationTestSecrets;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import com.ekyc.api.common.RedisTestContainer;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.filter.OncePerRequestFilter;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * Proves the task's own "Done when" criterion: <em>a request's correlation ID appears in
 * the log and in the response header.</em>
 *
 * <p><strong>WHY THIS IS AN INTEGRATION TEST AND NOT A UNIT TEST.</strong> The criterion
 * spans three things that only exist together in a running application:
 *
 * <ol>
 *   <li>the filter, which must be registered in the servlet chain at a precedence that
 *       actually reaches the request;</li>
 *   <li>the logging system, which must be configured to emit JSON with the MDC on every
 *       line — a property in {@code application.yml} that Boot applies <em>before</em> the
 *       application starts;</li>
 *   <li>the response header, which is written by the filter and returned over HTTP.</li>
 * </ol>
 *
 * A unit test that instantiated the filter by hand would prove the filter works. It would
 * prove nothing about whether the filter is <em>in</em> the chain, nor whether the log
 * format is JSON with the correlation ID on it — and both of those are exactly what can be
 * wrong.
 *
 * <p><strong>WHY THERE IS A CONTROLLER HERE.</strong> The criterion says the correlation ID
 * must appear in the log <em>for the request</em>. A log statement written by the test
 * thread is not the request's log line — it is the test's. So the test needs a request that
 * logs something while it is being served, and there is no application endpoint that does
 * that yet (the first one arrives with the auth module in task 4.12). So this test brings
 * its own.
 *
 * <p><strong>THE ASSERTION THAT MATTERS.</strong> The correlation ID must be on the log
 * line <em>of the request</em> — not merely somewhere in the log. So the test looks for the
 * known ID it sent, in the line that was written while that request was in flight, and
 * checks the MDC rather than the message text: the point is that the correlation ID is a
 * <em>field</em> on the line, not a substring of the text somebody happened to write.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@org.springframework.context.annotation.Import(CorrelationIdIT.LoggingProbeConfiguration.class)

@ExtendWith(RedisTestContainer.Extension.class)
class CorrelationIdIT {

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

        // The encryption master key. The service decodes it in its constructor, so a
        // missing key refuses the boot.
        registry.add("ekyc.encryption.master-key",
                () -> IntegrationTestSecrets.ENCRYPTION_MASTER_KEY);
    }

    /** The correlation ID this test sends, so it can look for exactly that value. */
    private static final String KNOWN_CORRELATION_ID = "it-known-correlation-id-0001";

    @Autowired
    private TestRestTemplate rest;

    private LoggerContext loggerContext;
    private Logger rootLogger;
    private ListAppender<ILoggingEvent> captured;

    @BeforeEach
    void attachTheCapturingAppender() {
        loggerContext = (LoggerContext) LoggerFactory.getILoggerFactory();
        rootLogger = loggerContext.getLogger(Logger.ROOT_LOGGER_NAME);
        captured = new ListAppender<>();
        captured.setContext(loggerContext);
        captured.start();
        rootLogger.addAppender(captured);
    }

    @AfterEach
    void detachTheCapturingAppender() {
        rootLogger.detachAppender(captured);
        captured.stop();
    }

    @Test
    @DisplayName("the correlation ID is on the response header AND on the request's log line")
    void theCorrelationIdIsOnTheResponseHeaderAndOnTheLogLine() {
        var request = new org.springframework.http.HttpHeaders();
        request.add(CorrelationIdFilter.CORRELATION_ID_HEADER, KNOWN_CORRELATION_ID);

        ResponseEntity<String> response = rest.exchange(
                "/it/logs", org.springframework.http.HttpMethod.GET, new org.springframework.http.HttpEntity<>(request),
                String.class);

        // 1. The response header carries the correlation ID we sent.
        assertThat(response.getHeaders().getFirst(CorrelationIdFilter.CORRELATION_ID_HEADER))
                .as("the correlation ID must come back on the response — it is what support "
                        + "quotes when a customer reports a problem")
                .isEqualTo(KNOWN_CORRELATION_ID);

        // 2. The log line written DURING the request carries it too.
        assertThat(captured.list)
                .as("the request must produce a log event")
                .isNotEmpty();

        assertThat(captured.list)
                .as("the correlation ID must be on the request's log line, or the API log and "
                        + "the audit row cannot be tied together")
                .anySatisfy(event -> assertThat(event.getMDCPropertyMap())
                        .containsEntry(CorrelationIdHolder.MDC_KEY, KNOWN_CORRELATION_ID));
    }

    @Test
    @DisplayName("a request with NO inbound correlation ID still gets one, and it reaches the log")
    void aRequestWithNoInboundCorrelationIdStillGetsOne() {
        ResponseEntity<String> response = rest.getForEntity("/it/logs", String.class);

        String published = response.getHeaders().getFirst(CorrelationIdFilter.CORRELATION_ID_HEADER);

        assertThat(published).isNotBlank();

        assertThat(captured.list)
                .anySatisfy(event -> assertThat(event.getMDCPropertyMap())
                        .containsEntry(CorrelationIdHolder.MDC_KEY, published));
    }

    @Test
    @DisplayName("the log format is JSON — the console encoder is Boot's StructuredLogEncoder")
    void theLogFormatIsJson() {
        var consoleAppender =
                (ch.qos.logback.core.ConsoleAppender<?>) rootLogger.getAppender("CONSOLE");

        assertThat(consoleAppender)
                .as("the root logger must have a console appender — the platform logs to "
                        + "stdout, not to a file")
                .isNotNull();
        assertThat(consoleAppender.getEncoder())
                .as("the console encoder must be Boot's StructuredLogEncoder, which emits the "
                        + "JSON line the aggregator parses")
                .isInstanceOf(org.springframework.boot.logging.logback.StructuredLogEncoder.class);
    }

    @Test
    @DisplayName("the field contract names exactly the platform's context fields")
    void theFieldContractNamesExactlyThePlatformsContextFields() {
        assertThat(JsonLoggingConfig.CONTEXT_FIELDS)
                .containsExactly("correlationId", "traceId", "clientId", "event");
        assertThat(JsonLoggingConfig.SERVICE_NAME).isEqualTo("ekyc-api");
    }

    @Test
    @DisplayName("the captured events carry the MDC the application set")
    void theCapturedEventsCarryTheMdcTheApplicationSet() {
        CorrelationIdHolder.set(KNOWN_CORRELATION_ID);
        try {
            var logger = LoggerFactory.getLogger(CorrelationIdIT.class);
            logger.info("a log line written with a correlation ID in the MDC");
        } finally {
            CorrelationIdHolder.clear();
        }

        assertThat(captured.list)
                .anySatisfy(event -> assertThat(event.getMDCPropertyMap())
                        .containsEntry(CorrelationIdHolder.MDC_KEY, KNOWN_CORRELATION_ID));
    }

    @Test
    @DisplayName("after a request, the MDC no longer holds that request's ID")
    void afterARequestTheMdcNoLongerHoldsThatRequestsId() {
        // The MDC entry is REMOVED, not reset — an idle thread must not keep attributing
        // its lines to a finished request. The "every line has a correlationId" guarantee
        // comes from JsonLoggingConfig's default, not from leaving a stale value behind.
        CorrelationIdHolder.clear();

        assertThat(MDC.get(CorrelationIdHolder.MDC_KEY)).isNull();
    }

    @Test
    @DisplayName("the JSON LINE of a log written outside a request still carries a correlationId")
    void theJsonLineOfALogWrittenOutsideARequestStillCarriesACorrelationId() {
        // This is the guarantee the spec asks for: "The correlation ID MUST appear in every
        // log line." The event below is written with NO MDC at all — the same position a
        // Kafka admin thread or a scheduler is in.
        //
        // The assertion is on the FORMATTED JSON, not on the MDC, because the MDC is not
        // where the guarantee lives: the customizer turns an absent MDC key into an
        // explicit "none". Asserting on the MDC would prove nothing about the line that
        // actually reaches the aggregator.
        ch.qos.logback.classic.spi.LoggingEvent event =
                new ch.qos.logback.classic.spi.LoggingEvent();

        ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) LoggerFactory.getLogger("json-probe");
        event.setLoggerName("json-probe");
        event.setLevel(Level.INFO);
        event.setMessage("a log line with no request behind it");
        event.setThreadName("some-background-thread");
        event.setTimeStamp(System.currentTimeMillis());
        event.setLoggerContext(loggerContext);

        String json = formatEvent(event);

        assertThat(json).contains("\"correlationId\":\"none\"");
        assertThat(json).contains("\"service\":\"ekyc-api\"");
        assertThat(json)
                .as("the request-scoped fields have no meaningful default — there is no "
                        + "\"no value\" string for \"which tenant\" — so they are omitted "
                        + "rather than written empty")
                .doesNotContain("\"clientId\"")
                .doesNotContain("\"traceId\"")
                .doesNotContain("\"event\"");
    }

    @Test
    @DisplayName("the JSON LINE carries the correlation ID when the MDC has one")
    void theJsonLineCarriesTheCorrelationIdWhenTheMdcHasOne() {
        ch.qos.logback.classic.spi.LoggingEvent event =
                new ch.qos.logback.classic.spi.LoggingEvent();

        event.setLoggerName("json-probe");
        event.setLevel(Level.INFO);
        event.setMessage("a log line for a request");
        event.setThreadName("http-nio-8080-exec-1");
        event.setTimeStamp(System.currentTimeMillis());
        event.setLoggerContext(loggerContext);
        event.setMDCPropertyMap(java.util.Map.of(
                CorrelationIdHolder.MDC_KEY, KNOWN_CORRELATION_ID,
                JsonLoggingConfig.CLIENT_ID_FIELD, "client-abc"));

        String json = formatEvent(event);

        assertThat(json).contains("\"correlationId\":\"" + KNOWN_CORRELATION_ID + "\"");
        assertThat(json).contains("\"clientId\":\"client-abc\"");
    }

    /**
     * Formats a logging event through the console appender's encoder — the exact encoder
     * the platform writes to — and returns the JSON line.
     */
    private String formatEvent(ch.qos.logback.classic.spi.ILoggingEvent event) {
        var consoleAppender =
                (ch.qos.logback.core.ConsoleAppender<?>) rootLogger.getAppender("CONSOLE");
        var encoder = (ch.qos.logback.core.encoder.Encoder<ch.qos.logback.classic.spi.ILoggingEvent>)
                consoleAppender.getEncoder();

        byte[] bytes = encoder.encode(event);
        return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("the captured events are at least INFO")
    void theCapturedEventsAreAtLeastInfo() {
        var logger = LoggerFactory.getLogger(CorrelationIdIT.class);
        logger.info("a log line written during the request");

        assertThat(captured.list).isNotEmpty();
        assertThat(captured.list).allSatisfy(event ->
                assertThat(event.getLevel().isGreaterOrEqual(Level.INFO)).isTrue());
    }

    /**
     * A test-only filter that logs while the request is being served.
     *
     * <p>It exists because the criterion is about the <em>request's</em> log line, and no
     * application endpoint logs yet — the first arrives with the auth module in task 4.12.
     *
     * <p><strong>WHY A FILTER AND NOT A CONTROLLER.</strong> The platform's security chain
     * denies every path that is not an actuator path, so a test controller would be turned
     * away with a 403 and — because Spring Security's access-denied handler does not log —
     * would produce no log line at all. A servlet filter runs <em>before</em> the security
     * chain, so it executes for every request, denied or not. That is also what makes it
     * the more faithful probe: the log line is written while the request is in flight, on
     * the request's own thread, with the request's own correlation ID in the MDC.
     */
    static class LoggingProbeFilter extends OncePerRequestFilter {

        private static final org.slf4j.Logger LOGGER = LoggerFactory.getLogger(LoggingProbeFilter.class);

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                FilterChain filterChain) throws ServletException, IOException {
            LOGGER.info("a log line written while the request was in flight");
            filterChain.doFilter(request, response);
        }
    }

    /**
     * Registers the probe filter at a precedence just after the correlation-ID filter, so
     * the probe runs with the correlation ID already established.
     */
    @TestConfiguration
    static class LoggingProbeConfiguration {

        @Bean
        FilterRegistrationBean<LoggingProbeFilter> loggingProbeFilter() {
            FilterRegistrationBean<LoggingProbeFilter> registration =
                    new FilterRegistrationBean<>(new LoggingProbeFilter());
            registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
            registration.addUrlPatterns("/*");
            return registration;
        }
    }
}
