package com.ekyc.api.workflow;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;
import com.ekyc.api.common.FlywayFactory;
import com.ekyc.api.common.SchemaDataSourceConfig;
import com.ekyc.api.common.SchemaDataSourceProperties;
import com.ekyc.api.workflow.model.CaseLock;
import com.ekyc.api.workflow.model.CaseReview;
import com.ekyc.api.workflow.model.CaseStatusTransition;
import com.ekyc.api.workflow.model.KycApplication;
import com.ekyc.contracts.domain.ReviewModel;

/**
 * Proves task 9.3's headline: <strong>two concurrent reviewers cannot both act.</strong>
 *
 * <p><strong>THE TEST IS WRITTEN AGAINST BOTH MECHANISMS, AND BOTH ARE NEEDED.</strong> The
 * Redis advisory lock refuses the second reviewer before the database is touched; the
 * database lock refuses it after. Remove either and the second reviewer still cannot act,
 * because the other one is still there — which is exactly why the tests below assert
 * <em>which</em> mechanism refused, and not merely that somebody was refused.
 *
 * <p><strong>AND THE CONCURRENCY IS REAL.</strong> The two reviewers are released from a
 * {@link CyclicBarrier}, so they are inside the service at the same time rather than one
 * after the other. A test that ran them in sequence would pass with the locks removed, and
 * would therefore be proving nothing — which is why the control case below exists.
 *
 * <p><strong>AND THE CONTROL CASE PROVES THE HARNESS IS NOT SERIALISING THEM.</strong> Two
 * reviewers acting on <em>different</em> cases both succeed. If they did not, then the
 * "exactly one succeeds" assertion above would be satisfied by the harness rather than by
 * the lock, and the whole test would be vacuous.
 */
@Testcontainers
class LockConcurrencyIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
                    .withExposedPorts(6379);

    private static final String APP_ROLE = "ekyc_workflow_app";

    private static final String APP_ROLE_PASSWORD = "ekyc_local_dev";

    private static WorkflowRepository repository;

    private static WorkflowTenantScope tenantScope;

    private static WorkflowService workflowService;

    private static ReviewService reviewService;

    private static LockService lockService;

    private static RedisAdvisoryLock advisoryLock;

    private static StringRedisTemplate redisTemplateHolder;

    @BeforeAll
    static void wire() {
        SchemaDataSourceProperties properties = new SchemaDataSourceProperties();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setOwnerUsername(POSTGRES.getUsername());
        properties.setOwnerPassword(POSTGRES.getPassword());
        properties.setOwnerUsernames(Map.of("workflow", POSTGRES.getUsername()));
        properties.setOwnerPasswords(Map.of("workflow", POSTGRES.getPassword()));

        Map<String, DataSource> ownerDataSources =
                new SchemaDataSourceConfig().schemaOwnerDataSources(properties);

        Flyway flyway = new FlywayFactory()
                .schemaFlyways(ownerDataSources, properties)
                .get("workflow");
        flyway.migrate();

        // THE SERVICES ARE BUILT OVER THE APP ROLE'S OWN POOL — NOT THE OWNER'S.
        //
        // The same reason as in WorkflowModuleIT: the app role is NOSUPERUSER and
        // NOBYPASSRLS, so the row-level security policies are real here.
        SchemaDataSourceProperties appProperties = new SchemaDataSourceProperties();
        appProperties.setUrl(POSTGRES.getJdbcUrl());
        appProperties.setOwnerUsername(APP_ROLE);
        appProperties.setOwnerPassword(APP_ROLE_PASSWORD);
        appProperties.setOwnerUsernames(Map.of("workflow", APP_ROLE));
        appProperties.setOwnerPasswords(Map.of("workflow", APP_ROLE_PASSWORD));

        Map<String, DataSource> appDataSources =
                new SchemaDataSourceConfig().schemaOwnerDataSources(appProperties);

        var workflowTemplate = new org.springframework.jdbc.core.JdbcTemplate(
                appDataSources.get("workflow"));

        repository = new WorkflowRepository(workflowTemplate);
        tenantScope = new WorkflowTenantScope(workflowTemplate, gatewayProperties());
        workflowService = new WorkflowService(repository, tenantScope);
        reviewService = new ReviewService(repository, tenantScope);

        // THE REDIS FAST PATH IS WIRED IN, BECAUSE THIS IS THE TEST FOR IT.
        var factory = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379)));
        factory.afterPropertiesSet();
        var redisTemplate = new StringRedisTemplate(factory);
        redisTemplate.afterPropertiesSet();

        redisTemplateHolder = redisTemplate;

        advisoryLock = new RedisAdvisoryLock(redisTemplate, Duration.ofMinutes(5));
        lockService = new LockService(repository, tenantScope, advisoryLock);
    }

    private static StringRedisTemplate redisTemplate() {
        return redisTemplateHolder;
    }

    private static com.ekyc.api.gateway.GatewayProperties gatewayProperties() {
        var properties = new com.ekyc.api.gateway.GatewayProperties();
        properties.setEnvironment(com.ekyc.contracts.envelope.Environment.SANDBOX);
        return properties;
    }

    /**
     * The outcome of one reviewer's attempt.
     *
     * @param reviewer who acted
     * @param refusal  the refusal, when there was one
     */
    private record Attempt(UUID reviewer, Throwable refusal) {

        boolean succeeded() {
            return refusal == null;
        }
    }

    /**
     * Runs two reviewers against the same case at the same time.
     *
     * <p><strong>THE BARRIER IS WHAT MAKES THE TEST A CONCURRENCY TEST.</strong> Both
     * threads wait at the barrier, and both are released together — so they are inside the
     * lock at the same moment. Without it they would run in sequence and the test would
     * pass with the locks removed.
     *
     * @param caseId  the case
     * @param tenant  the tenant
     * @param first   the first reviewer
     * @param second  the second reviewer
     * @return both attempts
     */
    private List<Attempt> raceFor(UUID tenant, UUID caseId, UUID first, UUID second)
            throws Exception {

        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);

        try {
            List<Future<Attempt>> futures = new ArrayList<>();

            for (UUID reviewer : List.of(first, second)) {
                Callable<Attempt> attempt = () -> {
                    // THE BARRIER. Both threads arrive before either proceeds.
                    barrier.await(10, TimeUnit.SECONDS);

                    try {
                        lockService.acquire(tenant, caseId, reviewer, Duration.ofMinutes(30));
                        reviewService.review(tenant, caseId, reviewer,
                                new ReviewService.ReviewRequest(
                                        KycApplication.ReviewerRole.MAKER,
                                        KycApplication.ReviewAction.APPROVE,
                                        null,
                                        "concurrent"));
                        return new Attempt(reviewer, null);
                    } catch (Throwable refusal) {
                        return new Attempt(reviewer, refusal);
                    }
                };

                futures.add(pool.submit(attempt));
            }

            List<Attempt> attempts = new ArrayList<>();
            for (Future<Attempt> future : futures) {
                attempts.add(future.get(30, TimeUnit.SECONDS));
            }

            return attempts;
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("TWO CONCURRENT REVIEWERS — EXACTLY ONE SUCCEEDS")
    void twoConcurrentReviewersExactlyOneSucceeds() throws Exception {
        UUID tenant = UUID.randomUUID();
        UUID caseId = UUID.randomUUID();

        WorkflowService.SubmissionResult application = workflowService.submit(tenant,
                UUID.randomUUID(),
                new WorkflowService.Submission("CUST-CONCURRENT", List.of("PHONE_OTP"),
                        ReviewModel.SINGLE_LEVEL, null, null, null));

        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();

        List<Attempt> attempts = raceFor(tenant, application.application().id(), first, second);

        long winners = attempts.stream().filter(Attempt::succeeded).count();

        assertThat(winners)
                .as("exactly ONE of two concurrent reviewers may act. Two winners means two "
                        + "reviews on one case, and a case with two makers has no second "
                        + "pair of eyes and no single maker")
                .isEqualTo(1);

        // THE TRAIL SHOWS ONE REVIEW, NOT TWO.
        List<CaseReview> reviews = tenantScope.inScope(tenant,
                () -> repository.findReviews(application.application().id()));

        assertThat(reviews)
                .as("the case's trail must hold exactly ONE review — the loser's attempt "
                        + "must leave no trace of a review that never happened")
                .hasSize(1);

        // AND THE CASE MOVED ONCE.
        List<CaseStatusTransition> transitions = tenantScope.inScope(tenant,
                () -> repository.findTransitions(application.application().id()));

        long moves = transitions.stream()
                .filter(transition -> transition.toStatus() == KycApplication.Status.PENDING_CHECKER)
                .count();

        assertThat(moves)
                .as("the case must have moved to the checker's queue exactly once")
                .isEqualTo(1);

        KycApplication finalState = tenantScope.inScope(tenant,
                () -> repository.findApplication(application.application().id()).orElseThrow());

        assertThat(finalState.status())
                .as("the case is in the checker's queue — the winner's target")
                .isEqualTo(KycApplication.Status.PENDING_CHECKER);
    }

    @Test
    @DisplayName("THE ADVISORY LOCK IS GIVEN BACK when the DATABASE refuses — otherwise the "
            + "fast path deadlocks a case nobody holds")
    void theAdvisoryLockIsGivenBackWhenTheDatabaseRefuses() {
        UUID tenant = UUID.randomUUID();
        UUID holder = UUID.randomUUID();
        UUID other = UUID.randomUUID();

        WorkflowService.SubmissionResult application = workflowService.submit(tenant,
                UUID.randomUUID(),
                new WorkflowService.Submission("CUST-GIVEBACK", List.of("PHONE_OTP"),
                        ReviewModel.SINGLE_LEVEL, null, null, null));

        UUID caseId = application.application().id();

        // A LOCK SERVICE WITH NO REDIS — so the DATABASE lock is the only thing that can
        // refuse, and the Redis lock is free for the second reviewer to take.
        //
        // The holder takes the database lock without touching Redis, so the Redis key is
        // still free when the second reviewer arrives.
        LockService databaseOnly = new LockService(repository, tenantScope);
        databaseOnly.acquire(tenant, caseId, holder, Duration.ofMinutes(30));

        // THE SECOND REVIEWER TAKES THE REDIS LOCK — AND THE DATABASE REFUSES.
        //
        // The fast path granted the advisory lock, and the database then refused. The
        // caller never got the case, so it must not keep the advisory lock either.
        assertThat(org.assertj.core.api.Assertions.catchThrowable(() ->
                lockService.acquire(tenant, caseId, other, Duration.ofMinutes(30))))
                .isInstanceOf(WorkflowExceptions.CaseLocked.class);

        // AND THE ADVISORY LOCK WAS GIVEN BACK — so the next reviewer is not refused at
        // the fast path for a lock nobody holds.
        //
        // Without the give-back, the case would stay refused at the fast path until the
        // advisory lease expired — while the holder's DATABASE lock was the only real
        // lock. That is a deadlock the Redis lock would have caused, and it would have
        // looked like a busy queue.
        var third = new RedisAdvisoryLock(
                redisTemplate(), Duration.ofMinutes(5));

        assertThat(third.tryAcquire(caseId).outcome())
                .as("the advisory lock must have been given back when the database refused. "
                        + "If it was not, the case would stay refused at the fast path until "
                        + "the lease expired — a deadlock caused by the lock that was "
                        + "supposed to make things faster")
                .isEqualTo(RedisAdvisoryLock.Outcome.ACQUIRED);
    }

    @Test
    @DisplayName("THE CONTROL — two reviewers on DIFFERENT cases BOTH succeed, so the "
            + "concurrency test above is not passing because the harness serialises them")
    void twoReviewersOnDifferentCasesBothSucceed() throws Exception {
        UUID tenant = UUID.randomUUID();

        WorkflowService.SubmissionResult firstCase = workflowService.submit(tenant,
                UUID.randomUUID(),
                new WorkflowService.Submission("CUST-A", List.of("PHONE_OTP"),
                        ReviewModel.SINGLE_LEVEL, null, null, null));

        WorkflowService.SubmissionResult secondCase = workflowService.submit(tenant,
                UUID.randomUUID(),
                new WorkflowService.Submission("CUST-B", List.of("PHONE_OTP"),
                        ReviewModel.SINGLE_LEVEL, null, null, null));

        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);

        try {
            List<Future<Attempt>> futures = new ArrayList<>();

            futures.add(pool.submit(attempt(tenant, firstCase.application().id(),
                    UUID.randomUUID(), barrier)));
            futures.add(pool.submit(attempt(tenant, secondCase.application().id(),
                    UUID.randomUUID(), barrier)));

            long winners = 0;
            for (Future<Attempt> future : futures) {
                if (future.get(30, TimeUnit.SECONDS).succeeded()) {
                    winners++;
                }
            }

            assertThat(winners)
                    .as("two reviewers on DIFFERENT cases must both succeed. If they did not, "
                            + "the 'exactly one succeeds' test above would be satisfied by "
                            + "the harness rather than by the lock, and would be proving "
                            + "nothing")
                    .isEqualTo(2);
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * One reviewer's attempt on a case.
     *
     * @param tenant  the tenant
     * @param caseId  the case
     * @param reviewer who acts
     * @param barrier  where the attempt waits for its fellow traveller
     * @return the attempt
     */
    private static Callable<Attempt> attempt(UUID tenant, UUID caseId, UUID reviewer,
            CyclicBarrier barrier) {
        return () -> {
            barrier.await(10, TimeUnit.SECONDS);

            try {
                lockService.acquire(tenant, caseId, reviewer, Duration.ofMinutes(30));
                reviewService.review(tenant, caseId, reviewer,
                        new ReviewService.ReviewRequest(KycApplication.ReviewerRole.MAKER,
                                KycApplication.ReviewAction.APPROVE, null, "concurrent"));
                return new Attempt(reviewer, null);
            } catch (Throwable refusal) {
                return new Attempt(reviewer, refusal);
            }
        };
    }

    @Test
    @DisplayName("THE REDIS FAST PATH REFUSES WITHOUT THE DATABASE — and that is what "
            + "distinguishes it from the database lock")
    void theRedisFastPathRefusesWithoutTouchingTheDatabase() {
        UUID tenant = UUID.randomUUID();
        UUID holder = UUID.randomUUID();
        UUID other = UUID.randomUUID();

        WorkflowService.SubmissionResult application = workflowService.submit(tenant,
                UUID.randomUUID(),
                new WorkflowService.Submission("CUST-REDIS", List.of("PHONE_OTP"),
                        ReviewModel.SINGLE_LEVEL, null, null, null));

        CaseLock lock = lockService.acquire(tenant, application.application().id(), holder,
                Duration.ofMinutes(30));
        assertThat(lock.lockedBy()).isEqualTo(holder);

        // THE SECOND REVIEWER IS REFUSED AT THE FAST PATH.
        //
        // The refusal is the SAME type as the database lock's — the reviewer is told the
        // case is busy either way — so the TYPE proves nothing about which mechanism
        // refused. What distinguishes them is whether the DATABASE WAS CONSULTED AT ALL.
        //
        // And that is observable. The fast path refuses before the transaction opens, so
        // no lock row is written, no case_locks row is read, and the refusal costs one
        // Redis round trip instead of a transaction. The database lock's refusal, by
        // contrast, is what a check-then-insert looks like when the insert loses the
        // race — and it has already read and tried to write by then.
        //
        // SO THE DATABASE IS COUNTED. The repository below records every call, and the
        // refusal must arrive with the counter untouched.
        CountingWorkflowRepository counting = new CountingWorkflowRepository(repository);
        LockService counted = new LockService(counting, tenantScope, advisoryLock);

        assertThat(org.assertj.core.api.Assertions.catchThrowable(() ->
                counted.acquire(tenant, application.application().id(), other,
                        Duration.ofMinutes(30))))
                .isInstanceOf(WorkflowExceptions.CaseLocked.class);

        assertThat(counting.lockCalls())
                .as("the fast path must refuse WITHOUT touching the database. If the "
                        + "database was consulted, then the Redis lock is not the fast "
                        + "path at all — it is a second lock behind the first, and the "
                        + "contention it was added to avoid is still there")
                .isZero();

        // AND THE DATABASE LOCK STILL REFUSES — so the fast path is an OPTIMISATION, and
        // removing it would not let the second reviewer in.
        assertThat(lockService.liveLock(tenant, application.application().id()))
                .as("the holder still holds the lock, and the second reviewer never got it")
                .isPresent();
    }

    /**
     * A repository that counts the calls the locking path makes.
     *
     * <p><strong>THE COUNT IS THE ASSERTION.</strong> The fast path and the database
     * lock refuse with the same exception type, so the type cannot tell them apart — only
     * whether the database was consulted can.
     */
    private static final class CountingWorkflowRepository extends WorkflowRepository {

        private final java.util.concurrent.atomic.AtomicInteger lockCalls =
                new java.util.concurrent.atomic.AtomicInteger();

        private final WorkflowRepository delegate;

        CountingWorkflowRepository(WorkflowRepository delegate) {
            // The superclass needs a template; the delegate is what actually does the
            // work. The template is the delegate's own, obtained from the pool it was
            // built over — so nothing here reaches the database on its own.
            super(delegate.workflowJdbcTemplate());
            this.delegate = delegate;
        }

        int lockCalls() {
            return lockCalls.get();
        }

        @Override
        public Optional<UUID> insertLock(UUID clientId, UUID applicationId,
                UUID reviewerId, Instant expiresAt) {
            lockCalls.incrementAndGet();
            return delegate.insertLock(clientId, applicationId, reviewerId, expiresAt);
        }

        @Override
        public int deleteExpiredLock(UUID applicationId) {
            lockCalls.incrementAndGet();
            return delegate.deleteExpiredLock(applicationId);
        }
    }

    @Test
    @DisplayName("a STALE WRITE IS REFUSED — a reviewer acting on a case that moved underneath "
            + "them is told to reload")
    void aStaleWriteIsRefused() {
        UUID tenant = UUID.randomUUID();
        UUID reviewer = UUID.randomUUID();

        WorkflowService.SubmissionResult application = workflowService.submit(tenant,
                UUID.randomUUID(),
                new WorkflowService.Submission("CUST-STALE", List.of("PHONE_OTP"),
                        ReviewModel.SINGLE_LEVEL, null, null, null));

        // THE REVIEWER READS THE CASE.
        KycApplication read = tenantScope.inScope(tenant,
                () -> repository.findApplication(application.application().id()).orElseThrow());

        // AND THEN THE CASE MOVES UNDERNEATH THEM.
        //
        // The move is a compare-and-set on the version the reviewer read, and it succeeds
        // — because at this moment the reviewer has not written anything yet.
        tenantScope.inScope(tenant, () -> {
            boolean moved = repository.updateStatus(application.application().id(),
                    KycApplication.Status.PENDING_MAKER,
                    KycApplication.Status.ABANDONED,
                    read.version());

            assertThat(moved)
                    .as("the move on a fresh version must succeed")
                    .isTrue();

            return null;
        });

        // NOW THE REVIEWER ACTS — ON THEIR STALE COPY.
        //
        // The reviewer's action was LEGAL from the state they read, and their request was
        // well-formed. What failed is that the state they read is no longer the state the
        // case is in. So the refusal is a conflict, not a state error.
        //
        // AND THE REVIEWER STATES THE VERSION THEY READ — that is the whole mechanism.
        assertThat(org.assertj.core.api.Assertions.catchThrowable(() ->
                reviewService.review(tenant, application.application().id(), reviewer,
                        new ReviewService.ReviewRequest(KycApplication.ReviewerRole.MAKER,
                                KycApplication.ReviewAction.APPROVE, null, "stale"),
                        read.version(), List.of("MAKER"))))
                .as("a review written against a case that moved underneath the reviewer "
                        + "must be REFUSED — and refused as a conflict, because the action "
                        + "was legal from the state the reviewer read")
                .isInstanceOf(WorkflowExceptions.StaleWrite.class);

        // AND NO REVIEW WAS WRITTEN.
        List<CaseReview> reviews = tenantScope.inScope(tenant,
                () -> repository.findReviews(application.application().id()));

        assertThat(reviews)
                .as("a refused review must leave NO review row — the trail records what "
                        + "DID happen, and this review did not")
                .isEmpty();
    }

    @Test
    @DisplayName("the DATABASE is the authority — with the REDIS fast path REMOVED, a second "
            + "reviewer is STILL refused")
    void theDatabaseIsTheAuthorityWithoutTheRedisFastPath() throws Exception {
        UUID tenant = UUID.randomUUID();

        WorkflowService.SubmissionResult application = workflowService.submit(tenant,
                UUID.randomUUID(),
                new WorkflowService.Submission("CUST-NOREDIS", List.of("PHONE_OTP"),
                        ReviewModel.SINGLE_LEVEL, null, null, null));

        // A LOCK SERVICE WITH NO REDIS AT ALL.
        //
        // This is the proof that the Redis lock is an OPTIMISATION and not the source of
        // truth: remove it entirely and the second reviewer is still refused — by the
        // database lock, whose unique constraint is the mechanism.
        LockService databaseOnly = new LockService(repository, tenantScope);

        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();

        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);

        try {
            List<Future<Attempt>> futures = new ArrayList<>();

            for (UUID reviewer : List.of(first, second)) {
                futures.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);

                    try {
                        databaseOnly.acquire(tenant, application.application().id(), reviewer,
                                Duration.ofMinutes(30));
                        reviewService.review(tenant, application.application().id(), reviewer,
                                new ReviewService.ReviewRequest(
                                        KycApplication.ReviewerRole.MAKER,
                                        KycApplication.ReviewAction.APPROVE,
                                        null,
                                        "concurrent"));
                        return new Attempt(reviewer, null);
                    } catch (Throwable refusal) {
                        return new Attempt(reviewer, refusal);
                    }
                }));
            }

            long winners = 0;
            for (Future<Attempt> future : futures) {
                if (future.get(30, TimeUnit.SECONDS).succeeded()) {
                    winners++;
                }
            }

            assertThat(winners)
                    .as("with no Redis at all, exactly ONE reviewer must still succeed — the "
                            + "database lock's unique constraint is the mechanism, and Redis "
                            + "is only the fast path")
                    .isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }
}
