package com.ekyc.api.session.step;

import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * The platform's DUMMY face matcher — it matches everything, because it compares nothing.
 *
 * <p><strong>WHY THIS EXISTS, AND WHY IT IS NAMED "DUMMY".</strong> The real comparison
 * is an AWS service — a facial comparison between the selfie and the photograph on the
 * identity card — and it is not wired into the platform yet. Until it is, the face step
 * has to be walkable: a customer takes a selfie, the platform stores it, and the journey
 * continues so the rest of the flow can be built and tested.
 *
 * <p>The name is the point. A class called {@code FaceMatcher} that returns "matched"
 * would be a class that looks like the real thing. This one says DUMMY in its name, in
 * its log line and in the reason code it records — so nobody reading the code, the log
 * or the bank's record can mistake it for a comparison that happened.
 *
 * <p><strong>AND WHY THE RESULT SAYS "MATCHED" AND NOT "RECEIVED".</strong> The reviewer's
 * screen needs a status, and the flow needs to be walkable end to end. The status this
 * dummy reports is "matched" — which is what the real matcher will report once the AWS
 * service is wired in, so the screen does not have to change on the day it does.
 *
 * <p><strong>AND WHY THE WARNING IS WRITTEN EVERY TIME.</strong> Every selfie that goes
 * through the dummy is a case whose face was never actually compared. The log line says
 * so, on every occurrence, with the session's id — so an operator reading the log knows
 * exactly which cases carry an uncompared face.
 *
 * <p><strong>AND WHY THE EXTENSION POINT STAYS.</strong> {@link
 * FaceVerificationService.FaceMatcher} is the interface the AWS implementation will
 * implement. When it arrives, this bean is replaced by that one and nothing else in the
 * platform changes — the step already calls the interface and records whatever verdict
 * comes back.
 */
@Component
public class DummyFaceMatcher implements FaceVerificationService.FaceMatcher {

    private static final Logger log = LoggerFactory.getLogger(DummyFaceMatcher.class);

    /**
     * The code recorded when the dummy did the comparing.
     */
    public static final String DUMMY_COMPARISON = "session.face_comparison_dummy";

    /**
     * Compares nothing and matches everything.
     *
     * @param clientId  the tenant
     * @param sessionId the session
     * @param selfie    the stored selfie
     * @return the outcome — a match, and the code that says it was a dummy
     */
    @Override
    public Outcome compare(UUID clientId, UUID sessionId,
            StepImageService.StoredImage selfie) {

        log.warn("DUMMY face comparison: the selfie for session {} was accepted as matching "
                + "the identity card WITHOUT any comparison being performed. The real "
                + "comparison is an AWS service and is not wired in yet.", sessionId);

        return new Outcome(true, DUMMY_COMPARISON);
    }
}
