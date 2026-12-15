package com.ekyc.api.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ekyc.api.client.model.ClientRequests;
import com.ekyc.api.client.model.ClientResponses;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The webhook endpoints — the secret, and the event list.
 *
 * <p><strong>THE TWO THINGS THIS TEST GUARDS.</strong>
 *
 * <ol>
 *   <li><strong>The secret is shown ONCE and stored HASHED.</strong> The bank needs the
 *       plaintext to verify our signature — exactly once. After that the platform keeps
 *       only the hash and cannot show the secret again.</li>
 *   <li><strong>The event list is validated against the platform's own event names.</strong> A
 *       typo would otherwise create an endpoint subscribed to something that will never be
 *       published, and the tenant would discover it the first time they expected to be told
 *       and were not.</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class WebhookServiceTest {

    private static final UUID CLIENT_ID =
            UUID.fromString("11111111-1111-1111-1111-111111111111");

    @Mock
    private JdbcTemplate clientJdbcTemplate;

    private WebhookService service;

    @BeforeEach
    void setUp() {
        ClientTenantScope tenantScope = new ClientTenantScope(clientJdbcTemplate,
                gatewayProperties(),
                new org.springframework.transaction.support.TransactionOperations() {
                    @Override
                    public <T> T execute(
                            org.springframework.transaction.support.TransactionCallback<T> callback) {
                        return callback.doInTransaction(null);
                    }
                });

        service = new WebhookService(clientJdbcTemplate, tenantScope, encryption());
    }

    /**
     * The encryption service the secret store's cipher is.
     *
     * <p><strong>A REAL ONE, NOT A MOCK.</strong> The test asserts that the stored
     * ciphertext DECRYPTS back to the secret the bank was handed — and a mock cannot
     * decrypt anything. A mock here would let the test assert "an argument was passed"
     * without ever proving that the platform can recover the secret it signed with,
     * which is the whole question.
     */
    private com.ekyc.api.session.FieldEncryptionService encryption() {
        com.ekyc.api.session.EncryptionProperties properties =
                new com.ekyc.api.session.EncryptionProperties();
        properties.setMasterKey(java.util.Base64.getEncoder().encodeToString(
                "0123456789abcdef0123456789abcdef".getBytes(
                        java.nio.charset.StandardCharsets.UTF_8)));
        return new com.ekyc.api.session.FieldEncryptionService(properties);
    }

    private com.ekyc.api.gateway.GatewayProperties gatewayProperties() {
        com.ekyc.api.gateway.GatewayProperties properties =
                new com.ekyc.api.gateway.GatewayProperties();
        properties.setEnvironment(com.ekyc.contracts.envelope.Environment.SANDBOX);
        return properties;
    }

    // -------------------------------------------------------------------------
    //  The secret
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("The secret is 43 characters of Base64url, and the stored hash is NOT the "
            + "plaintext")
    void theSecretIsRandomBase64urlAndStoredHashed() {
        ClientResponses.CreatedWebhookEndpoint created = service.create(CLIENT_ID,
                new ClientRequests.CreateWebhookEndpoint("https://bank.example/hook",
                        List.of("session.created")));

        assertThat(created.signingSecret()).hasSize(43);
        assertThat(created.signingSecret()).doesNotContain("+").doesNotContain("/")
                .doesNotContain("=");

        ArgumentCaptor<Object[]> captor = ArgumentCaptor.forClass(Object[].class);
        verify(clientJdbcTemplate).update(
                org.mockito.ArgumentMatchers.contains("INSERT INTO client.webhook_endpoints"),
                captor.capture());

        Object[] arguments = captor.getValue();
        String storedHash = (String) arguments[3];

        assertThat(storedHash).isNotEqualTo(created.signingSecret());
        assertThat(storedHash).isEqualTo(
                com.ekyc.api.gateway.ApiKeyResolver.hashKey(created.signingSecret()));

        // AND THE SECRET IS ALSO STORED ENCRYPTED, AND IT DECRYPTS BACK.
        //
        // The hash answers "is this the secret the caller presented?". The ciphertext
        // answers "what do we sign with?" — and the platform SIGNS with it while the bank
        // VERIFIES with the same value. A store that held only the hash could not sign,
        // which is why every delivery used to be rejected by every bank that verifies.
        byte[] storedCiphertext = (byte[]) arguments[4];

        assertThat(storedCiphertext)
                .as("the secret must be stored ENCRYPTED as well as hashed — the hash "
                        + "cannot be signed with")
                .isNotNull();

        assertThat(new String(storedCiphertext, java.nio.charset.StandardCharsets.UTF_8))
                .as("the ciphertext must not contain the plaintext")
                .doesNotContain(created.signingSecret());

        assertThat(encryption().decrypt(storedCiphertext))
                .as("the ciphertext must decrypt back to the secret the bank was handed — "
                        + "this is the secret the platform signs with")
                .isEqualTo(created.signingSecret());
    }

    @Test
    @DisplayName("Two endpoints get DIFFERENT secrets")
    void twoEndpointsDiffer() {
        ClientResponses.CreatedWebhookEndpoint first = service.create(CLIENT_ID,
                new ClientRequests.CreateWebhookEndpoint("https://bank.example/one",
                        List.of("session.created")));
        ClientResponses.CreatedWebhookEndpoint second = service.create(CLIENT_ID,
                new ClientRequests.CreateWebhookEndpoint("https://bank.example/two",
                        List.of("session.created")));

        assertThat(first.signingSecret()).isNotEqualTo(second.signingSecret());
    }

    @Test
    @DisplayName("The endpoint record carries NO field for the secret or its hash")
    void theEndpointRecordCarriesNoSecret() {
        List<String> fieldNames =
                java.util.Arrays.stream(com.ekyc.api.client.model.WebhookEndpoint.class
                                .getRecordComponents())
                        .map(java.lang.reflect.RecordComponent::getName)
                        .toList();

        assertThat(fieldNames)
                .contains("url", "events", "status")
                .doesNotContain("secret")
                .doesNotContain("secretHash")
                .doesNotContain("signingSecret")
                .doesNotContain("plaintext");
    }

    // -------------------------------------------------------------------------
    //  The event list
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("A known event name is accepted")
    void aKnownEventIsAccepted() {
        service.create(CLIENT_ID, new ClientRequests.CreateWebhookEndpoint(
                "https://bank.example/hook", List.of("session.created")));
    }

    @Test
    @DisplayName("THE WEBHOOK MODULE'S OWN EVENTS ARE ACCEPTED — a bank must be able to "
            + "subscribe to the events the platform publishes webhooks for")
    void theWebhookModulesOwnEventsAreAccepted() {
        // THE CONTROL FOR THE MISSING-NAMES DEFECT.
        //
        // The bank subscribes to the WEBHOOK MODULE's events — the worker's
        // `WebhookEventType`: case.submitted, case.decided, case.corrected. The API's
        // known-event list did not contain them, so the API REFUSED to create an
        // endpoint subscribed to any of them, and the platform could not be configured
        // for webhooks AT ALL.
        //
        // This test is the shape only the FIXED list can satisfy: with the three names
        // absent, `create` throws; with them present, it does not.
        ClientResponses.CreatedWebhookEndpoint created = service.create(CLIENT_ID,
                new ClientRequests.CreateWebhookEndpoint("https://bank.example/hook",
                        List.of("case.submitted", "case.decided", "case.corrected")));

        assertThat(created.signingSecret())
                .as("the endpoint must be created, and the bank must be handed its secret")
                .isNotBlank();

        verify(clientJdbcTemplate).update(
                org.mockito.ArgumentMatchers.contains("INSERT INTO client.webhook_endpoints"),
                any(Object[].class));
    }

    @Test
    @DisplayName("An UNKNOWN event name is refused, and the error names it")
    void anUnknownEventIsRefused() {
        assertThatThrownBy(() -> service.create(CLIENT_ID,
                new ClientRequests.CreateWebhookEndpoint("https://bank.example/hook",
                        List.of("session.created", "session.exploded"))))
                .isInstanceOf(ClientExceptions.Unprocessable.class)
                .hasMessageContaining("session.exploded");
    }

    @Test
    @DisplayName("EVERY unknown event name is named, not just the first")
    void everyUnknownEventIsNamed() {
        assertThatThrownBy(() -> service.create(CLIENT_ID,
                new ClientRequests.CreateWebhookEndpoint("https://bank.example/hook",
                        List.of("session.exploded", "workflow.exploded"))))
                .isInstanceOf(ClientExceptions.Unprocessable.class)
                .hasMessageContaining("session.exploded")
                .hasMessageContaining("workflow.exploded");
    }

    @Test
    @DisplayName("A refused endpoint is NOT written")
    void aRefusedEndpointIsNotWritten() {
        assertThatThrownBy(() -> service.create(CLIENT_ID,
                new ClientRequests.CreateWebhookEndpoint("https://bank.example/hook",
                        List.of("session.exploded"))))
                .isInstanceOf(ClientExceptions.Unprocessable.class);

        verify(clientJdbcTemplate, never()).update(
                org.mockito.ArgumentMatchers.contains("INSERT INTO client.webhook_endpoints"),
                any(Object[].class));
    }

    @Test
    @DisplayName("The known event list is the platform's seventeen topics PLUS the correction "
            + "PLUS the webhook module's three PLUS the acceptance")
    void theKnownEventListMatchesTheTopics() {
        // The list is closed, and it is the same list as the Kafka topics script — plus the
        // one event that is NOT a topic. A mismatch here would mean an endpoint
        // subscribing to a topic that does not exist, or a topic nobody subscribes to.
        //
        // AND `verdict.corrected` IS IN IT, and it is a SEPARATE entry from
        // `workflow.verdict_final`. PRD §9.2 rule 7: the bank must be able to tell a first
        // verdict from a correction without looking inside the payload — so a bank that
        // subscribes to the verdict topic must NOT receive the correction under the same
        // name, and a bank that wants the correction must be able to ask for it by name.
        //
        // AND THE WEBHOOK MODULE'S THREE. These were MISSING, and their absence made the
        // platform impossible to configure for webhooks: the bank subscribes to the
        // webhook module's events, the module publishes exactly these three, and the API
        // REFUSED to create an endpoint subscribed to any of them.
        //
        // The refusal was found by RUNNING the endpoint creation against the live API —
        // a 422 naming `case.decided`, `case.submitted` and `case.corrected` as unknown,
        // when they are the platform's own webhook events.
        //
        // AND THE ACCEPTANCE IS IN IT. `ekyc.accepted` is the event the tenant
        // administrator's configuration screen subscribes to, and a tenant administrator
        // who could not name it could not configure their webhook at all — the same
        // defect the three above were, in the same shape.
        assertThat(WebhookService.KNOWN_EVENTS).hasSize(22);
        assertThat(WebhookService.KNOWN_EVENTS).contains(
                "ekyc.accepted",
                "case.submitted",
                "case.decided",
                "case.corrected",
                "audit.event",
                "document.uploaded",
                "document.quality_checked",
                "ocr.completed",
                "face.liveness_completed",
                "face.match_completed",
                "screening.completed",
                "risk.evaluated",
                "notification.sent",
                "webhook.delivery_attempted",
                "webhook.delivery_failed",
                "session.created",
                "session.step_completed",
                "session.submitted",
                "session.abandoned",
                "workflow.application_created",
                "workflow.verdict_final",
                "verdict.corrected");
    }

    // -------------------------------------------------------------------------
    //  Update
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("An update with an unknown event is refused")
    void anUpdateWithAnUnknownEventIsRefused() {
        assertThatThrownBy(() -> service.update(CLIENT_ID, UUID.randomUUID(),
                new ClientRequests.UpdateWebhookEndpoint(null, List.of("nope"), null)))
                .isInstanceOf(ClientExceptions.Unprocessable.class);
    }

    @Test
    @DisplayName("An update with an invalid status is refused")
    void anUpdateWithAnInvalidStatusIsRefused() {
        assertThatThrownBy(() -> service.update(CLIENT_ID, UUID.randomUUID(),
                new ClientRequests.UpdateWebhookEndpoint(null, null, "MAYBE")))
                .isInstanceOf(ClientExceptions.Unprocessable.class)
                .hasMessageContaining("ACTIVE")
                .hasMessageContaining("DISABLED");
    }
}
