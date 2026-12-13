package com.ekyc.api.session.step;

import com.ekyc.api.session.SessionExceptions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * The selfie check — the platform's verdict on the customer's photograph of themselves.
 *
 * <p><strong>THE REAL COMPARISON IS AN AWS SERVICE, AND IT IS NOT WIRED IN YET.</strong>
 * The comparison the bank actually wants is a facial comparison between the selfie and
 * the photograph on the identity card, and that is an AWS service. The platform has the
 * extension point — {@link FaceMatcher} — and the implementation that is wired in today
 * is {@link DummyFaceMatcher}, which compares nothing and matches everything.
 *
 * <p>So the step is walkable: the customer takes a selfie, the platform stores it, and
 * the journey continues so the rest of the flow can be built and tested. When the AWS
 * implementation arrives it replaces the dummy bean, and nothing else in the platform
 * changes.
 *
 * <p><strong>AND WHY THE DUMMY IS NOT HIDDEN.</strong> The dummy's class is named
 * DUMMY, its reason code says it was a dummy, and it writes a warning on every
 * occurrence. A comparison that did not happen must not look in the bank's record like
 * one that did.
 *
 * <p><strong>AND WHY THE BYPASS IS STILL A SEPARATE THING.</strong> With the bypass on,
 * the step is not even pretending to be a check: the result is BYPASSED, the startup log
 * says the check was skipped, and the reviewer sees BYPASSED. With it off, the step
 * records the matcher's verdict — MATCHED or NOT_MATCHED — and the reviewer sees which.
 * The two are different statements, and the record has to be able to tell them apart.
 */
@Component
public class FaceVerificationService {

    private static final Logger log = LoggerFactory.getLogger(FaceVerificationService.class);

    /**
     * The code for a selfie the platform does not hold.
     */
    public static final String SELFIE_MISSING = "session.face_selfie_missing";

    /**
     * The code for a step the platform cannot perform.
     */
    public static final String CHECK_UNAVAILABLE = "session.face_check_unavailable";

    /**
     * The step this service decides.
     */
    private static final String STEP_TYPE = "FACE_VERIFICATION";

    private final StepImageService imageService;

    private final VerificationProperties properties;

    private final FaceMatcher matcher;

    public FaceVerificationService(StepImageService imageService,
            VerificationProperties properties, FaceMatcher matcher) {
        this.imageService = imageService;
        this.properties = properties;
        this.matcher = matcher;
    }

    /**
     * Decides what the platform makes of a submitted selfie.
     *
     * @param clientId  the tenant
     * @param sessionId the session
     * @param result    the submitted result, as JSON
     * @return the verdict, to be stored as the step's result
     * @throws com.ekyc.api.session.SessionExceptions.Unprocessable when no selfie was
     *         uploaded
     */
    public Verdict verify(UUID clientId, UUID sessionId, String result) {

        List<StepImageService.StoredImage> stored =
                imageService.readAll(clientId, sessionId, STEP_TYPE);

        boolean haveSelfie = stored.stream()
                .anyMatch(image -> StepImageService.SIDE_SELFIE.equals(image.side()));

        if (!haveSelfie) {
            throw new SessionExceptions.Unprocessable(
                    SELFIE_MISSING,
                    "We did not receive your photo. Please take it again.",
                    Map.of("side", StepImageService.SIDE_SELFIE));
        }

        StepImageService.StoredImage selfie = stored.stream()
                .filter(image -> StepImageService.SIDE_SELFIE.equals(image.side()))
                .findFirst()
                .orElseThrow();

        // THE BYPASS.
        //
        // AND WHY `matched` IS FALSE HERE.
        //
        // The bypass accepts the selfie WITHOUT running any comparison, so the
        // platform does not know whether the faces match. Recording `matched = true`
        // would put a claim of a match into the bank's record for a comparison that
        // never happened — the exact thing the BYPASSED status exists to prevent.
        // The record says BYPASSED, `checked` is false, and `matched` is false: the
        // reviewer sees that no comparison was performed.
        if (properties.getFace().isBypassEnabled()) {
            log.info("The face check was bypassed for session {}.", sessionId);
            return new Verdict("BYPASSED", null, facts(selfie), false, false);
        }

        // THE REAL CHECK, THROUGH THE EXTENSION POINT.
        //
        // The matcher is an interface, and the implementation that is wired in today is
        // the DUMMY — it compares nothing and matches everything, because the real
        // comparison is an AWS service that is not connected yet. When the AWS
        // implementation arrives, it replaces the dummy bean and NOTHING ELSE HERE
        // CHANGES: the step already calls the interface and records whatever verdict
        // comes back.
        FaceMatcher.Outcome outcome = matcher.compare(clientId, sessionId, selfie);

        if (outcome == null || !outcome.matched()) {
            log.info("The selfie for session {} did not match the identity card.", sessionId);
            return new Verdict("NOT_MATCHED", outcome == null ? null : outcome.reasonCode(),
                    facts(selfie), true, false);
        }

        // THE MATCH'S REASON CODE IS RECORDED, AND THAT IS THE POINT.
        //
        // A match that carries no reason code looks exactly like a match that a real
        // comparison made. The dummy's code — 'session.face_comparison_dummy' — says
        // which one it was, so the bank's record can tell them apart.
        log.info("The selfie for session {} matched the identity card.", sessionId);
        return new Verdict("MATCHED", outcome.reasonCode(), facts(selfie), true, true);
    }

    /**
     * The photograph's facts, without the photograph.
     *
     * @param selfie the stored selfie
     * @return the facts
     */
    private Map<String, Object> facts(StepImageService.StoredImage selfie) {
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("side", selfie.side());
        facts.put("imageId", selfie.id());
        facts.put("contentType", selfie.contentType());
        facts.put("byteSize", selfie.byteSize());
        facts.put("sha256", selfie.sha256());
        return facts;
    }

    /**
     * The platform's verdict on a selfie.
     *
     * @param status     what happened — 'MATCHED', 'NOT_MATCHED' or 'BYPASSED'
     * @param reasonCode why, when it did not match
     * @param facts      the photograph's facts
     * @param checked    whether a comparison was performed
     * @param matched    whether the faces matched
     */
    public record Verdict(
            String status,
            String reasonCode,
            Map<String, Object> facts,
            boolean checked,
            boolean matched) {
    }

    /**
     * The extension point for a real facial comparison.
     *
     * <p><strong>WHY IT IS AN INTERFACE.</strong> The AWS implementation plugs into it,
     * and the step above already calls it and records whatever verdict comes back — so
     * the day the AWS service is connected, the only change is which bean is wired in.
     */
    public interface FaceMatcher {

        /**
         * Compares a selfie with the face on the identity card.
         *
         * @param clientId  the tenant
         * @param sessionId the session
         * @param selfie    the stored selfie
         * @return the outcome, or null when no comparison could be made
         */
        Outcome compare(UUID clientId, UUID sessionId, StepImageService.StoredImage selfie);

        /**
         * The outcome of a comparison.
         *
         * @param matched    whether the faces matched
         * @param reasonCode why they did not, when they did not
         */
        record Outcome(boolean matched, String reasonCode) {
        }
    }
}
