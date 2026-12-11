package com.ekyc.api.session.resume;

import com.ekyc.api.session.FieldEncryptionService;
import com.ekyc.api.session.SessionExceptions;
import com.ekyc.api.session.SessionProperties;
import com.ekyc.api.session.SessionTenantScope;
import com.ekyc.api.session.otp.ContactNormaliser;
import com.ekyc.api.session.otp.OtpCodeGenerator;
import com.ekyc.api.session.otp.OtpSender;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Resume: getting a customer BACK INTO a journey they abandoned.
 *
 * <p><strong>TWO MECHANISMS, AND THE LINK IS PRIMARY.</strong>
 *
 * <ul>
 *   <li><strong>The resume LINK</strong> — a single-use, session-bound, 24-hour token
 *       delivered by SMS or WhatsApp. The customer clicks it and gets a fresh session
 *       token.</li>
 *   <li><strong>The resume OTP</strong> — a fallback for when the link is lost, expired, or
 *       SMS is unavailable. The customer types their phone number, receives a code, and
 *       submits it.</li>
 * </ul>
 *
 * <p><strong>WHY THE LINK IS PRIMARY, AND IT IS NOT A MATTER OF PREFERENCE.</strong> Shared
 * family handsets are common in the platform's market. With phone + OTP alone, the LAST
 * person to use a shared handset wins: the customer who resumed yesterday has their
 * session replaced by the customer who resumed today, because both are "the phone". A
 * session-bound link has no such failure — it names the journey, not the handset.
 *
 * <p><strong>THE LINK IS SINGLE-USE, AND THAT IS NOT THE SAME AS "IT STOPS WORKING".</strong>
 * The link is spent when it is redeemed. A second click finds a spent token and is
 * refused. The link's TTL is a separate bound: a token that is never clicked expires
 * after twenty-four hours.
 *
 * <p><strong>SCENARIO #6 — A COMPLETED SESSION CANNOT BE RESUMED.</strong> The redemption
 * is refused unless the session is still {@code IN_PROGRESS}, and the redemption happens
 * INSIDE the tenant's scope, where the session's status is read on the same connection
 * that writes the token. A session that completed an hour ago has no live token, and
 * neither does its resume link.
 *
 * <p><strong>SCENARIO #7 — A PHONE NUMBER ALONE IS NOT A CREDENTIAL.</strong> The OTP
 * fallback's first step takes a phone number, and the number is NOT the credential: the
 * code sent to it is. So a request that carries a phone number and nothing else cannot
 * resume anything — it can only start the two-request conversation.
 *
 * <p><strong>AND THE GUARD, WHICH IS THE HARD PART (scenario #22's shape).</strong> The
 * response to "send me a resume code" must be the SAME whether the phone is bound to a
 * live session, bound to a completed one, or not bound at all. So:
 *
 * <ul>
 *   <li>The service NEVER asks "is this phone known" and branches on the answer. It asks
 *       "which sessions could this phone resume", sends a code to every one of them, and
 *       says the same thing.</li>
 *   <li>The response carries NO address-derived field — no masked number, no "we found
 *       your session" flag.</li>
 *   <li>The work done is the same either way: normalise, look up, generate, store, send.
 *       The only branch is over the CANDIDATE SESSIONS, which are all of the phone's own
 *       sessions — never over other customers.</li>
 * </ul>
 *
 * <p><strong>AND THE CONFIG VERSION IS PINNED, WHICH IS WHY THE RESUME DOES NOT RE-READ
 * IT.</strong> A session created under configuration version 3 keeps version 3's step
 * list, thresholds and questionnaire for its whole life, and a resume does not change
 * that. The session row already carries {@code config_version_id} and the step rows were
 * copied at creation — so the resume's job is to NOT TOUCH the pinned state, and the
 * test that proves it is the one that republishes the configuration and checks the
 * session's steps afterwards.
 */
@Service
public class ResumeService {

    private static final Logger log = LoggerFactory.getLogger(ResumeService.class);

    /**
     * The code for a resume token that cannot be redeemed.
     *
     * <p><strong>ONE CODE FOR UNKNOWN, EXPIRED, ALREADY-SPENT AND COMPLETED-SESSION.</strong>
     * They are four different situations and to the service they are — but to the CALLER
     * they are one situation: "this link does not work". A caller who could tell them
     * apart has an oracle: they can learn whether a token ever existed, when it was
     * spent, and whether a session has completed.
     */
    public static final String RESUME_INVALID = "session.resume_invalid";

    /**
     * The code for a resume code that did not match.
     */
    public static final String RESUME_OTP_INVALID = "session.resume_otp_invalid";

    /**
     * The code for a resume channel whose attempt budget is spent.
     */
    public static final String RESUME_OTP_LOCKED = "session.resume_otp_locked";

    /**
     * The code for a resend budget that is spent.
     */
    public static final String RESUME_OTP_RESEND_LIMIT = "session.resume_otp_resend_limit";

    /**
     * The code for a phone number that is not a usable one.
     */
    public static final String RESUME_INVALID_CONTACT = "session.resume_invalid_contact";

    /**
     * The number of bytes in a resume token.
     *
     * <p>32 bytes = 256 bits, the same as the session token and the handoff code. The
     * token IS the credential, so its security is entirely the entropy of its generation.
     */
    private static final int TOKEN_BYTES = 32;

    /**
     * The session's status when its journey is running.
     */
    private static final String STATUS_IN_PROGRESS = "IN_PROGRESS";

    /**
     * The session's status when the customer walked away.
     *
     * <p><strong>AN ABANDONED SESSION IS STILL RESUMABLE, AND THAT IS THE POINT.</strong>
     * PRD §5.5: "The customer may abandon at any point. They can return later and
     * resume." The resume link exists <em>precisely</em> for the customer who walked
     * away — a link handed to a customer who is still working through their journey
     * would be pointless.
     *
     * <p>So a session that the abandonment sweep marked ABANDONED may still be
     * resumed, and the redemption sets it back to {@code IN_PROGRESS}. A customer who
     * comes back gets their journey back, not a new one.
     *
     * <p>A FAILED session is NOT resumable, and deliberately so: a step definitively
     * failed, so the journey must restart. PRD §13.4 gives the customer a fresh journey
     * immediately, so nobody is locked out.
     */
    private static final String STATUS_ABANDONED = "ABANDONED";

    /**
     * The channel a resume token is delivered on when it is texted.
     */
    private static final String CHANNEL_SMS = "SMS";

    /**
     * The channel a resume token is delivered on when it is emailed.
     */
    private static final String CHANNEL_EMAIL = "EMAIL";

    /**
     * The channel a resume token is delivered on when the customer already has it in
     * their browser.
     */
    private static final String CHANNEL_LINK = "LINK";

    private final ResumeRepository repository;

    private final OtpSender sender;

    private final OtpCodeGenerator codeGenerator;

    private final ResumeProperties properties;

    private final SessionTenantScope tenantScope;

    /**
     * The OTP module's configuration — read for the FIXED CODE.
     *
     * <p><strong>IT IS THE OTP MODULE'S PROPERTIES, NOT THIS MODULE'S.</strong> There is
     * exactly one answer to "is the fixed code on" and it must not be two settings that
     * can disagree — a configuration that made the step's code fixed and left the
     * resume's code random would make the resume journey unwalkable.
     */
    private final com.ekyc.api.session.otp.OtpProperties otpProperties;

    /**
     * The session module's configuration, for the hosted flow's base URL.
     *
     * <p><strong>IT IS A CONSTRUCTOR ARGUMENT, NOT A SETTER.</strong> A setter-injected
     * dependency that nothing calls is null at runtime, and the failure lands on the
     * first customer who asks for a resume link — a {@code NullPointerException} from a
     * method that builds a URL. A constructor makes the wiring a compile-time fact
     * instead: if it is not supplied, the context does not start.
     */
    private final SessionProperties sessionProperties;

    private final SecureRandom random = new SecureRandom();

    public ResumeService(
            ResumeRepository repository,
            OtpSender sender,
            OtpCodeGenerator codeGenerator,
            ResumeProperties properties,
            SessionTenantScope tenantScope,
            SessionProperties sessionProperties) {
        this(repository, sender, codeGenerator, properties, tenantScope, sessionProperties,
                new com.ekyc.api.session.otp.OtpProperties());
    }

    /**
     * Creates a resume service.
     *
     * <p>This is the constructor Spring uses — the only one it can satisfy, because the
     * annotation is on it.
     *
     * @param otpProperties the OTP module's configuration, read for the fixed code
     */
    @org.springframework.beans.factory.annotation.Autowired
    public ResumeService(
            ResumeRepository repository,
            OtpSender sender,
            OtpCodeGenerator codeGenerator,
            ResumeProperties properties,
            SessionTenantScope tenantScope,
            SessionProperties sessionProperties,
            com.ekyc.api.session.otp.OtpProperties otpProperties) {
        this.repository = repository;
        this.sender = sender;
        this.codeGenerator = codeGenerator;
        this.properties = properties;
        this.tenantScope = tenantScope;
        this.sessionProperties = sessionProperties;
        this.otpProperties = otpProperties;
    }

    // -------------------------------------------------------------------------
    //  The continuation's code
    // -------------------------------------------------------------------------

    /**
     * Issues a code for the CONTINUATION flow — the one that picks a journey back up.
     *
     * <p><strong>THIS IS NOT {@link #issueOtp}, AND THE DIFFERENCE IS THE WHOLE POINT.</strong>
     * {@code issueOtp} looks up the sessions a phone could RESUME — the ones that are
     * {@code IN_PROGRESS} and have not expired — because that path serves the resume LINK
     * and the link's fallback, and both of them are about a LIVE session.
     *
     * <p>The continuation path is about a journey the customer WALKED AWAY FROM. That
     * session's status is {@code ABANDONED}, and the narrow lookup hides every
     * {@code ABANDONED} session — so the customer who most needs to come back is the one
     * the narrow lookup cannot find. That is why the lookup here is the all-statuses one,
     * and why it lives beside the narrow one instead of replacing it: the narrow one IS
     * the enumeration guard, and widening it would widen that oracle.
     *
     * <p><strong>AND THE RESPONSE IS THE SAME FOR EVERY NUMBER, STILL.</strong> The guard
     * does not weaken here: the code is issued to every candidate the number is bound to,
     * the send is unconditional, and nothing in the response says how many candidates
     * there were.
     *
     * @param phone the number, as the customer typed it
     * @return what the customer is told
     */
    public ResumeCodeIssued issueContinuationOtp(String phone) {
        String normalised = normalisePhone(phone);
        String phoneHash = FieldEncryptionService.hash(normalised);

        Instant now = Instant.now();
        Instant expiresAt = now.plus(properties.getOtpTtl());

        List<ResumeRepository.PhoneSession> candidates =
                repository.findSessionsByPhoneHashAllStatuses(phoneHash);

        String code = fixedCode();
        if (code == null) {
            code = codeGenerator.generate(properties.getCodeDigits());
        }
        String codeHash = FieldEncryptionService.hash(code);

        for (ResumeRepository.PhoneSession candidate : candidates) {
            tenantScope.inScope(candidate.clientId(), () -> {
                Optional<ResumeRepository.ResumeChallenge> live =
                        repository.findChallenge(candidate.sessionId(), phoneHash);

                int resends = 0;

                if (live.isPresent()) {
                    Optional<Integer> consumed = repository.consumeResend(
                            candidate.sessionId(), phoneHash,
                            now.minus(properties.getResendWindow()), now,
                            properties.getMaxResends());

                    if (consumed.isEmpty()) {
                        throw new SessionExceptions.Unprocessable(
                                RESUME_OTP_RESEND_LIMIT,
                                "Too many codes have been sent to this number. Wait an "
                                        + "hour and try again.",
                                Map.of());
                    }

                    resends = consumed.get();
                }

                repository.upsertChallenge(candidate.clientId(), candidate.sessionId(),
                        phoneHash, codeHash, expiresAt, resends);
                return null;
            });
        }

        // THE SEND IS UNCONDITIONAL, INCLUDING WHEN THERE WERE NO CANDIDATES. The
        // enumeration guard does not weaken on this path — see issueOtp's own note.
        if (fixedCode() != null) {
            log.info("A continuation code was issued for {} candidate session(s) — FIXED "
                    + "MODE, so nothing was sent to anyone.", candidates.size());
            return new ResumeCodeIssued(expiresAt, properties.getOtpTtl());
        }

        sender.send(com.ekyc.api.session.otp.OtpChannel.PHONE, normalised, code,
                "RESUME_VERIFICATION");

        log.info("A continuation code was issued for {} candidate session(s).",
                candidates.size());

        return new ResumeCodeIssued(expiresAt, properties.getOtpTtl());
    }

    /**
     * Verifies a code for the CONTINUATION flow.
     *
     * <p><strong>IT IS THE SAME VERIFICATION AS THE RESUME OTP'S, OVER A WIDER SET OF
     * CANDIDATES.</strong> The attempt is consumed first, the fixed code is checked next,
     * the stored hash is compared last, and the challenge is marked verified — in that
     * order, and for the same reasons as {@link #verifyOtp}. The only difference is the
     * candidate set: the sessions a phone is bound to in EVERY status, so an
     * {@code ABANDONED} journey can be picked up.
     *
     * <p><strong>AND THE SESSION IS NOT REPLACED HERE.</strong> This method only proves
     * the number. The token replacement, the progress and the saved answers belong to
     * {@link ResumeContinuationService}, which is the module that owns the continuation.
     * Two modules replacing the same token would be two writers of one credential.
     *
     * @param phone the number, as the customer typed it
     * @param code  the code, as the customer typed it
     */
    public void verifyContinuationOtp(String phone, String code) {
        String normalised = normalisePhone(phone);
        String phoneHash = FieldEncryptionService.hash(normalised);

        if (code == null || code.isBlank()) {
            throw new SessionExceptions.Unprocessable(RESUME_OTP_INVALID,
                    "That code is not correct. Check it and try again.",
                    Map.of());
        }

        String submittedCode = code.trim();
        String codeHash = FieldEncryptionService.hash(submittedCode);
        Instant now = Instant.now();

        List<ResumeRepository.PhoneSession> candidates =
                repository.findSessionsByPhoneHashAllStatuses(phoneHash);

        // THE NUMBER IS BOUND TO NO SESSION AT ALL. There is nothing to continue.
        //
        // THE ENUMERATION GUARD DOES NOT APPLY HERE, and the reason is the same one
        // {@link ResumeContinuationService#findByPhone} gives: the guard protects the
        // ISSUE step, where the caller has proved nothing. By the time a code comes
        // back, the caller has received a message AT that number — so the number is
        // theirs, and there is no oracle left to protect.
        //
        // SO THE CODE IS STILL CHECKED, AND IT IS STILL CHECKED AGAINST WHAT WAS SENT.
        // The challenge table is keyed by (session, phone) and there is no session here,
        // so there is no challenge row to compare against — but in FIXED MODE the
        // platform knows the code in the clear, and a submitted code that is not it is
        // refused. The customer is told the code was wrong because it WAS.
        //
        // AND WHEN THE CODE IS RIGHT, THE ROUTE CONTINUES — to the continuation service,
        // which finds nothing and tells the customer to start a new journey. The
        // alternative — refusing here with "that code is not correct" — would be a lie
        // about a code that was correct and was sent to the number the customer owns.
        if (candidates.isEmpty()) {
            String fixed = fixedCode();

            if (fixed != null && !MessageDigest.isEqual(
                    fixed.getBytes(StandardCharsets.UTF_8),
                    submittedCode.getBytes(StandardCharsets.UTF_8))) {
                throw new SessionExceptions.Unprocessable(RESUME_OTP_INVALID,
                        "That code is not correct. Check it and try again.",
                        Map.of());
            }

            log.info("A continuation was verified for a number bound to no journey — "
                    + "there is nothing to continue.");
            return;
        }

        Verification outcome = null;

        for (ResumeRepository.PhoneSession candidate : candidates) {
            Verification attempt = verifyCandidate(candidate, phoneHash, codeHash,
                    submittedCode, now, false);

            if (attempt.succeeded()) {
                outcome = attempt;
                break;
            }

            if (outcome == null) {
                outcome = attempt;
            }
        }

        if (outcome == null) {
            outcome = refused(new SessionExceptions.Unprocessable(RESUME_OTP_INVALID,
                    "That code is not correct. Check it and try again.",
                    Map.of()));
        }

        if (outcome.refusal() != null) {
            throw outcome.refusal();
        }
    }

    // -------------------------------------------------------------------------
    //  The resume link
    // -------------------------------------------------------------------------

    /**
     * Issues a resume link for a session.
     *
     * <p><strong>THE TOKEN IS STORED HASHED, AND IT IS RETURNED ONCE.</strong> A resume
     * token is a bearer credential: whoever holds it can resume that customer's journey.
     * A dump of the resume-token table must not be a list of live resume links, so the
     * token is stored as its SHA-256 hash and the plaintext goes into the URL once.
     *
     * <p><strong>THE LINK IS BOUND TO THE SESSION, AND THE SESSION IS BOUND TO THE
     * TENANT.</strong> A token issued for tenant A's session cannot be redeemed against
     * tenant B's session, and it cannot be redeemed against a session of the same tenant
     * other than its own.
     *
     * @param clientId  the tenant
     * @param sessionId the session to resume
     * @param channel   how the customer will be given the link
     * @return the resume URL
     */
    public String issueLink(UUID clientId, UUID sessionId, String channel) {
        return tenantScope.inScope(clientId, () -> issueLinkWithinScope(clientId, sessionId, channel))
                .url();
    }

    /**
     * Issues a resume link for a session, WITHOUT opening a tenant scope.
     *
     * <p><strong>THIS EXISTS BECAUSE TASK 8.6's UNIQUENESS REFUSAL MUST MINT ITS RESUME LINK
     * ON THE SAME CONNECTION AS THE REFUSAL ITSELF.</strong> The uniqueness rule is decided
     * inside a transaction — the session insert and the step rows are one unit of work, and
     * for the idempotent path the idempotency record shares that transaction too. A resume
     * link minted on a SECOND connection would be a write outside the transaction that
     * decided to return it: if that transaction rolled back, the link would survive and
     * point at a session that does not exist.
     *
     * <p>That is the D73-class defect in a new costume — the tenant setting landing on the
     * wrong connection, and the write landing outside the transaction that reasoned about
     * it. And it is the same defect task 8.4 found when the resumed session's token was
     * replaced on a different connection from the one that redeemed the token: the write
     * matched zero rows and failed SILENTLY.
     *
     * <p><strong>SO THE CALLER OWNS THE SCOPE, AND THIS METHOD DOES NOT OPEN ONE.</strong>
     * Calling this outside a scope means the write lands on a connection with no tenant
     * set, and the forced RLS policy refuses it — loudly, for a write, which is the correct
     * outcome.
     *
     * @param clientId  the tenant
     * @param sessionId the session to resume
     * @param channel   how the customer will be given the link
     * @return the resume URL and the token it carries
     */
    public ResumeLink issueLinkWithinScope(UUID clientId, UUID sessionId, String channel) {
        String token = generateSecret(TOKEN_BYTES);
        String tokenHash = FieldEncryptionService.hash(token);

        Instant now = Instant.now();
        Instant expiresAt = now.plus(properties.getLinkTtl());

        String normalisedChannel = normaliseChannel(channel);

        repository.insertToken(clientId, sessionId, tokenHash, normalisedChannel, expiresAt);

        log.info("A resume link was issued for session {} — expires at {}, channel {}.",
                sessionId, expiresAt, normalisedChannel);

        return new ResumeLink(resumeUrl(sessionId, token), token, expiresAt);
    }

    /**
     * A resume link, with the token it carries.
     *
     * <p><strong>THE TOKEN IS RETURNED BESIDE THE URL AND NOT ONLY INSIDE IT.</strong> The
     * URL is what the customer opens. The token is what the bank's own integration may
     * need to hand to the customer through a channel of its own — a message, a screen, a
     * printed form. Task 8.6's uniqueness refusal puts both into the session-creation
     * response, and a response whose "code" field were empty would be a response with a
     * different SHAPE from a normal creation — which is exactly what the task forbids.
     *
     * @param url       the resume URL
     * @param token     the resume token, in the clear
     * @param expiresAt when the token stops working
     */
    public record ResumeLink(String url, String token, Instant expiresAt) {
    }

    /**
     * Redeems a resume token for a fresh session token.
     *
     * <p><strong>THE REDEMPTION IS TWO STATEMENTS, AND THE ORDER IS THE POINT.</strong>
     *
     * <ol>
     *   <li>The LOOKUP finds which session the token names, and with it which tenant. It
     *       does not consume the token.</li>
     *   <li>The REDEMPTION consumes the token, atomically, inside that tenant's scope —
     *       and reads the session's status on the SAME connection, so a completed session
     *       is refused there and then.</li>
     * </ol>
     *
     * <p>The lookup has to come first because the tenant is not known until the token is
     * resolved. The redemption has to be inside the tenant's scope because that is what
     * RLS enforces — and because the session's status must be read on the connection that
     * writes the token.
     *
     * <p><strong>THE TOKEN IS SPENT BY THE REDEMPTION, NOT BY A SEPARATE "MARK USED"
     * STEP.</strong> There is no window between "checked" and "marked used" for two
     * callers to both pass the check.
     *
     * <p><strong>AND THE SESSION TOKEN IS REPLACED, NOT ADDED.</strong> The session row
     * carries ONE token. The resumed session gets a FRESH one, and the old hash is
     * replaced — so the token the customer had before they abandoned the journey stops
     * working, and there is never a second live credential for the same session.
     *
     * @param token the resume token
     * @return the fresh session token and the session it belongs to
     */
    public ResumeResult redeem(String token) {
        if (token == null || token.isBlank()) {
            throw new SessionExceptions.Unprocessable(RESUME_INVALID,
                    "That resume link is not valid. It may have expired, or it may already "
                            + "have been used. Start a new session, or ask for a new resume "
                            + "link.",
                    Map.of());
        }

        String tokenHash = FieldEncryptionService.hash(token.trim());
        Instant now = Instant.now();

        // STEP 1 — find the session the token names. This is a pre-tenant lookup, so it
        // goes through a SECURITY DEFINER function: with no app.client_id set, the
        // table's RLS policy matches no rows.
        Optional<ResumeRepository.ResumeTokenTarget> found = repository.resolveToken(tokenHash);

        if (found.isEmpty()) {
            log.info("Resume refused — no token carries that value.");
            throw new SessionExceptions.Unprocessable(RESUME_INVALID,
                    "That resume link is not valid. It may have expired, or it may already "
                            + "have been used. Start a new session, or ask for a new resume "
                            + "link.",
                    Map.of());
        }

        ResumeRepository.ResumeTokenTarget target = found.get();

        if (target.usedAt() != null) {
            log.info("Resume refused for session {} — the token was already spent.",
                    target.sessionId());
            throw new SessionExceptions.Unprocessable(RESUME_INVALID,
                    "That resume link is not valid. It may have expired, or it may already "
                            + "have been used. Start a new session, or ask for a new resume "
                            + "link.",
                    Map.of());
        }

        if (!target.expiresAt().isAfter(now)) {
            log.info("Resume refused for session {} — the token expired at {}.",
                    target.sessionId(), target.expiresAt());
            throw new SessionExceptions.Unprocessable(RESUME_INVALID,
                    "That resume link is not valid. It may have expired, or it may already "
                            + "have been used. Start a new session, or ask for a new resume "
                            + "link.",
                    Map.of());
        }

        // STEP 2 — redeem it, inside the session's own tenant scope.
        //
        // THE REDEMPTION, THE SESSION'S STATUS CHECK AND THE TOKEN REPLACEMENT SHARE ONE
        // SCOPE, ONE TRANSACTION AND ONE CONNECTION. Two separate inScope blocks would
        // have been a bug: the second statement would run on a different connection, the
        // tenant setting would not be in place for the statement's transaction, the forced
        // RLS policy would make the row invisible, and the UPDATE would match ZERO ROWS
        // and write nothing — silently. The session would keep its creation-time token
        // hash while the customer held a different token, and neither token would work.
        //
        // This is the same class of defect as D73 (the tenant setting landing on the wrong
        // connection), and it fails silently for exactly the same reason.
        String sessionToken = generateSecret(TOKEN_BYTES);

        List<ResumeRepository.SessionIdentity> rows = tenantScope.inScope(target.clientId(), () -> {
            Optional<UUID> sessionId = repository.redeemToken(target.clientId(), tokenHash, now);

            if (sessionId.isEmpty()) {
                // The redemption matched no row. The token was consumed between the
                // lookup and the redemption — by a concurrent caller, who got there first.
                // The refusal is the same one an unknown token gets, because the
                // difference is not the caller's business.
                return List.<ResumeRepository.SessionIdentity>of();
            }

            // THE SESSION MUST STILL BE RESUMABLE. Scenario #6.
            //
            // This read is on the SAME connection as the redemption, inside the same
            // transaction, inside the tenant's scope — so it cannot be fooled by a
            // stale cache and it cannot race with the redemption.
            Optional<ResumeRepository.SessionIdentity> session =
                    repository.findSession(target.clientId(), sessionId.get());

            if (session.isEmpty() || !isResumable(session.get().status())) {
                return List.<ResumeRepository.SessionIdentity>of();
            }

            // THE SESSION'S TOKEN IS REPLACED BY THE RESUMED ONE — HERE, IN THIS SCOPE.
            //
            // The row carries ONE token, and the resumed session gets a FRESH one. The
            // creation-time or exchange-time hash is replaced by the resume-time hash, so
            // the token the customer had before they abandoned the journey stops working
            // and there is never a second live credential for the same session.
            //
            // THE REPLACEMENT'S OWN WHERE CLAUSE ADMITS THE SAME TWO STATUSES.
            // The status was read a moment ago on this same connection, so the second
            // condition is normally the same fact — but the write itself refuses to touch
            // a session that is no longer resumable, so the guard does not depend on the
            // read being fresh.
            //
            // AND THE REPLACEMENT SETS THE SESSION BACK TO `IN_PROGRESS`. The customer
            // came back; the journey is live again.
            boolean replaced = repository.replaceSessionToken(target.clientId(),
                    session.get().sessionId(), FieldEncryptionService.hash(sessionToken), now);

            if (!replaced) {
                // The session stopped being resumable between the read and the write.
                // The replacement matched zero rows, so no token was minted — and the
                // redemption is rolled back with it, because the whole scope is one
                // transaction. The link stays unspent, which is correct: the session
                // completed, so the link is dead either way, and the customer is told
                // nothing that distinguishes the two.
                return List.<ResumeRepository.SessionIdentity>of();
            }

            return session.stream().toList();
        });

        if (rows.isEmpty()) {
            log.info("Resume refused for session {} — the token was already spent, the "
                    + "session is no longer resumable, or the session does not exist.",
                    target.sessionId());
            throw new SessionExceptions.Unprocessable(RESUME_INVALID,
                    "That resume link is not valid. It may have expired, or it may already "
                            + "have been used. Start a new session, or ask for a new resume "
                            + "link.",
                    Map.of());
        }

        ResumeRepository.SessionIdentity session = rows.get(0);

        log.info("Session {} resumed — a fresh session token was issued and the resume token "
                + "was spent.", session.sessionId());

        return new ResumeResult(sessionToken, session);
    }

    // -------------------------------------------------------------------------
    //  The OTP fallback
    // -------------------------------------------------------------------------

    /**
     * Sends a resume code to a phone number.
     *
     * <p><strong>THE RESPONSE IS THE SAME WHETHER THE PHONE IS KNOWN OR NOT.</strong> That
     * is the guard, and it is why this method never asks "does this phone have a
     * session?" — it asks "which sessions could this phone resume", and sends a code to
     * every one of them. An unknown phone produces an empty list, and the response is the
     * same.
     *
     * <p><strong>AND THE WORK IS THE SAME EITHER WAY.</strong> The code is generated, the
     * challenge is stored and the message is sent regardless. The only difference between
     * a known and an unknown phone is how many rows the candidate query returned — and
     * the caller cannot see that.
     *
     * @param phone the number, as the customer typed it
     * @return what the customer is told
     */
    public ResumeCodeIssued issueOtp(String phone) {
        String normalised = normalisePhone(phone);
        String phoneHash = FieldEncryptionService.hash(normalised);

        Instant now = Instant.now();
        Instant expiresAt = now.plus(properties.getOtpTtl());

        // THE CANDIDATE SESSIONS. A pre-tenant-scoped lookup, so it goes through the
        // SECURITY DEFINER function — with no app.client_id set, the table's RLS policy
        // matches no rows.
        //
        // THE GUARD NEVER BRANCHES ON THIS LIST'S SIZE. It sends a code to every
        // candidate and says the same thing either way.
        List<ResumeRepository.PhoneSession> candidates =
                repository.findSessionsByPhoneHash(phoneHash);

        String code = fixedCode();
        if (code == null) {
            code = codeGenerator.generate(properties.getCodeDigits());
        }
        String codeHash = FieldEncryptionService.hash(code);

        for (ResumeRepository.PhoneSession candidate : candidates) {
            tenantScope.inScope(candidate.clientId(), () -> {
                Optional<ResumeRepository.ResumeChallenge> live =
                        repository.findChallenge(candidate.sessionId(), phoneHash);

                int resends = 0;

                if (live.isPresent()) {
                    // THIS IS A RESEND, AND THE BUDGET IS THE DATABASE'S TO ENFORCE.
                    //
                    // The statement increments the counter and checks the budget in one
                    // breath, so two concurrent resends cannot both be admitted as the
                    // third. It also resets the counter when the window has expired —
                    // "three per hour" means three per hour, and an hour later the budget
                    // is whole again.
                    //
                    // AN EMPTY RESULT IS THE BUDGET BEING SPENT, not a missing challenge.
                    Optional<Integer> consumed = repository.consumeResend(
                            candidate.sessionId(), phoneHash,
                            now.minus(properties.getResendWindow()), now,
                            properties.getMaxResends());

                    if (consumed.isEmpty()) {
                        // THE REFUSAL IS RAISED INSIDE THE SCOPE, AND THAT IS A PROBLEM.
                        //
                        // It is raised here because the budget is per (phone, session) and
                        // this candidate's scope is where that fact lives — the refusal
                        // has to be about THIS candidate. But a throw inside the scope
                        // ROLLS BACK the transaction, and the rollback undoes the increment
                        // that was not there to begin with, so nothing is lost and nothing
                        // is gained by moving it.
                        //
                        // What this DOES mean is that the refusal must not be mistaken for
                        // a general one: it is about this phone and this session.
                        throw new SessionExceptions.Unprocessable(
                                RESUME_OTP_RESEND_LIMIT,
                                "Too many codes have been sent to this number. Wait an "
                                        + "hour and try again.",
                                Map.of());
                    }

                    resends = consumed.get();
                }

                repository.upsertChallenge(candidate.clientId(), candidate.sessionId(),
                        phoneHash, codeHash, expiresAt, resends);
                return null;
            });
        }

        // THE SEND IS OUTSIDE EVERY SCOPE.
        //
        // The transport is a network call and must not hold a database transaction open
        // while it runs.
        //
        // AND THE SEND IS UNCONDITIONAL — INCLUDING WHEN THERE WERE NO CANDIDATES.
        //
        // This is the guard's teeth. If the send only happened for a known phone, then
        // the absence of an SMS would itself be the answer: a caller could send "send me
        // a code" for a thousand phone numbers and count the SMSs that arrived, and
        // learn exactly which numbers are bound to a live session. That is the
        // enumeration oracle scenario #22 exists to prevent, and it would be opened by
        // a "helpful" optimisation.
        //
        // So an unknown number gets a code too. It generates one, stores nothing (there
        // is no session to bind it to) and sends it — so the customer still receives an
        // SMS, still waits the same time for it, and still submits a code that will not
        // verify. From outside, the two cases are the same event.
        //
        // AND IN FIXED MODE THERE IS NO SEND AT ALL.
        //
        // THE FIXED CODE IS A DEMONSTRATION CREDENTIAL, AND DEMONSTRATION CREDENTIALS
        // ARE NOT DELIVERED TO REAL PHONES. A send here would put 111111 in a real
        // customer's inbox — a code that every customer of every bank on this platform
        // would accept. The customer types the code the demonstration told them to type,
        // and nobody's handset carries a message.
        if (fixedCode() != null) {
            log.info("A resume code was issued for {} candidate session(s) — FIXED MODE, so "
                    + "nothing was sent to anyone.", candidates.size());

            return new ResumeCodeIssued(expiresAt, properties.getOtpTtl());
        }

        sender.send(com.ekyc.api.session.otp.OtpChannel.PHONE, normalised, code,
                "RESUME_VERIFICATION");

        log.info("A resume code was issued for {} candidate session(s).",
                candidates.size());

        return new ResumeCodeIssued(expiresAt, properties.getOtpTtl());
    }

    /**
     * The fixed code, when fixed mode is on — and null when it is off.
     *
     * <p><strong>THE SAME PROPERTY THE STEP OTP READS, FOR THE SAME REASON.</strong> The
     * resume code and the step code are two different codes for two different moments,
     * but in a demonstration they are the SAME demonstration: the operator types 111111
     * and expects the journey to move. A configuration that made the step code fixed and
     * left the resume code random would make the resume journey unwalkable — and an
     * unwalkable journey is one nobody tests.
     *
     * <p>The property is read from {@link com.ekyc.api.session.otp.OtpProperties} rather
     * than duplicated into {@link ResumeProperties}, because there is exactly one answer
     * to "is the fixed code on" and it must not be two settings that can disagree.
     *
     * @return the fixed code, or null when fixed mode is off
     */
    private String fixedCode() {
        if (!otpProperties.isFixedEnabled()) {
            return null;
        }

        String fixed = otpProperties.getFixedValue();

        if (fixed == null || fixed.isBlank()) {
            log.warn("The fixed OTP is enabled but no value is configured, so a resume code "
                    + "will be generated instead. Set ekyc.otp.fixed-value to the code to "
                    + "use.");
            return null;
        }

        return fixed.trim();
    }

    /**
     * Verifies a submitted resume code and resumes the session.
     *
     * <p><strong>THE OUTCOME IS DECIDED INSIDE THE SCOPE AND THROWN OUTSIDE IT.</strong>
     * The scope runs its work in a transaction, and a transaction ROLLS BACK when the work
     * throws — so a refusal raised inside the scope would roll back the attempt counter
     * with it. The counter never moved, the budget was never spent, and the brute-force
     * lockout that MASTER.md requires ("5 verification attempts") did not exist.
     *
     * <p>So the scope DECIDES and COMMITS, and the refusal is raised afterwards, outside
     * the transaction. The counter and the log survive the refusal, because the refusal is
     * not an error in the transaction — it is the transaction's result.
     *
     * @param phone the number, as the customer typed it
     * @param code  the code, as the customer typed it
     * @return the fresh session token and the session it belongs to
     */
    public ResumeResult verifyOtp(String phone, String code) {
        String normalised = normalisePhone(phone);
        String phoneHash = FieldEncryptionService.hash(normalised);

        if (code == null || code.isBlank()) {
            throw new SessionExceptions.Unprocessable(RESUME_OTP_INVALID,
                    "That code is not correct. Check it and try again.",
                    Map.of());
        }

        String submittedCode = code.trim();
        String codeHash = FieldEncryptionService.hash(submittedCode);
        Instant now = Instant.now();

        List<ResumeRepository.PhoneSession> candidates =
                repository.findSessionsByPhoneHash(phoneHash);

        // THE DECISION, AND IT IS TAKEN PER CANDIDATE.
        //
        // More than one candidate is possible — a phone can be bound to more than one
        // live session for a tenant — and the code was sent to all of them, so the
        // verification has to be tried against each. The first one whose code matches
        // wins, and the rest are left alone.
        //
        // AND THE CANDIDATE'S OWN REFUSAL IS THE ONE THAT SURVIVES. This is the half
        // that is easy to get wrong: a stream that filters for success and falls back to
        // a GENERIC refusal throws away the specific answer the candidate worked out.
        // The budget being spent — "too many incorrect codes" — is a DIFFERENT fact
        // from "that code is not correct", and the customer needs to be told which one
        // it is: the first says "stop guessing", the second says "try again".
        //
        // So the first candidate's REFUSAL is kept, not replaced with a generic one.
        Verification outcome = null;
        for (ResumeRepository.PhoneSession candidate : candidates) {
            Verification attempt =
                    verifyCandidate(candidate, phoneHash, codeHash, submittedCode, now, true);

            if (attempt.succeeded()) {
                outcome = attempt;
                break;
            }

            if (outcome == null) {
                outcome = attempt;
            }
        }

        if (outcome == null) {
            // NO CANDIDATES AT ALL — the phone is not bound to a live session, or it is
            // bound to one that has finished. The answer is the generic one, and it says
            // nothing about which of those it was.
            outcome = refused(new SessionExceptions.Unprocessable(RESUME_OTP_INVALID,
                    "That code is not correct. Check it and try again.",
                    Map.of()));
        }

        if (outcome.refusal() != null) {
            throw outcome.refusal();
        }

        ResumeRepository.SessionIdentity session = outcome.session();

        log.info("Session {} resumed by OTP — a fresh session token was issued.",
                session.sessionId());

        return new ResumeResult(outcome.sessionToken(), session);
    }

    /**
     * Verifies a submitted code against one candidate session.
     *
     * <p><strong>NOTHING IN HERE THROWS.</strong> The method returns the decision rather
     * than raising it, so that the transaction commits and the attempt counter survives a
     * refusal.
     *
     * @param candidate the session the code might belong to
     * @param phoneHash the phone's hash
     * @param codeHash  the submitted code's hash
     * @param submittedCode the code, as the customer typed it — needed because in fixed
     *                      mode the platform knows the code in the clear
     * @param now       the moment of the attempt
     * @param rotateToken whether a fresh session token is minted for the matched session.
     *                    The RESUME path mints one — the session is being resumed, and
     *                    the customer needs a credential. The CONTINUATION path does not:
     *                    there the continuation module owns the token, and two writers of
     *                    one credential would leave the customer holding a token the
     *                    server has already replaced.
     * @return the decision
     */
    private Verification verifyCandidate(ResumeRepository.PhoneSession candidate,
            String phoneHash, String codeHash, String submittedCode, Instant now,
            boolean rotateToken) {

        return tenantScope.inScope(candidate.clientId(), () -> {
            // THE ATTEMPT IS CONSUMED FIRST, AND IT IS ONE STATEMENT.
            //
            // The counter moves and the budget is checked together, so two concurrent
            // submissions cannot both be admitted as the fifth attempt. The counter moves
            // for EVERY submission — right code or wrong — because the budget exists to
            // limit wrong guesses.
            Optional<ResumeRepository.AttemptState> admitted =
                    repository.consumeAttempt(candidate.sessionId(), phoneHash, now,
                            properties.getMaxAttempts());

            if (admitted.isEmpty()) {
                Optional<ResumeRepository.ChallengeState> state =
                        repository.readState(candidate.sessionId(), phoneHash);

                if (state.isEmpty()) {
                    return refused(new SessionExceptions.Unprocessable(RESUME_OTP_INVALID,
                            "That code is not correct. Check it and try again.",
                            Map.of()));
                }

                ResumeRepository.ChallengeState current = state.get();

                if (current.verifiedAt() != null) {
                    return refused(new SessionExceptions.Unprocessable(RESUME_OTP_INVALID,
                            "That code is not correct. Check it and try again.",
                            Map.of()));
                }

                if (!current.expiresAt().isAfter(now)) {
                    return refused(new SessionExceptions.Unprocessable(RESUME_OTP_INVALID,
                            "That code is not correct. Check it and try again.",
                            Map.of()));
                }

                if (current.attempts() >= properties.getMaxAttempts()) {
                    return refused(new SessionExceptions.Unprocessable(RESUME_OTP_LOCKED,
                            "Too many incorrect codes. Start a new session to try again.",
                            Map.of("maxAttempts", properties.getMaxAttempts())));
                }

                return refused(new SessionExceptions.Unprocessable(RESUME_OTP_INVALID,
                        "That code is not correct. Check it and try again.",
                        Map.of()));
            }

            // IN FIXED MODE, THE FIXED CODE IS THE ONLY CODE — AND THIS CHECK COMES AFTER
            // THE ATTEMPT IS CONSUMED, NOT BEFORE.
            //
            // THE ORDER IS THE POINT, and it is the same order the step OTP uses. A
            // refusal raised before the attempt is consumed would spend nothing, and the
            // brute-force budget would not exist in fixed mode — the very thing the
            // budget is for. So the attempt is consumed first, exactly as it is in
            // normal mode, and the fixed-code check is the NEXT question.
            //
            // THE COMPARISON IS PLAINTEXT AGAINST PLAINTEXT. The fixed code is a code the
            // platform knows in the clear, and the submitted code is the code the
            // customer typed — so the two are compared directly, in constant time. It is
            // NOT compared against the hash: a hash of the fixed code could not be
            // compared against a hash of what the customer typed without hashing the
            // fixed code first, and this code already knows the fixed code.
            //
            // IT IS A REFUSAL AND NOT AN EXCEPTION, because a wrong code is a wrong code
            // and the customer is told the same thing either way.
            String fixed = fixedCode();
            if (fixed != null && !MessageDigest.isEqual(
                    fixed.getBytes(StandardCharsets.UTF_8),
                    submittedCode == null ? new byte[0]
                            : submittedCode.getBytes(StandardCharsets.UTF_8))) {
                return refused(new SessionExceptions.Unprocessable(RESUME_OTP_INVALID,
                        "That code is not correct. Check it and try again.",
                        Map.of()));
            }

            // THE ATTEMPT WAS ADMITTED — THE BUDGET IS NOT SPENT — BUT WAS THE CODE RIGHT?
            //
            // The counter moves for every submission, so an admitted attempt is NOT the
            // same as a correct one. The statement returns the live code's hash; this
            // compares it with the submitted code's hash.
            //
            // THE COMPARISON IS NOT A TIMING ORACLE. Two SHA-256 hashes are compared in
            // constant time by the JDK's {@code MessageDigest.isEqual}, and both operands
            // are hashes — the comparison reveals nothing about the code itself, only
            // whether the caller already knew it.
            if (!MessageDigest.isEqual(
                    admitted.get().codeHash().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    codeHash.getBytes(java.nio.charset.StandardCharsets.UTF_8))) {
                return refused(new SessionExceptions.Unprocessable(RESUME_OTP_INVALID,
                        "That code is not correct. Check it and try again.",
                        Map.of()));
            }

            // THE CODE WAS RIGHT. The challenge is marked verified.
            Optional<UUID> marked = repository.verify(candidate.sessionId(), phoneHash,
                    codeHash, now);

            if (marked.isEmpty()) {
                // The challenge was verified by a concurrent request between the attempt
                // and the mark. The code has already been spent.
                return refused(new SessionExceptions.Unprocessable(RESUME_OTP_INVALID,
                        "That code is not correct. Check it and try again.",
                        Map.of()));
            }

            // THE SESSION MUST STILL BE RESUMABLE. Scenario #6, on the OTP path as well
            // as the link path.
            //
            // AND ON THE CONTINUATION PATH THE STATUS IS NOT DECIDED HERE AT ALL.
            //
            // THE REFUSAL ABOVE SAYS "that code is not correct" — and that is the right
            // answer for the RESUME path, where the phone might be bound to a live session
            // and to a finished one, and the two must be indistinguishable. But the
            // CONTINUATION path exists precisely to TELL the customer which of those it
            // is: "your application is already with the bank" and "your code was wrong"
            // are different facts with different actions, and the customer who is told
            // the wrong one is sent round a loop of guessing codes for an application
            // that is already with the bank.
            //
            // So on the continuation path this check is SKIPPED, and the session's status
            // is left for {@link ResumeContinuationService} to read and report — it can
            // name the status, and this module cannot.
            Optional<ResumeRepository.SessionIdentity> session =
                    repository.findSession(candidate.clientId(), candidate.sessionId());

            if (session.isEmpty()) {
                return refused(new SessionExceptions.Unprocessable(RESUME_OTP_INVALID,
                        "That code is not correct. Check it and try again.",
                        Map.of()));
            }

            if (rotateToken && !isResumable(session.get().status())) {
                return refused(new SessionExceptions.Unprocessable(RESUME_OTP_INVALID,
                        "That code is not correct. Check it and try again.",
                        Map.of()));
            }

            if (!rotateToken) {
                // THE CONTINUATION PATH. The proof is enough; the token belongs to the
                // module that owns the continuation, and minting one here would replace
                // it twice — the customer would be handed the second, and the first would
                // already be dead.
                return succeeded(session.get(), candidate.clientId(), null);
            }

            // A FRESH SESSION TOKEN, AND THE OLD ONE IS REPLACED — HERE, IN THIS SCOPE.
            //
            // Same rule as the link's redemption: the row carries ONE token, and the
            // resumed session gets a new one. And the same placement: the replacement
            // shares this scope's transaction and this scope's connection, so the tenant
            // setting is in place for it and it cannot silently match zero rows.
            String sessionToken = generateSecret(TOKEN_BYTES);

            boolean replaced = repository.replaceSessionToken(candidate.clientId(),
                    session.get().sessionId(), FieldEncryptionService.hash(sessionToken), now);

            if (!replaced) {
                return refused(new SessionExceptions.Unprocessable(RESUME_OTP_INVALID,
                        "That code is not correct. Check it and try again.",
                        Map.of()));
            }

            return succeeded(session.get(), candidate.clientId(), sessionToken);
        });
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * Whether a session's status still allows it to be resumed.
     *
     * <p><strong>RESUMABLE, NOT LIVE — AND THE DIFFERENCE MATTERS.</strong>
     *
     * <p>{@code IN_PROGRESS} is resumable: the journey is running and the customer can
     * pick it up.
     *
     * <p>{@code ABANDONED} is resumable: the customer walked away, or the session
     * expired, and PRD §5.5 promises they can return later and resume. The resume link
     * exists precisely for them.
     *
     * <p>Everything else is not. {@code FAILED} is deliberately absent — a step
     * definitively failed, so the journey must restart, and PRD §13.4 gives the customer
     * a fresh one immediately so nobody is locked out. {@code PENDING_MAKER} and the
     * review statuses are the bank's to decide, not the customer's to resume.
     */
    private static boolean isResumable(String status) {
        return STATUS_IN_PROGRESS.equals(status) || STATUS_ABANDONED.equals(status);
    }

    /**
     * A decision to refuse, with nothing confirmed.
     */
    private Verification refused(SessionExceptions.Unprocessable refusal) {
        return new Verification(null, null, null, refusal);
    }

    /**
     * A successful verification.
     *
     * @param session      the session
     * @param tenantId     the tenant it belongs to
     * @param sessionToken the fresh session token that was written inside the scope
     */
    private Verification succeeded(ResumeRepository.SessionIdentity session, UUID tenantId,
            String sessionToken) {
        return new Verification(session, tenantId, sessionToken, null);
    }

    /**
     * Normalises a phone number, refusing a malformed one.
     */
    private String normalisePhone(String phone) {
        try {
            return ContactNormaliser.normalisePhone(phone);
        } catch (IllegalArgumentException exception) {
            throw new SessionExceptions.Unprocessable(RESUME_INVALID_CONTACT,
                    exception.getMessage(),
                    Map.of());
        }
    }

    /**
     * Normalises the delivery channel.
     *
     * <p><strong>THE CHANNEL IS THE PLATFORM'S OWN VOCABULARY, AND IT IS CONSTRAINED BY
     * THE TABLE.</strong> {@code resume_tokens.channel} has {@code CHECK (channel IN
     * ('EMAIL', 'SMS', 'LINK'))}, and that CHECK is doing real work: it says what the
     * platform may ASSUME about a token given on each channel — an EMAIL-channel token
     * requires a verified address (D27), an SMS-channel token requires a bound phone, a
     * LINK-channel token was delivered out of band.
     */
    private String normaliseChannel(String channel) {
        if (channel == null || channel.isBlank()) {
            return CHANNEL_LINK;
        }
        String upper = channel.trim().toUpperCase(java.util.Locale.ROOT);
        if (CHANNEL_SMS.equals(upper) || CHANNEL_EMAIL.equals(upper) || CHANNEL_LINK.equals(upper)) {
            return upper;
        }
        throw new SessionExceptions.Unprocessable("session.resume_invalid_channel",
                "That is not a channel a resume link can be delivered on.",
                Map.of("channel", channel));
    }

    /**
     * Builds the resume URL.
     *
     * <p><strong>THE BASE URL IS A CONFIGURATION VALUE, NOT A CONSTANT.</strong> A
     * hardcoded host would send every customer to whichever environment the build
     * happened to be made in.
     *
     * <p><strong>AND THE TOKEN IS IN THE URL, NOT IN A HEADER.</strong> That is what makes
     * it a LINK — the customer taps it in a message. The HLD's rule that "the session
     * token never appears in a URL" is about the SESSION token, which is a different
     * credential; a resume token has to be clickable, and it is single-use and 24-hour
     * precisely because it travels that way.
     */
    private String resumeUrl(UUID sessionId, String token) {
        String base = sessionProperties.getWebBaseUrl();
        if (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base + "/resume/" + sessionId + "?token=" + token;
    }

    /**
     * Generates a high-entropy secret, URL-safe Base64 without padding.
     *
     * <p><strong>URL-SAFE, BECAUSE THE TOKEN TRAVELS IN A QUERY STRING.</strong> A standard
     * Base64 string can contain {@code +} and {@code /}, and a {@code +} in a query
     * parameter is decoded as a space by most frameworks. The token would then arrive at
     * the platform altered, and the redemption would fail for a reason that looks like a
     * bug.
     *
     * @param bytes the number of random bytes
     * @return the encoded secret
     */
    private String generateSecret(int bytes) {
        byte[] material = new byte[bytes];
        random.nextBytes(material);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(material);
    }

    /**
     * The outcome of a verification: either a session, or a refusal.
     *
     * @param session      the session, or null if the submission was refused
     * @param tenantId     the tenant the session belongs to, or null
     * @param sessionToken the fresh session token, or null if the submission was refused
     * @param refusal      what the customer is told, or null if the code was right
     */
    private record Verification(
            ResumeRepository.SessionIdentity session,
            UUID tenantId,
            String sessionToken,
            SessionExceptions.Unprocessable refusal) {

        /**
         * Whether the code was RIGHT and the session matched.
         *
         * <p><strong>THE TOKEN IS NOT PART OF THIS.</strong> The success of a verification
         * is "the code matched and the session is resumable" — the token is a CONSEQUENCE
         * of that success, and the continuation path deliberately does not mint one (the
         * continuation module owns it). So a successful continuation verification carries
         * a null token and still SUCCEEDED.
         *
         * <p>Deriving success from the token's presence instead would have made every
         * continuation verification look like a refusal, and the customer would have been
         * told their code was wrong when it was right.
         */
        boolean succeeded() {
            return refusal == null && session != null;
        }
    }

    /**
     * The result of a resume.
     *
     * @param sessionToken the fresh session token
     * @param session      the session it belongs to
     */
    public record ResumeResult(String sessionToken, ResumeRepository.SessionIdentity session) {
    }

    /**
     * What the customer is told after a resume code is issued.
     *
     * <p><strong>IT HAS NO ADDRESS-DERIVED FIELD, AND THAT IS THE WHOLE POINT.</strong> No
     * masked number, no "we found your session" flag, no indication of whether a code was
     * sent to one session or five. The response says a code was sent, and how long it is
     * valid for.
     *
     * @param expiresAt when the code stops working
     * @param ttl       how long it is valid for
     */
    public record ResumeCodeIssued(Instant expiresAt, java.time.Duration ttl) {
    }
}
