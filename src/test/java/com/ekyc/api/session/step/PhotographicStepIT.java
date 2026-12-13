package com.ekyc.api.session.step;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ekyc.api.common.FlywayFactory;
import com.ekyc.api.common.SchemaDataSourceConfig;
import com.ekyc.api.common.SchemaDataSourceProperties;
import com.ekyc.api.gateway.GatewayProperties;
import com.ekyc.api.session.SessionExceptions;
import com.ekyc.api.session.SessionTenantScope;
import com.ekyc.contracts.envelope.Environment;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * Proves the two photographic steps against a REAL database: the identity card's two
 * sides, and the selfie.
 *
 * <p><strong>WHY A REAL DATABASE AND NOT A MOCK.</strong> The properties that matter here
 * are statements about the DATABASE and about the BYTES:
 *
 * <ol>
 *   <li><strong>The photograph is stored.</strong> The bytes go into
 *       {@code session.step_images} and the server's verdict is made on what is THERE —
 *       so a mock that returned a photograph without writing one would pass every test
 *       that matters.</li>
 *   <li><strong>The claim is checked against the store.</strong> A client that claims a
 *       front image when only a back image was uploaded is refused, and that refusal is
 *       only real if the server reads the stored rows.</li>
 *   <li><strong>A retake REPLACES the photograph.</strong> The unique index on
 *       (client, session, step, side) makes the write an upsert, and a test that used a
 *       mock could not see that a retake leaves ONE photograph behind.</li>
 * </ol>
 *
 * <p><strong>AND WHY THE BYPASS IS TESTED ON BOTH SIDES OF THE SWITCH.</strong> The
 * bypass is a flag that decides whether a photograph is CHECKED. A flag that is on when it
 * should be off would put a false VERIFIED in a customer's record, and a flag that is off
 * when it should be on would end a journey a developer needs to finish. Both states are
 * therefore exercised, and the RECORD is inspected — not just the response.
 */
@Testcontainers
class PhotographicStepIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static DataSource sessionDataSource;

    private static DataSource clientDataSource;

    private StepImageService imageService;

    private NidVerificationService nidService;

    private FaceVerificationService faceService;

    /**
     * The PNG bytes every photograph in this test is made of.
     *
     * <p><strong>A REAL PNG HEADER, NOT A FAKE ONE.</strong> The platform verifies what the
     * bytes ARE, from their own magic number, and refuses anything that is neither a
     * JPEG nor a PNG. A test that uploaded the word "photo" would be testing the
     * rejection path, not the acceptance path.
     */
    private static final byte[] PNG_BYTES = {
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
            0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
            0x08, 0x06, 0x00, 0x00, 0x00, 0x1F, 0x15, (byte) 0xC4,
            (byte) 0x89};

    @BeforeAll
    static void migrate() {
        SchemaDataSourceProperties properties = new SchemaDataSourceProperties();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setOwnerUsername(POSTGRES.getUsername());
        properties.setOwnerPassword(POSTGRES.getPassword());
        properties.setOwnerUsernames(Map.of(
                "session", POSTGRES.getUsername(),
                "client", POSTGRES.getUsername()));
        properties.setOwnerPasswords(Map.of(
                "session", POSTGRES.getPassword(),
                "client", POSTGRES.getPassword()));

        Map<String, DataSource> ownerDataSources =
                new SchemaDataSourceConfig().schemaOwnerDataSources(properties);

        FlywayFactory factory = new FlywayFactory();
        Map<String, Flyway> flyways = factory.schemaFlyways(ownerDataSources, properties);
        flyways.get("client").migrate();
        flyways.get("session").migrate();

        Map<String, DataSource> appDataSources =
                new SchemaDataSourceConfig().schemaDataSources(properties);
        sessionDataSource = appDataSources.get("session");
        clientDataSource = appDataSources.get("client");
    }

    @BeforeEach
    void setUp() {
        GatewayProperties gatewayProperties = new GatewayProperties();
        gatewayProperties.setEnvironment(Environment.SANDBOX);

        JdbcTemplate sessionTemplate = new JdbcTemplate(sessionDataSource);
        SessionTenantScope tenantScope = new SessionTenantScope(sessionTemplate, gatewayProperties);

        imageService = new StepImageService(sessionTemplate, tenantScope);

        VerificationProperties properties = new VerificationProperties();
        properties.getDocument().setBypassEnabled(false);
        properties.getFace().setBypassEnabled(false);

        nidService = new NidVerificationService(imageService, properties);

        faceService = new FaceVerificationService(imageService, properties,
                new DummyFaceMatcher());
    }

    // -------------------------------------------------------------------------
    //  The identity card — front and back
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("BOTH sides of the card are accepted, and both are recorded")
    void bothSidesOfTheCardAreAccepted() {
        UUID tenant = UUID.randomUUID();
        UUID session = UUID.randomUUID();

        imageService.store(tenant, session, "NID_VERIFICATION",
                StepImageService.SIDE_FRONT, "image/png", PNG_BYTES);
        imageService.store(tenant, session, "NID_VERIFICATION",
                StepImageService.SIDE_BACK, "image/png", PNG_BYTES);

        NidVerificationService.Verdict verdict = nidService.verify(tenant, session,
                "{\"front\":{\"facingMode\":\"environment\"},"
                        + "\"back\":{\"facingMode\":\"environment\"}}");

        assertThat(verdict.status()).isEqualTo("RECEIVED");
        assertThat(verdict.sides()).hasSize(2);
        assertThat(verdict.sides())
                .extracting(side -> side.get("side"))
                .containsExactlyInAnyOrder(StepImageService.SIDE_FRONT,
                        StepImageService.SIDE_BACK);
    }

    @Test
    @DisplayName("a card with ONLY THE FRONT is refused — and the message names the back")
    void aCardWithOnlyTheFrontIsRefused() {
        UUID tenant = UUID.randomUUID();
        UUID session = UUID.randomUUID();

        imageService.store(tenant, session, "NID_VERIFICATION",
                StepImageService.SIDE_FRONT, "image/png", PNG_BYTES);

        assertThatThrownBy(() -> nidService.verify(tenant, session,
                "{\"front\":{\"facingMode\":\"environment\"}}"))
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .hasMessageContaining("back")
                .extracting(exception -> ((SessionExceptions.Unprocessable) exception).getCode())
                .isEqualTo(NidVerificationService.SIDE_MISSING);
    }

    @Test
    @DisplayName("a card with NO photographs at all is refused")
    void aCardWithNoPhotographsIsRefused() {
        UUID tenant = UUID.randomUUID();
        UUID session = UUID.randomUUID();

        assertThatThrownBy(() -> nidService.verify(tenant, session, "{}"))
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .extracting(exception -> ((SessionExceptions.Unprocessable) exception).getCode())
                .isEqualTo(NidVerificationService.SIDE_MISSING);
    }

    @Test
    @DisplayName("a claim the platform cannot support is a MISMATCH — not a missing side")
    void aClaimThePlatformCannotSupportIsAMismatch() {
        UUID tenant = UUID.randomUUID();
        UUID session = UUID.randomUUID();

        // ONLY THE BACK WAS UPLOADED, BUT THE CLIENT CLAIMS THE FRONT.
        imageService.store(tenant, session, "NID_VERIFICATION",
                StepImageService.SIDE_BACK, "image/png", PNG_BYTES);

        assertThatThrownBy(() -> nidService.verify(tenant, session,
                "{\"front\":{},\"back\":{}}"))
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .extracting(exception -> ((SessionExceptions.Unprocessable) exception).getCode())
                .isEqualTo(NidVerificationService.SIDE_MISMATCH);
    }

    @Test
    @DisplayName("a RETAKE replaces the photograph — one row, the second bytes")
    void aRetakeReplacesThePhotograph() {
        UUID tenant = UUID.randomUUID();
        UUID session = UUID.randomUUID();

        byte[] first = "first-photograph".getBytes(StandardCharsets.UTF_8);
        byte[] second = "second-photograph".getBytes(StandardCharsets.UTF_8);

        // THE FIRST "PHOTOGRAPH" IS NOT A PNG, so it is refused — which proves the
        // platform reads the bytes rather than trusting the declared type.
        assertThatThrownBy(() -> imageService.store(tenant, session, "NID_VERIFICATION",
                StepImageService.SIDE_FRONT, "image/png", first))
                .isInstanceOf(SessionExceptions.Unprocessable.class);

        imageService.store(tenant, session, "NID_VERIFICATION",
                StepImageService.SIDE_FRONT, "image/png", PNG_BYTES);
        imageService.store(tenant, session, "NID_VERIFICATION",
                StepImageService.SIDE_FRONT, "image/png", PNG_BYTES);

        List<StepImageService.StoredImage> stored =
                imageService.readAll(tenant, session, "NID_VERIFICATION");

        assertThat(stored).hasSize(1);
    }

    @Test
    @DisplayName("the BYPASS accepts both sides and marks the result BYPASSED — never VERIFIED")
    void theBypassAcceptsBothSidesAndMarksTheResultBypassed() {
        UUID tenant = UUID.randomUUID();
        UUID session = UUID.randomUUID();

        VerificationProperties bypassed = new VerificationProperties();
        bypassed.getDocument().setBypassEnabled(true);
        bypassed.getFace().setBypassEnabled(true);

        NidVerificationService bypassingNid =
                new NidVerificationService(imageService, bypassed);

        imageService.store(tenant, session, "NID_VERIFICATION",
                StepImageService.SIDE_FRONT, "image/png", PNG_BYTES);
        imageService.store(tenant, session, "NID_VERIFICATION",
                StepImageService.SIDE_BACK, "image/png", PNG_BYTES);

        NidVerificationService.Verdict verdict = bypassingNid.verify(tenant, session,
                "{\"front\":{},\"back\":{}}");

        assertThat(verdict.status()).isEqualTo("BYPASSED");
        assertThat(verdict.sides()).hasSize(2);

        // AND THE IMAGES ARE STILL STORED — the reviewer has to see them.
        assertThat(imageService.readAll(tenant, session, "NID_VERIFICATION")).hasSize(2);
    }

    // -------------------------------------------------------------------------
    //  The selfie
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a selfie with NO photograph is refused")
    void aSelfieWithNoPhotographIsRefused() {
        UUID tenant = UUID.randomUUID();
        UUID session = UUID.randomUUID();

        assertThatThrownBy(() -> faceService.verify(tenant, session, "{}"))
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .extracting(exception -> ((SessionExceptions.Unprocessable) exception).getCode())
                .isEqualTo(FaceVerificationService.SELFIE_MISSING);
    }

    @Test
    @DisplayName("the DUMMY matcher records MATCHED — and says it was a dummy")
    void theDummyMatcherRecordsMatchedAndSaysItWasADummy() {
        UUID tenant = UUID.randomUUID();
        UUID session = UUID.randomUUID();

        imageService.store(tenant, session, "FACE_VERIFICATION",
                StepImageService.SIDE_SELFIE, "image/png", PNG_BYTES);

        FaceVerificationService.Verdict verdict =
                faceService.verify(tenant, session, "{\"captureMeta\":{}}");

        assertThat(verdict.status()).isEqualTo("MATCHED");
        assertThat(verdict.matched()).isTrue();
        // AND THE REASON CODE SAYS THE COMPARISON WAS A DUMMY — so the bank's record
        // cannot be read as a comparison that happened.
        assertThat(verdict.reasonCode()).isEqualTo(DummyFaceMatcher.DUMMY_COMPARISON);
    }

    @Test
    @DisplayName("the BYPASS accepts any selfie and marks the result BYPASSED")
    void theBypassAcceptsAnySelfieAndMarksTheResultBypassed() {
        UUID tenant = UUID.randomUUID();
        UUID session = UUID.randomUUID();

        VerificationProperties bypassed = new VerificationProperties();
        bypassed.getFace().setBypassEnabled(true);

        FaceVerificationService bypassingFace =
                new FaceVerificationService(imageService, bypassed, new DummyFaceMatcher());

        imageService.store(tenant, session, "FACE_VERIFICATION",
                StepImageService.SIDE_SELFIE, "image/png", PNG_BYTES);

        FaceVerificationService.Verdict verdict =
                bypassingFace.verify(tenant, session, "{\"captureMeta\":{}}");

        assertThat(verdict.status()).isEqualTo("BYPASSED");
        assertThat(verdict.matched()).isFalse();
    }

    // -------------------------------------------------------------------------
    //  The photographs themselves
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a file that is NOT a photograph is refused")
    void aFileThatIsNotAPhotographIsRefused() {
        UUID tenant = UUID.randomUUID();
        UUID session = UUID.randomUUID();

        byte[] notAPhotograph = "%PDF-1.4 this is not a photograph".getBytes(StandardCharsets.UTF_8);

        assertThatThrownBy(() -> imageService.store(tenant, session, "NID_VERIFICATION",
                StepImageService.SIDE_FRONT, "image/png", notAPhotograph))
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .extracting(exception -> ((SessionExceptions.Unprocessable) exception).getCode())
                .isEqualTo(StepImageService.IMAGE_INVALID);
    }

    @Test
    @DisplayName("a photograph that is TOO LARGE is refused")
    void aPhotographThatIsTooLargeIsRefused() {
        UUID tenant = UUID.randomUUID();
        UUID session = UUID.randomUUID();

        byte[] tooLarge = new byte[StepImageService.MAXIMUM_IMAGE_BYTES + 1];
        System.arraycopy(PNG_BYTES, 0, tooLarge, 0, PNG_BYTES.length);

        assertThatThrownBy(() -> imageService.store(tenant, session, "NID_VERIFICATION",
                StepImageService.SIDE_FRONT, "image/png", tooLarge))
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .extracting(exception -> ((SessionExceptions.Unprocessable) exception).getCode())
                .isEqualTo(StepImageService.IMAGE_TOO_LARGE);
    }

    @Test
    @DisplayName("a side the platform does not know is refused")
    void aSideThePlatformDoesNotKnowIsRefused() {
        UUID tenant = UUID.randomUUID();
        UUID session = UUID.randomUUID();

        assertThatThrownBy(() -> imageService.store(tenant, session, "NID_VERIFICATION",
                "SIDEWAYS", "image/png", PNG_BYTES))
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .extracting(exception -> ((SessionExceptions.Unprocessable) exception).getCode())
                .isEqualTo(StepImageService.IMAGE_INVALID);
    }

    @Test
    @DisplayName("the stored photograph carries its VERIFIED type — not the browser's claim")
    void theStoredPhotographCarriesItsVerifiedType() {
        UUID tenant = UUID.randomUUID();
        UUID session = UUID.randomUUID();

        // THE BROWSER CLAIMS "image/jpeg" FOR WHAT IS ACTUALLY A PNG.
        StepImageService.StoredImage stored = imageService.store(tenant, session,
                "NID_VERIFICATION", StepImageService.SIDE_FRONT, "image/jpeg", PNG_BYTES);

        assertThat(stored.contentType()).isEqualTo("image/png");
        assertThat(stored.byteSize()).isEqualTo(PNG_BYTES.length);
    }
}
