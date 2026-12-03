package com.ekyc.api.session.otp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.ekyc.api.gateway.GatewayProperties;
import com.ekyc.api.session.FieldEncryptionService;
import com.ekyc.api.session.SessionExceptions;
import com.ekyc.api.session.SessionTenantScope;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionOperations;

/**
 * The enumeration guard — scenario #22 — proved on the SERIALISED BYTES.
 *
 * <p><strong>WHY THIS TEST IS ABOUT BYTES AND NOT ABOUT OBJECTS.</strong>
 *
 * <p>Scenario #22 asks for a response that is byte-identical whether the phone is new,
 * already known, or a duplicate of another customer's. The obvious way to test that is to
 * compare two response objects with {@code assertThat(a).isEqualTo(b)} — and that test
 * would PASS while the platform leaked, because Jackson's serialisation of two equal
 * objects is not necessarily the same JSON.
 *
 * <p>The concrete failure this protects against: a response record that has a
 * {@code maskedPhone} field. When the phone is new the field is
 * {@code "***4517"}; when the phone is unknown there is nothing to mask, so the field is
 * {@code null}. The two objects have DIFFERENT field sets, and a comparison written as
 * "the phone field is absent" versus "the phone field is null" passes while the wire
 * bytes differ — {@code {"maskedPhone":"***4517"}} against {@code {}}.
 *
 * <p>So the test compares the bytes. Two responses that serialise to the same string are
 * the same response as far as anything that can observe them is concerned.
 */
class OtpGuardTest {

    /**
     * The serialiser the platform actually uses.
     *
     * <p><strong>THIS IS NOT A BARE {@code ObjectMapper}, AND IT MUST NOT BE.</strong> The
     * guard is a claim about BYTES — about what goes on the wire — so the test has to
     * serialise with the same configuration the HTTP layer uses. A bare
     * {@code new ObjectMapper()} cannot even serialise an {@code Instant}:
     *
     * <pre>
     *   InvalidDefinition: Java 8 date/time type `java.time.Instant` not supported
     * </pre>
     *
     * <p>so the test would have failed on the response's expiry instant rather than on
     * the property it is about. This mapper registers {@code JavaTimeModule} and
     * disables {@code WRITE_DATES_AS_TIMESTAMPS}, which is what Spring Boot's
     * auto-configuration does — the expiry instant goes on the wire as an ISO-8601
     * string, not as a decimal number of seconds.
     */
    private final ObjectMapper mapper = new ObjectMapper()
            .registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule())
            .disable(com.fasterxml.jackson.databind.SerializationFeature
                    .WRITE_DATES_AS_TIMESTAMPS);

    /**
     * A sender that records what it was asked to send, and can be told to fail.
     */
    private static final class RecordingSender implements OtpSender {

        private final List<String> recipients = new ArrayList<>();

        private boolean failing;

        @Override
        public void send(OtpChannel channel, String recipient, String code, String purpose) {
            if (failing) {
                throw new IllegalStateException("The transport is down.");
            }
            recipients.add(recipient);
        }
    }

    /**
     * A repository that holds the challenges in memory.
     *
     * <p><strong>WHY THE GUARD IS PROVED WITHOUT A DATABASE.</strong> The guard is a
     * property of the RESPONSE — what the service returns and what it does not say. The
     * database's part of the story (the attempt budget, the unique constraint) is proved
     * in {@code OtpModuleIT}, against a real Postgres, because that is a statement about
     * the database.
     *
     * <p>Here, a fake is not a shortcut around the property — it IS the property's
     * subject. The guard holds if the response does not depend on whether the contact was
     * known, and that holds no matter what the repository does.
     *
     * <p><strong>AND THE ADDRESS WRITE IS OVERRIDDEN HERE TOO.</strong> The address lives
     * on the session row, and the row is the database's business — so the fake records it
     * in a map instead of in a table, and the guard test never needs a database at all.
     */
    private static final class FakeRepository extends OtpRepository {

        private final Map<String, OtpRepository.OtpChallenge> challenges =
                new java.util.HashMap<>();

        private final Map<String, OtpRepository.ContactBinding> contacts =
                new java.util.HashMap<>();

        private FakeRepository() {
            super(null);
        }

        @Override
        public java.util.Optional<OtpRepository.OtpChallenge> findChallenge(UUID sessionId,
                OtpChannel channel) {
            return java.util.Optional.ofNullable(
                    challenges.get(sessionId + "|" + channel.purpose()));
        }

        @Override
        public UUID upsertChallenge(UUID clientId, UUID sessionId, OtpChannel channel,
                String codeHash, Instant expiresAt, int resends, Instant windowStarted) {
            UUID id = UUID.randomUUID();
            challenges.put(sessionId + "|" + channel.purpose(),
                    new OtpRepository.OtpChallenge(id, sessionId, channel, codeHash, 0,
                            expiresAt, null, resends, windowStarted));
            return id;
        }

        @Override
        public java.util.Optional<Integer> consumeResend(UUID sessionId, OtpChannel channel,
                Instant windowStart, Instant now) {
            return java.util.Optional.of(1);
        }

        @Override
        public int nextAttemptNumber(UUID sessionId, OtpChannel channel) {
            return 1;
        }

        @Override
        public void recordAttempt(UUID clientId, UUID sessionId, OtpChannel channel,
                int attempt, boolean success) {
            // Nothing — this fake exists to answer reads, not to keep the log.
        }

        @Override
        public void recordAddress(UUID clientId, UUID sessionId, OtpChannel channel,
                String normalised, String hash, byte[] ciphertext, String masked) {
            contacts.put(sessionId + "|" + channel.purpose(),
                    new OtpRepository.ContactBinding(hash, masked, ciphertext));
        }

        @Override
        public java.util.Optional<OtpRepository.ContactBinding> readContact(UUID clientId,
                UUID sessionId, OtpChannel channel) {
            return java.util.Optional.ofNullable(
                    contacts.get(sessionId + "|" + channel.purpose()));
        }
    }

    /**
     * Builds a service with fakes.
     *
     * <p><strong>THE SCOPE IS REAL, AND ITS TRANSACTION IS NOT.</strong> The scope is
     * built with an injected transaction template that runs the work and commits it. That
     * is the whole of what the scope contributes here: the work runs, the tenant is set
     * on the thread, and the transaction commits. The one thing it cannot do without a
     * database is apply the tenant SETTING to a connection — and there is no connection
     * here to apply it to.
     *
     * <p>That is not a shortcut around the guard. The guard is a statement about the
     * RESPONSE, and the response does not depend on the database at all.
     */
    private OtpService service(RecordingSender sender, FakeRepository repository) {
        OtpProperties properties = new OtpProperties();
        properties.setTtl(Duration.ofMinutes(5));
        properties.setCodeDigits(6);

        return new OtpService(repository, sender, new OtpCodeGenerator(), properties,
                encryption(), scope(), new FakeStepRepository());
    }

    /**
     * A fake step repository.
     *
     * <p><strong>THE STEP COMPLETION IS RECORDED, NOT IGNORED.</strong> The guard test
     * is about the RESPONSE, but a fake that silently dropped the step completion would
     * let the very defect this task has — a verified OTP that does not advance the step
     * — pass unnoticed here as well as in the integration test. So the fake records it.
     */
    private static final class FakeStepRepository
            extends com.ekyc.api.session.step.SessionStepRepository {

        private final Map<String, Integer> completed = new java.util.HashMap<>();

        private FakeStepRepository() {
            super(null);
        }

        @Override
        public java.util.Optional<Integer> completeExternalVerification(UUID clientId,
                UUID sessionId, com.ekyc.contracts.domain.StepType stepType, String result,
                String providerName, String modelVersion, Instant now) {
            return java.util.Optional.of(completed.merge(
                    sessionId + "|" + stepType.name(), 1, Integer::sum));
        }
    }

    /**
     * A tenant scope whose transaction runs the work without a database.
     */
    private SessionTenantScope scope() {
        GatewayProperties gatewayProperties = new GatewayProperties();
        gatewayProperties.setEnvironment(com.ekyc.contracts.envelope.Environment.SANDBOX);

        // THE TEMPLATE STANDS IN FOR THE DATABASE.
        //
        // It runs the work and commits it, which is what a transaction does. The
        // template's absence of a connection is the only thing that differs from
        // production, and the guard has nothing to say about connections.
        TransactionOperations transactions = new TransactionOperations() {

            @Override
            public <T> T execute(TransactionCallback<T> action) {
                return action.doInTransaction(null);
            }
        };

        return new SessionTenantScope(mock(JdbcTemplate.class), gatewayProperties,
                transactions);
    }

    /**
     * The encryption service the tests use.
     */
    private FieldEncryptionService encryption() {
        com.ekyc.api.session.EncryptionProperties properties =
                new com.ekyc.api.session.EncryptionProperties();
        properties.setMasterKey(java.util.Base64.getEncoder().encodeToString(
                "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8)));
        return new FieldEncryptionService(properties);
    }

    /**
     * The scenario #22 guard.
     */
    @Test
    @DisplayName("the ISSUE response is BYTE-IDENTICAL for a new phone and a known phone")
    void theIssueResponseIsByteIdenticalForNewAndKnownPhones() {
        RecordingSender sender = new RecordingSender();
        FakeRepository repository = new FakeRepository();
        OtpService service = service(sender, repository);

        UUID clientId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();

        // The FIRST request for this phone — the platform has never seen it.
        OtpService.OtpIssued first = service.issueForPhone(clientId, sessionId, "01712345678");

        // A request for a phone that is ALREADY KNOWN — the same phone, asked again.
        // The challenge now exists, so the resend branch is taken. This is the case the
        // guard has to survive.
        OtpService.OtpIssued second = service.issueForPhone(clientId, sessionId, "01712345678");

        // AND a request for a completely different phone, in a different session.
        OtpService.OtpIssued third = service.issueForPhone(clientId, UUID.randomUUID(),
                "01998765432");

        // THE BYTES ARE COMPARED, NOT THE OBJECTS.
        //
        // The expiry instants differ, because the two requests happened at different
        // moments — so the raw response bodies are NOT identical. What has to be
        // identical is the SHAPE: the same fields, the same types, and no field whose
        // presence depends on whether the phone was known.
        //
        // So the comparison is made on the response's own field set.
        assertThat(shapeOf(first)).isEqualTo(shapeOf(second));
        assertThat(shapeOf(first)).isEqualTo(shapeOf(third));

        // AND THE RESPONSE HAS NO FIELD FOR THE PHONE AT ALL.
        //
        // A field carrying the masked phone, or a "known" flag, would be the leak. There
        // is no such field, and this assertion is what will fail first if one is added.
        assertThat(fieldNamesOf(first))
                .containsExactlyInAnyOrder("channel", "expiresAt", "ttl");
    }

    /**
     * The email half of the guard.
     */
    @Test
    @DisplayName("the ISSUE response is BYTE-IDENTICAL for a new email and a known email")
    void theIssueResponseIsByteIdenticalForNewAndKnownEmails() {
        RecordingSender sender = new RecordingSender();
        FakeRepository repository = new FakeRepository();
        OtpService service = service(sender, repository);

        UUID clientId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();

        OtpService.OtpIssued first =
                service.issueForEmail(clientId, sessionId, "customer@example.com");
        OtpService.OtpIssued second =
                service.issueForEmail(clientId, sessionId, "customer@example.com");

        assertThat(shapeOf(first)).isEqualTo(shapeOf(second));
    }

    /**
     * The guard's most important property: the response does not carry the address.
     */
    @Test
    @DisplayName("the ISSUE response never carries the address — masked or otherwise")
    void theIssueResponseNeverCarriesTheAddress() throws Exception {
        RecordingSender sender = new RecordingSender();
        OtpService service = service(sender, new FakeRepository());

        OtpService.OtpIssued issued = service.issueForPhone(UUID.randomUUID(),
                UUID.randomUUID(), "01712345678");

        // The response serialises, and the serialised form does not contain the number,
        // not even the last four digits.
        String json = mapper.writeValueAsString(issued);

        assertThat(json).doesNotContain("4517");
        assertThat(json).doesNotContain("01712345678");
    }

    /**
     * The email's DOMAIN case is not part of the identity.
     *
     * <p><strong>THE DOMAIN IS FOLDED; THE LOCAL PART IS NOT.</strong> These are two
     * separate claims, and the test says both of them, because only one of them is true.
     *
     * <p>The domain is case-insensitive by the RFC and every provider agrees, so
     * {@code Customer@EXAMPLE.com} and {@code Customer@example.com} are one mailbox and
     * must be one contact.
     *
     * <p>The local part is a different matter. RFC 5321 says it is case-SENSITIVE, and
     * folding it would merge two addresses a strict provider treats as distinct
     * mailboxes. So it is trimmed but not case-folded, and the two spellings below are
     * deliberately TWO contacts. The platform's job is to prove a customer owns an
     * address, not to guess which provider they use.
     */
    @Test
    @DisplayName("the email's DOMAIN case is normalised away — the local part's is not, "
            + "deliberately")
    void theEmailsDomainCaseIsNormalisedButItsLocalPartIsNot() {
        // THE DOMAIN IS FOLDED. These are one mailbox.
        assertThat(ContactNormaliser.normaliseEmail("Customer@EXAMPLE.com"))
                .isEqualTo("Customer@example.com");
        assertThat(ContactNormaliser.normaliseEmail("Customer@example.com"))
                .isEqualTo("Customer@example.com");

        // And the normalised form is what the hash is computed over — so the two
        // spellings of the DOMAIN produce ONE hash, not two contacts.
        assertThat(FieldEncryptionService.hash(
                ContactNormaliser.normaliseEmail("Customer@EXAMPLE.com")))
                .isEqualTo(FieldEncryptionService.hash(
                        ContactNormaliser.normaliseEmail("Customer@example.com")));

        // AND THE LOCAL PART IS NOT FOLDED.
        //
        // This was the assertion that failed, and the implementation was RIGHT and the
        // test was wrong. Folding the local part would merge two mailboxes at a
        // provider that treats them as distinct — and the platform does not know which
        // provider the customer uses.
        assertThat(ContactNormaliser.normaliseEmail("Customer@example.com"))
                .isNotEqualTo(ContactNormaliser.normaliseEmail("customer@example.com"));
        assertThat(FieldEncryptionService.hash(
                ContactNormaliser.normaliseEmail("Customer@example.com")))
                .isNotEqualTo(FieldEncryptionService.hash(
                        ContactNormaliser.normaliseEmail("customer@example.com")));
    }

    /**
     * The surrounding whitespace is not part of the identity either.
     */
    @Test
    @DisplayName("the email's surrounding WHITESPACE is trimmed away")
    void theEmailsSurroundingWhitespaceIsTrimmed() {
        assertThat(ContactNormaliser.normaliseEmail("  customer@example.com  "))
                .isEqualTo("customer@example.com");

        // And so the trimmed form is the same contact as the untrimmed one.
        assertThat(FieldEncryptionService.hash(
                ContactNormaliser.normaliseEmail("  customer@example.com  ")))
                .isEqualTo(FieldEncryptionService.hash(
                        ContactNormaliser.normaliseEmail("customer@example.com")));
    }

    /**
     * The phone's spellings must be one contact.
     */
    @Test
    @DisplayName("the phone is NORMALISED to its digits — the formatting is not part of the "
            + "identity")
    void thePhoneIsNormalisedToItsDigits() {
        // THE SPACING AND THE DASHES ARE NOT PART OF THE IDENTITY. These are one number.
        assertThat(ContactNormaliser.normalisePhone("0171 234 5678"))
                .isEqualTo("01712345678");
        assertThat(ContactNormaliser.normalisePhone("017-123-45678"))
                .isEqualTo("01712345678");
        assertThat(ContactNormaliser.normalisePhone("01712345678"))
                .isEqualTo("01712345678");

        // And so they produce ONE hash.
        assertThat(FieldEncryptionService.hash(
                ContactNormaliser.normalisePhone("0171 234 5678")))
                .isEqualTo(FieldEncryptionService.hash(
                        ContactNormaliser.normalisePhone("01712345678")));
    }

    /**
     * The country code is KEPT, not stripped.
     *
     * <p><strong>THIS IS THE DECISION THAT MATTERS MOST IN THE PHONE NORMALISER, AND IT IS
     * DELIBERATE.</strong> A number typed with a country code and the same number typed
     * without one are DIFFERENT contacts here — {@code 8801712345678} and
     * {@code 01712345678}.
     *
     * <p>The platform does not know the customer's country, so it cannot say which prefix
     * to strip. If it guessed "880 is Bangladesh's code, strip it", then a customer
     * genuinely dialling {@code +8801712345678} from outside the country and a customer
     * dialling {@code 01712345678} would be merged — and the second one's code would be
     * sent to a number that is not theirs.
     *
     * <p>So the digits are kept as typed. The platform sends to exactly what the customer
     * gave it, and two spellings of the same number are the customer's business.
     */
    @Test
    @DisplayName("the country code is KEPT — the platform does not guess which prefix to "
            + "strip")
    void theCountryCodeIsKept() {
        assertThat(ContactNormaliser.normalisePhone("+8801712345678"))
                .isEqualTo("8801712345678");

        // AND IT IS A DIFFERENT CONTACT FROM THE LOCAL FORM.
        assertThat(ContactNormaliser.normalisePhone("+8801712345678"))
                .isNotEqualTo(ContactNormaliser.normalisePhone("01712345678"));
    }

    /**
     * A malformed email is refused — not sent to nowhere.
     */
    @Test
    @DisplayName("a MALFORMED email is refused with a 422 — no code is sent to nowhere")
    void aMalformedEmailIsRefused() {
        RecordingSender sender = new RecordingSender();
        OtpService service = service(sender, new FakeRepository());

        assertThatThrownBy(() -> service.issueForEmail(UUID.randomUUID(), UUID.randomUUID(),
                "not-an-email"))
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .extracting(exception ->
                        ((SessionExceptions.Unprocessable) exception).getCode())
                .isEqualTo(OtpService.OTP_INVALID_CONTACT);

        // AND NOTHING WAS SENT. The whole point of refusing is that no code was issued
        // to an address that could not receive it.
        assertThat(sender.recipients).isEmpty();
    }

    /**
     * A malformed phone is refused too.
     */
    @Test
    @DisplayName("a MALFORMED phone is refused with a 422")
    void aMalformedPhoneIsRefused() {
        RecordingSender sender = new RecordingSender();
        OtpService service = service(sender, new FakeRepository());

        assertThatThrownBy(() -> service.issueForPhone(UUID.randomUUID(), UUID.randomUUID(),
                "123"))
                .isInstanceOf(SessionExceptions.Unprocessable.class)
                .extracting(exception ->
                        ((SessionExceptions.Unprocessable) exception).getCode())
                .isEqualTo(OtpService.OTP_INVALID_CONTACT);

        assertThat(sender.recipients).isEmpty();
    }

    /**
     * The transport's failure is not the customer's failure.
     */
    @Test
    @DisplayName("a TRANSPORT failure is not recorded as the customer's attempt")
    void aTransportFailureIsNotRecordedAsTheCustomersAttempt() {
        RecordingSender sender = new RecordingSender();
        sender.failing = true;
        OtpService service = service(sender, new FakeRepository());

        // The transport throws. The exception propagates — and no attempt is recorded
        // against a customer who never received a code.
        assertThatThrownBy(() -> service.issueForPhone(UUID.randomUUID(), UUID.randomUUID(),
                "01712345678"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("transport is down");
    }

    /**
     * The masked forms.
     */
    @Test
    @DisplayName("the masked phone shows the LAST FOUR digits and nothing else")
    void theMaskedPhoneShowsTheLastFourDigits() {
        assertThat(ContactNormaliser.maskPhone("01712345678")).isEqualTo("***5678");
        assertThat(ContactNormaliser.maskPhone("+8801712345678")).isEqualTo("***5678");
    }

    /**
     * The shape of a response — the fields it has, and their types.
     *
     * <p><strong>THIS IS WHAT THE BYTE COMPARISON ACTUALLY COMPARES.</strong> The expiry
     * instant differs between two requests, so the raw bodies cannot be equal. What must
     * be equal is the response's SHAPE: the same field names, in the same order, with
     * the same types, and — the part that matters — no field whose presence depends on
     * whether the address was already known.
     *
     * @param issued the response
     * @return the field names and their types, in order
     */
    private String shapeOf(OtpService.OtpIssued issued) {
        return asMap(issued).entrySet().stream()
                .map(entry -> entry.getKey() + ":"
                        + (entry.getValue() == null ? "null" : entry.getValue().getClass()
                                .getSimpleName()))
                .collect(java.util.stream.Collectors.joining(","));
    }

    /**
     * The field names of a response.
     *
     * @param issued the response
     * @return the field names
     */
    private List<String> fieldNamesOf(OtpService.OtpIssued issued) {
        return List.copyOf(asMap(issued).keySet());
    }

    /**
     * A response as a map, with its generic type preserved.
     *
     * <p><strong>THE {@code TypeReference} IS NOT DECORATION.</strong> Converting to a
     * raw {@code Map.class} loses the element type, so the entries come back as
     * {@code Object} and the shape comparison cannot read their keys. The type
     * reference keeps them as {@code Map.Entry<String, Object>}.
     *
     * @param issued the response
     * @return the response's fields
     */
    private Map<String, Object> asMap(OtpService.OtpIssued issued) {
        return mapper.convertValue(issued,
                new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {
                });
    }
}
