package com.ekyc.api.session.resume;

import com.ekyc.api.common.CorrelationIdHolder;
import com.ekyc.api.session.step.StepEngine;
import com.ekyc.contracts.api.ApiResponse;
import jakarta.validation.Valid;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The resume endpoint — the way a customer gets back into a journey they abandoned.
 *
 * <p><strong>ONE ROUTE, THREE THINGS IT DOES.</strong> The HLD specifies a single endpoint
 * — {@code POST /verify/v1/resume}, described as "Phone → resume link / OTP → resume" —
 * and this controller carries all three operations on it:
 *
 * <ul>
 *   <li>{@code {"phoneNumber": "..."}} — ask for a resume code. The fallback's first
 *       request.</li>
 *   <li>{@code {"phoneNumber": "...", "code": "..."}} — submit a resume code. The
 *       fallback's second request.</li>
 *   <li>{@code {"token": "..."}} — redeem a resume link.</li>
 * </ul>
 *
 * <p><strong>THE ROUTE IS EXEMPT FROM THE SESSION TOKEN, AND IT HAS TO BE.</strong> Every
 * other {@code /verify/v1/**} route demands one — the customer has already exchanged a
 * handoff code and holds a token. The resume route is the opposite: it exists for the
 * customer who has LOST that token, or never had one. So the session-token filter carves
 * it out; see {@link com.ekyc.api.gateway.JwtAuthenticationFilter#VERIFY_EXEMPT_PATH_PREFIXES}.
 *
 * <p><strong>AND THE TENANT IS NOT KNOWN AT THIS ROUTE.</strong> The customer has no
 * credential at all — no session token, no API key, and by definition no tenant. The
 * resume token resolves to the session and the session carries the tenant, and the phone
 * lookup is a SECURITY DEFINER function that returns the session ids and the tenants
 * without either being known beforehand. That is the reason those lookups are functions
 * and not plain queries: with no {@code app.client_id} set, the forced RLS policy would
 * match no rows.
 *
 * <p><strong>THE REQUEST-CODE RESPONSE IS THE SAME FOR EVERY PHONE NUMBER.</strong>
 * Scenario #22. The response carries no masked number, no "we found your session" flag,
 * and no count of sessions the number could resume. See {@link ResumeService} for the full
 * argument.
 */
@RestController
@RequestMapping("/verify/v1")
public class ResumeController {

    private static final Logger log = LoggerFactory.getLogger(ResumeController.class);

    private final ResumeService resumeService;

    private final ResumeContinuationService continuationService;

    public ResumeController(ResumeService resumeService,
            ResumeContinuationService continuationService) {
        this.resumeService = resumeService;
        this.continuationService = continuationService;
    }

    /**
     * Asks for a resume code.
     *
     * <p><strong>202, AND THE SAME 202 FOR EVERY NUMBER.</strong> The status code is part
     * of the guard: a caller who got 200 for a known number and 202 for an unknown one
     * would learn everything the body is careful not to say.
     *
     * <p><strong>AND THE RESPONSE IS THE SAME BYTES.</strong> Not merely the same status
     * and the same fields — the same bytes, so that a comparison of two responses reveals
     * nothing at all. The body carries only the expiry and the TTL, and both are
     * constants of the configuration rather than of the phone number.
     *
     * @param request the number
     * @return what the customer is told
     */
    @PostMapping("/resume")
    public ResponseEntity<ApiResponse<ResumeController.ResumeCodeIssuedResponse>> requestCode(
            @Valid @RequestBody ResumeRequests.RequestResumeCode request) {

        ResumeService.ResumeCodeIssued issued = resumeService.issueOtp(request.phoneNumber());

        return ResponseEntity.status(202).body(ApiResponse.success(
                new ResumeCodeIssuedResponse(issued.expiresAt(), issued.ttl().toSeconds()),
                CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Submits a resume code.
     *
     * <p><strong>THE RESPONSE CARRIES THE SESSION TOKEN, AND IT IS THE ONLY PLACE IT IS
     * EVER VISIBLE.</strong> The platform holds only its SHA-256 hash, so the token cannot
     * be shown again — a customer who loses it must go through the resume flow a second
     * time.
     *
     * @param request the number and the code
     * @return the fresh session token and the session
     */
    @PostMapping("/resume/verify")
    public ResponseEntity<ApiResponse<ResumeController.ResumedSessionResponse>> verifyCode(
            @Valid @RequestBody ResumeRequests.VerifyResumeCode request) {

        ResumeService.ResumeResult result =
                resumeService.verifyOtp(request.phoneNumber(), request.code());

        return ResponseEntity.ok(ApiResponse.success(
                toResponse(result), CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Redeems a resume link.
     *
     * <p><strong>THE LINK IS SINGLE-USE, AND THE SECOND CLICK IS REFUSED.</strong> The
     * redemption is refused unless the session is still live, and the refusal says
     * nothing about whether the token ever existed, whether it expired, or whether the
     * session has completed — all four cases are one answer.
     *
     * @param request the token
     * @return the fresh session token and the session
     */
    @PostMapping("/resume/link")
    public ResponseEntity<ApiResponse<ResumeController.ResumedSessionResponse>> redeemLink(
            @Valid @RequestBody ResumeRequests.RedeemResumeToken request) {

        ResumeService.ResumeResult result = resumeService.redeem(request.token());

        return ResponseEntity.ok(ApiResponse.success(
                toResponse(result), CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Asks for a continuation code.
     *
     * <p><strong>THE RESPONSE IS THE SAME FOR EVERY NUMBER, FOR THE SAME REASON THE
     * RESUME ROUTE'S IS.</strong> The continuation's lookup reaches further than the
     * resume's — it sees the sessions that are {@code ABANDONED} as well as the live
     * ones — so a response that said anything about how many journeys a number could
     * pick up would be a wider oracle than the one scenario #22 already forbids. So the
     * response carries the expiry and the TTL, and both are constants of the
     * configuration rather than of the phone number.
     *
     * @param request the number
     * @return what the customer is told
     */
    @PostMapping("/resume/continue/code")
    public ResponseEntity<ApiResponse<ResumeController.ResumeCodeIssuedResponse>> requestContinuationCode(
            @Valid @RequestBody ResumeRequests.RequestResumeCode request) {

        ResumeService.ResumeCodeIssued issued =
                resumeService.issueContinuationOtp(request.phoneNumber());

        return ResponseEntity.status(202).body(ApiResponse.success(
                new ResumeCodeIssuedResponse(issued.expiresAt(), issued.ttl().toSeconds()),
                CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Picks a journey back up, by a phone number the customer has proved they own.
     *
     * <p><strong>THIS IS THE ROUTE THE "COME BACK LATER" BUTTON USES.</strong> The
     * customer types their phone number, receives a code, and comes back with the code.
     * The platform finds the journey that number is bound to and hands it back, with the
     * completed steps, the saved answers and the next step.
     *
     * <p><strong>THE ROUTE IS EXEMPT FROM THE SESSION TOKEN, FOR THE SAME REASON THE
     * RESUME ROUTE IS.</strong> The customer who needs this route is the one who no longer
     * has a token — they cleared it, or they closed the tab and it was never persisted.
     * The exemption list is a prefix list, so {@code /verify/v1/resume/continue} is
     * covered by the {@code /verify/v1/resume} entry in
     * {@link com.ekyc.api.gateway.JwtAuthenticationFilter#VERIFY_EXEMPT_PATH_PREFIXES}.
     *
     * <p><strong>AND IT REFUSES, CLEARLY, WHEN THE JOURNEY CANNOT BE PICKED UP.</strong> A
     * submitted application is not reopened; the customer is told the status. An expired
     * session is not resurrected; the customer is told to start again.
     *
     * @param request the number, and the code that proves it is theirs
     * @return the journey, and what the customer may do with it
     */
    @PostMapping("/resume/continue")
    public ResponseEntity<ApiResponse<ResumeController.ContinuationResponse>> continueJourney(
            @Valid @RequestBody ResumeRequests.VerifyResumeCode request) {

        // THE CODE IS VERIFIED FIRST, AND IT IS VERIFIED AGAINST THE PHONE.
        //
        // The caller has to prove the number is theirs before the platform will say
        // anything about the journey behind it — and the proof is a code that was sent to
        // that number. The resume module owns that proof, so the continuation service is
        // only reached once it has been given.
        //
        // IT IS THE CONTINUATION'S OWN VERIFICATION, not the resume's: the resume's
        // verification looks up the LIVE sessions only, and the journey this route is
        // for is by definition one the customer walked away from — an {@code ABANDONED}
        // session, which the resume's lookup cannot see.
        resumeService.verifyContinuationOtp(request.phoneNumber(), request.code());

        ResumeContinuationService.Continuation continuation =
                continuationService.findByPhone(request.phoneNumber());

        if (continuation.submitted()) {
            throw new com.ekyc.api.session.SessionExceptions.Unprocessable(
                    ResumeContinuationService.RESUME_ALREADY_SUBMITTED,
                    "This application has already been submitted, so it cannot be opened "
                            + "again. Its status is " + continuation.status() + ".",
                    java.util.Map.of("status", String.valueOf(continuation.status())));
        }

        if (!continuation.resumable()) {
            throw new com.ekyc.api.session.SessionExceptions.Unprocessable(
                    ResumeContinuationService.RESUME_NOT_RESUMABLE,
                    "This journey cannot be opened again. Start a new one to continue.",
                    java.util.Map.of());
        }

        return ResponseEntity.ok(ApiResponse.success(
                toContinuationResponse(continuation), CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Asks which banks a number has an application that could be picked up.
     *
     * <p><strong>THE CODE IS VERIFIED FIRST, AND THAT IS THE WHOLE POINT OF THIS ROUTE.</strong>
     * The answer names the banks a phone number is known to — so without the code it would
     * be an oracle: anybody who knew a customer's number could learn which banks that
     * customer had applied to. The code is the proof that the caller is the customer, and
     * the route is unreachable without it.
     *
     * <p><strong>AND THE ROUTE IS EXEMPT FROM THE SESSION TOKEN, FOR THE SAME REASON THE
     * RESUME ROUTE IS.</strong> The customer who needs this route is the one who no longer
     * has a token. The exemption list is a prefix list, so
     * {@code /verify/v1/resume/continue/choices} is covered by the
     * {@code /verify/v1/resume} entry in
     * {@link com.ekyc.api.gateway.JwtAuthenticationFilter#VERIFY_EXEMPT_PATH_PREFIXES}.
     *
     * <p><strong>AND ONLY THE BANKS THE NUMBER HAS SOMETHING IN ARE NAMED.</strong> The
     * list is built from the journeys the number resolves to, so a bank the customer has
     * nothing in was never asked about. The names are read through a function that answers
     * only for the ids it is given.
     *
     * @param request the number, and the code that proves it is theirs
     * @return the banks, each with its id and its display name
     */
    @PostMapping("/resume/continue/choices")
    public ResponseEntity<ApiResponse<ResumeController.ResumeChoicesResponse>> continuationChoices(
            @Valid @RequestBody ResumeRequests.RequestResumeChoices request) {

        // THE SAME PROOF AS THE CONTINUATION ITSELF, AND THE SAME VERIFICATION. The
        // customer's code is verified against their number before the platform says
        // anything about the banks behind it.
        resumeService.verifyContinuationOtp(request.phoneNumber(), request.code());

        List<ResumeContinuationService.BankChoice> choices =
                continuationService.choicesFor(request.phoneNumber());

        List<ResumeController.BankChoiceView> views = new java.util.ArrayList<>();

        for (ResumeContinuationService.BankChoice choice : choices) {
            views.add(new BankChoiceView(choice.clientId(), choice.displayName()));
        }

        return ResponseEntity.ok(ApiResponse.success(
                new ResumeChoicesResponse(List.copyOf(views)),
                CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Continues a journey in a bank the customer chose.
     *
     * <p><strong>THIS IS THE CONTINUATION ROUTE WITH A CHOICE ATTACHED.</strong> The
     * customer verified their number, was offered the banks they have an application in,
     * and picked one. So the continuation is made IN THAT BANK — and the bank narrows the
     * search over the number's OWN journeys, rather than widening it.
     *
     * @param request the number, the code, and the chosen bank
     * @return the journey, and what the customer may do with it
     */
    @PostMapping("/resume/continue/bank")
    public ResponseEntity<ApiResponse<ResumeController.ContinuationResponse>> continueInBank(
            @Valid @RequestBody ResumeRequests.ContinueInBank request) {

        resumeService.verifyContinuationOtp(request.phoneNumber(), request.code());

        ResumeContinuationService.Continuation continuation =
                continuationService.findByPhone(request.phoneNumber(), request.clientId());

        if (continuation.submitted()) {
            throw new com.ekyc.api.session.SessionExceptions.Unprocessable(
                    ResumeContinuationService.RESUME_ALREADY_SUBMITTED,
                    "This application has already been submitted, so it cannot be opened "
                            + "again. Its status is " + continuation.status() + ".",
                    java.util.Map.of("status", String.valueOf(continuation.status())));
        }

        if (!continuation.resumable()) {
            throw new com.ekyc.api.session.SessionExceptions.Unprocessable(
                    ResumeContinuationService.RESUME_NOT_RESUMABLE,
                    "This journey cannot be opened again. Start a new one to continue.",
                    java.util.Map.of());
        }

        return ResponseEntity.ok(ApiResponse.success(
                toContinuationResponse(continuation), CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Builds the response to a continued journey.
     *
     * <p><strong>THE PROGRESS IS THE SAME SHAPE AS {@code GET /verify/v1/session}'S.</strong>
     * The client reads one vocabulary for the journey's progress, and it must not have to
     * learn a second one for the resumed case. So the progress object here is the SAME
     * record the step engine produces — not a paraphrase of it.
     */
    private ContinuationResponse toContinuationResponse(
            ResumeContinuationService.Continuation continuation) {

        ResumeRepository.SessionIdentity session = continuation.session();
        StepEngine.SessionProgress progress = continuation.progress();

        return new ContinuationResponse(
                continuation.sessionToken(),
                new ContinuedSessionView(
                        session.sessionId(),
                        session.customerReference(),
                        session.status(),
                        session.currentStep(),
                        session.currentStepIndex(),
                        session.configVersionId(),
                        session.expiresAt(),
                        session.createdAt()),
                progress,
                continuation.savedData());
    }

    /**
     * Builds the response to a successful resume.
     *
     * <p><strong>THE SESSION'S VIEW CARRIES NO CREDENTIAL.</strong> The token is in the
     * record beside it, once; the session's own fields are the same shape every other
     * response uses, so the hosted flow does not have to special-case a resumed session.
     */
    private ResumedSessionResponse toResponse(ResumeService.ResumeResult result) {
        ResumeRepository.SessionIdentity session = result.session();

        return new ResumedSessionResponse(result.sessionToken(),
                new ResumedSessionView(
                        session.sessionId(),
                        session.customerReference(),
                        session.status(),
                        session.currentStep(),
                        session.currentStepIndex(),
                        session.configVersionId(),
                        session.expiresAt(),
                        session.createdAt()));
    }

    /**
     * The response to an issued resume code.
     *
     * <p><strong>IT HAS NO ADDRESS-DERIVED FIELD, AND THAT IS THE WHOLE POINT.</strong>
     * No masked number, no "we found your session" flag, no indication of how many
     * sessions the number could resume. The response says a code was sent and how long it
     * is valid for — and both of those are the same for every number.
     *
     * @param expiresAt   when the code stops working
     * @param ttlSeconds  how many seconds it is valid for
     */
    public record ResumeCodeIssuedResponse(Instant expiresAt, long ttlSeconds) {
    }

    /**
     * The banks a number has an application that could be picked up.
     *
     * <p><strong>THE LIST MAY BE EMPTY, AND THAT IS NOT AN ERROR.</strong> A number with
     * nothing to pick up has no banks to choose between, and the customer is told the same
     * thing they would be told if the list were refused. The empty list is the honest
     * answer; an error would tell a caller that something went wrong, which is not what
     * happened.
     *
     * @param banks the banks, each with its id and its display name
     */
    public record ResumeChoicesResponse(List<BankChoiceView> banks) {
        public ResumeChoicesResponse {
            banks = banks == null ? List.of() : List.copyOf(banks);
        }
    }

    /**
     * One bank, in the customer's choice list.
     *
     * <p><strong>ONLY THE ID AND THE DISPLAY NAME.</strong> The id is what the customer
     * chooses BY — it comes back in the next call. The name is what they read. There is no
     * status, no contact address, no count of applications, no session id and no customer
     * reference: the customer is choosing a bank to continue in, and nothing else about the
     * bank or the application is offered.
     *
     * @param clientId    the tenant
     * @param displayName the bank's display name
     */
    public record BankChoiceView(UUID clientId, String displayName) {
    }

    /**
     * The response to a successful resume.
     *
     * @param sessionToken the fresh session token, shown exactly once
     * @param session      the session it belongs to
     */
    public record ResumedSessionResponse(String sessionToken, ResumedSessionView session) {
    }

    /**
     * The session, as the resume response carries it.
     *
     * <p><strong>IT CARRIES NO TOKEN, NO HASH AND NO RESUME TOKEN.</strong> It is a
     * different type from {@link ResumedSessionResponse} precisely so that a credential
     * cannot be added to it by accident.
     *
     * @param sessionId          the session's identifier
     * @param customerReference  the bank's identifier for the customer
     * @param status             the session's status
     * @param currentStep        the step the customer is on, or null
     * @param currentStepIndex   the index of that step
     * @param configVersionId    the PINNED configuration version — unchanged by the resume
     * @param expiresAt          when the session expires
     * @param createdAt          when the session was created
     */
    public record ResumedSessionView(
            UUID sessionId,
            String customerReference,
            String status,
            String currentStep,
            int currentStepIndex,
            UUID configVersionId,
            Instant expiresAt,
            Instant createdAt) {
    }

    /**
     * The response to a continued journey.
     *
     * <p><strong>THE TOKEN, THE SESSION, THE PROGRESS AND THE SAVED DATA.</strong> The
     * token is the fresh credential — the one the customer had before they walked away
     * stops working, so this is the only one. The progress says what is done and what is
     * next. The saved data is what the customer already answered, so the form they are
     * shown again is prefilled rather than blank.
     *
     * @param sessionToken the fresh session token, shown exactly once
     * @param session      the session it belongs to
     * @param progress     the session's progress — the same shape as the session endpoint's
     * @param savedData    the answers the customer has already given, keyed by step type
     */
    public record ContinuationResponse(
            String sessionToken,
            ContinuedSessionView session,
            StepEngine.SessionProgress progress,
            java.util.Map<String, Object> savedData) {
    }

    /**
     * The session, as the continuation response carries it.
     *
     * <p><strong>IT IS A SEPARATE TYPE FROM {@link ResumedSessionView} FOR THE SAME
     * REASON THAT ONE IS A SEPARATE TYPE FROM THE SESSION RESPONSE.</strong> It carries
     * no credential, so a token cannot be added to it by accident.
     *
     * @param sessionId          the session's identifier
     * @param customerReference  the bank's identifier for the customer
     * @param status             the session's status
     * @param currentStep        the step the customer is on, or null
     * @param currentStepIndex   the index of that step
     * @param configVersionId    the PINNED configuration version
     * @param expiresAt          when the session expires
     * @param createdAt          when the session was created
     */
    public record ContinuedSessionView(
            UUID sessionId,
            String customerReference,
            String status,
            String currentStep,
            int currentStepIndex,
            UUID configVersionId,
            Instant expiresAt,
            Instant createdAt) {
    }
}
