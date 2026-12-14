package com.ekyc.api.session.step;

import com.ekyc.api.session.SessionExceptions;
import com.ekyc.api.session.otp.OtpChannel;
import com.ekyc.api.session.otp.OtpService;
import com.ekyc.contracts.domain.StepType;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * The OTP branch of the generic step endpoint.
 *
 * <p><strong>THE OTP STEPS ARE COMPLETED BY THE OTP MODULE, NOT BY THE GENERIC STEP
 * ENDPOINT.</strong> The platform already says so — {@code OtpService}'s javadoc says the
 * OTP steps are completed by that module because proving ownership of a contact is a
 * two-request conversation (send, then verify) rather than one submission. But the web
 * app submits the phone step through {@code POST /verify/v1/steps/PHONE_OTP}, and the
 * generic endpoint treats that submission like any other — where the CLIENT asserts the
 * outcome and the platform believes it.
 *
 * <p>That is the bug this class exists to fix, and it is worth stating plainly what went
 * wrong: the web app asserted "my phone is verified", the platform took the assertion on
 * trust, and the generic endpoint's replay guard then REFUSED the customer's second
 * attempt — so a customer who had genuinely verified their phone was told "The PHONE_OTP
 * step has already been completed" and had no way forward.
 *
 * <p><strong>SO THE STEP ENDPOINT ROUTES THE OTP STEPS HERE, AND HERE THE CODE IS
 * CHECKED.</strong> The customer submits their code; the OTP module decides whether it is
 * right; and a right code on an already-verified channel is a SUCCESS — the contact
 * stands, the step is complete, and the customer is sent to the next incomplete step. A
 * WRONG code is still refused.
 *
 * <p><strong>THE STEP IS NOT COMPLETED TWICE.</strong> The OTP module's own completion
 * statement refuses to complete an already-passed step, so a repeat verification
 * completes nothing, publishes no second event and appends no second result row. This
 * class therefore does not complete the step itself on the already-confirmed path — it
 * only READS the step, to say whether it had already passed.
 *
 * <p><strong>NO SCOPE IS OPENED AROUND THE PROGRESS READ.</strong> Nested scopes on the
 * same pool are a second transaction on a second connection, and the session scope's
 * setting does not reach it. The step row and the progress are read in SEPARATE,
 * SEQUENTIAL scope-holding calls. See MASTER.md D73 and D95.
 */
@Service
public class OtpStepSubmissionService {

    private static final Logger log =
            LoggerFactory.getLogger(OtpStepSubmissionService.class);

    /**
     * The step type to the channel it proves.
     *
     * <p><strong>THE MAPPING IS EXPLICIT, AND IT IS THE ONLY PLACE THE INVERSE MAPPING
     * EXISTS.</strong> {@code OtpService.stepTypeOf} maps a channel to its step, and it is
     * private — the platform did not need the other direction until now. A channel names
     * the CONTACT and a step names the STAGE of the journey; each channel happens to have
     * exactly one step today, and putting the correspondence in one map means there is one
     * place to change when that stops being true.
     *
     * <p><strong>A STEP THAT IS NOT IN THE MAP IS NOT AN OTP STEP.</strong> The generic
     * step endpoint handles it, and the generic gates apply to it as they always did.
     */
    private static final Map<StepType, OtpChannel> OTP_STEPS = Map.of(
            StepType.PHONE_OTP, OtpChannel.PHONE,
            StepType.EMAIL_OTP, OtpChannel.EMAIL);

    /**
     * The request body's key naming the result payload.
     */
    private static final String RESULT_KEY = "result";

    /**
     * The key in the result payload naming the submitted code.
     */
    private static final String OTP_KEY = "otp";

    /**
     * The key in the result payload naming the phone number.
     */
    private static final String PHONE_KEY = "phone";

    /**
     * The key in the result payload naming the email address.
     */
    private static final String EMAIL_KEY = "email";

    /**
     * The code for a submission with no code in it.
     */
    public static final String OTP_CODE_REQUIRED = "session.otp_code_required";

    private final OtpService otpService;

    private final SessionStepRepository repository;

    private final StepEngine stepEngine;

    public OtpStepSubmissionService(OtpService otpService, SessionStepRepository repository,
            StepEngine stepEngine) {
        this.otpService = otpService;
        this.repository = repository;
        this.stepEngine = stepEngine;
    }

    /**
     * Whether a step type is completed by the OTP module.
     *
     * @param stepType which step
     * @return true when the step is an OTP step
     */
    public boolean isOtpStep(StepType stepType) {
        return OTP_STEPS.containsKey(stepType);
    }

    /**
     * Handles the submission of an OTP step.
     *
     * <p><strong>THE CODE IS READ FROM THE RESULT PAYLOAD, NOT FROM THE BODY.</strong> The
     * step endpoint stores ONLY {@code request.result}, verbatim — so the code is at
     * {@code result.otp} and the contact is at {@code result.phone} or
     * {@code result.email}. A flat body would be stored as {@code {}} and the code would
     * be nowhere.
     *
     * @param clientId  the tenant
     * @param sessionId the session
     * @param stepType  the step — which is an OTP step
     * @param request   the request body
     * @return the attempt, with the next step, the completed steps and the saved data
     */
    public StepEngine.StepAttempt submit(UUID clientId, UUID sessionId, StepType stepType,
            Map<String, Object> request) {

        OtpChannel channel = OTP_STEPS.get(stepType);

        Map<String, Object> result = resultPayload(request);
        String code = asString(result.get(OTP_KEY));

        if (code == null) {
            throw new SessionExceptions.Unprocessable(
                    OTP_CODE_REQUIRED,
                    "The code you entered was not sent. Check it and try again.",
                    Map.of("stepType", stepType.name(),
                            "channel", channel.purpose()));
        }

        // WAS THE STEP ALREADY COMPLETED — BEFORE THE VERIFICATION?
        //
        // This is read BEFORE the verification, because that is the only moment at which
        // the answer is the customer's answer rather than the verification's. The
        // verification itself completes the step — so a read after it would always say
        // "yes, the step has passed", and the response could never say "this is the first
        // time through".
        //
        // The read is its own scope-holding call, made SEQUENTIALLY — never nested inside
        // the verification's scope. Nested scopes on the same pool are a second
        // transaction on a second connection whose tenant setting does not reach
        // (MASTER.md D73).
        boolean alreadyCompleted = isAlreadyCompleted(clientId, sessionId, stepType);

        // THE OUTCOME IS DECIDED INSIDE THE OTP MODULE'S OWN SCOPE, AND THE REFUSAL IS
        // RAISED OUTSIDE IT. So the attempt counter and the attempt log survive a
        // refusal — the house rule (MASTER.md D99). `verifyOutcome` returns the refusal
        // rather than throwing it, so this class raises it here, after the transaction
        // has committed.
        OtpService.OtpOutcome outcome = otpService.verifyOutcome(clientId, sessionId,
                channel, code);

        if (outcome.refusal() != null) {
            throw outcome.refusal();
        }

        if (!alreadyCompleted && !outcome.alreadyConfirmed()) {
            // THE STEP WAS NOT COMPLETED BY THE VERIFICATION — so the verification was
            // for a channel whose step this session does not carry, or the step was
            // disabled. The OTP module's completion statement refuses both, and this
            // class does not force it. The customer's contact is confirmed; the step is
            // not there to complete.
            log.info("The OTP for session {} was verified on the {} channel, but the {} "
                    + "step was not completed — it is disabled or is not part of this "
                    + "session.", sessionId, channel.purpose(), stepType);
        }

        // THE RESPONSE IS BUILT FROM THE COMMITTED STATE.
        //
        // The progress is read in its OWN scope, AFTER the verification's scope has
        // closed — never nested inside it. Nested scopes on the same pool are a second
        // transaction on a second connection, and the tenant setting does not reach it.
        StepEngine.SessionProgress progress = stepEngine.progress(clientId, sessionId);

        Map<String, Object> saved = savedData(clientId, sessionId);

        return new StepEngine.StepAttempt(
                stepType,
                StepStatus.SUCCESS,
                progress.completedSteps().size(),
                0,
                null,
                StepOutcomeParser.PLATFORM_PROVIDER,
                StepOutcomeParser.PLATFORM_MODEL_VERSION,
                true,
                progress.nextStep(),
                progress.completedSteps(),
                List.of(),
                "",
                alreadyCompleted,
                saved,
                outcome.existingSessionId(),
                outcome.existingSessionToken());
    }

    /**
     * Whether a step has already passed.
     *
     * <p>MUST be called inside the tenant scope, or in a scope-holding call of its own.
     */
    private boolean isAlreadyCompleted(UUID clientId, UUID sessionId, StepType stepType) {
        return stepEngine.stepStatus(clientId, sessionId, stepType)
                .map(status -> status.isPassed())
                .orElse(false);
    }

    /**
     * The saved answers, keyed by step type.
     *
     * <p>MUST be called inside the tenant scope, or in a scope-holding call of its own.
     */
    private Map<String, Object> savedData(UUID clientId, UUID sessionId) {
        return stepEngine.savedDataFor(clientId, sessionId);
    }

    /**
     * The result payload, or an empty map.
     *
     * <p><strong>ONLY {@code request.result} IS READ.</strong> The step endpoint stores only
     * that key, so the code is in there and nowhere else. A body with no {@code result}
     * key yields no code, and the submission is refused with a message that says so.
     */
    private Map<String, Object> resultPayload(Map<String, Object> request) {
        if (request == null) {
            return Map.of();
        }
        Object result = request.get(RESULT_KEY);
        if (!(result instanceof Map<?, ?> map)) {
            return Map.of();
        }
        Map<String, Object> payload = new java.util.LinkedHashMap<>();
        map.forEach((key, value) -> {
            if (key != null) {
                payload.put(String.valueOf(key), value);
            }
        });
        return payload;
    }

    /**
     * Reads a value as a string, or null.
     */
    private String asString(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isBlank() ? null : text;
    }
}
