package com.ekyc.api.session.step;

import com.ekyc.contracts.domain.StepType;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * The server's own verdict on the steps that carry a photograph.
 *
 * <p><strong>WHY THE VERDICT IS MADE BEFORE THE ATTEMPT IS RECORDED.</strong> The step
 * engine records what the caller said. For the steps that carry a photograph — the
 * identity card and the selfie — what the caller said is not evidence. So the verdict is
 * made here, on the images the platform actually holds, and the RESULT that gets recorded
 * is the server's, not the client's.
 *
 * <p><strong>AND WHY THE CLIENT'S RESULT IS NOT SIMPLY DISCARDED.</strong> The client
 * sends the capture's metadata — the camera, the timestamp, the size — and that metadata
 * is worth keeping: it says how the photograph was taken. So the server's result carries
 * both: the client's metadata, and the server's verdict on it.
 *
 * <p><strong>AND WHY A STEP WITH NO PHOTOGRAPH IS PASSED THROUGH UNTOUCHED.</strong> The
 * five account-opening steps and the OTP have no image, and the engine records them as it
 * always has.
 */
@Component
public class StepVerificationService {

    private final NidVerificationService nidVerificationService;

    private final FaceVerificationService faceVerificationService;

    public StepVerificationService(NidVerificationService nidVerificationService,
            FaceVerificationService faceVerificationService) {
        this.nidVerificationService = nidVerificationService;
        this.faceVerificationService = faceVerificationService;
    }

    /**
     * Decides a step's result, for the steps that carry a photograph.
     *
     * @param clientId  the tenant
     * @param sessionId the session
     * @param stepType  which step
     * @param result    the submitted result, as JSON
     * @return the result to record, or null when the step carries no photograph
     * @throws com.ekyc.api.session.SessionExceptions.Unprocessable when the submission is
     *         refused
     */
    public String decide(UUID clientId, UUID sessionId, StepType stepType, String result) {

        switch (stepType) {
            case NID_VERIFICATION -> {
                NidVerificationService.Verdict verdict =
                        nidVerificationService.verify(clientId, sessionId, result);
                return merge(result, verdict);
            }
            case FACE_VERIFICATION -> {
                FaceVerificationService.Verdict verdict =
                        faceVerificationService.verify(clientId, sessionId, result);
                return merge(result, verdict);
            }
            default -> {
                // A STEP WITH NO PHOTOGRAPH IS RECORDED AS IT ALWAYS WAS.
                return null;
            }
        }
    }

    /**
     * Merges the server's verdict into the client's result.
     *
     * <p><strong>THE CLIENT'S METADATA SURVIVES, AND THE CLIENT'S VERDICT DOES NOT.</strong>
     * A client that sent {@code "verified": true} has its key overwritten by the
     * server's {@code status}. The key {@code status} is the one the dashboard reads for
     * the card's status, so the server's word is the one that is stored.
     *
     * @param result  the client's result, as JSON
     * @param verdict the server's verdict
     * @return the merged result, as JSON
     */
    private String merge(String result, Object verdict) {

        Map<String, Object> merged = read(result);

        if (verdict instanceof NidVerificationService.Verdict nid) {
            merged.put("status", nid.status());
            merged.put("sides", nid.sides());
            merged.put("checked", nid.checked());
            if (nid.reasonCode() != null) {
                merged.put("reasonCode", nid.reasonCode());
            }
            // THE BYPASS MARKER.
            //
            // The risk scoring reads this key to decide that the card was NOT verified.
            // The server is the only writer of it, and it writes it only when the server
            // itself bypassed the check.
            merged.put("bypassed", "BYPASSED".equals(nid.status()));
        } else if (verdict instanceof FaceVerificationService.Verdict face) {
            merged.put("status", face.status());
            merged.put("selfie", face.facts());
            merged.put("checked", face.checked());
            merged.put("matched", face.matched());
            if (face.reasonCode() != null) {
                merged.put("reasonCode", face.reasonCode());
            }
            merged.put("bypassed", "BYPASSED".equals(face.status()));
        }

        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(merged);
        } catch (com.fasterxml.jackson.core.JsonProcessingException exception) {
            throw new com.ekyc.api.session.SessionExceptions.Unprocessable(
                    "session.step_result_unreadable",
                    "The step result could not be read.",
                    Map.of());
        }
    }

    /**
     * Reads a result as a map, so the server's verdict can be merged into it.
     *
     * @param result the result, as JSON
     * @return the map — empty when the result could not be read
     */
    private Map<String, Object> read(String result) {

        Map<String, Object> merged = new java.util.LinkedHashMap<>();

        if (result == null || result.isBlank()) {
            return merged;
        }

        try {
            com.fasterxml.jackson.databind.JsonNode node =
                    new com.fasterxml.jackson.databind.ObjectMapper().readTree(result);
            if (node != null && node.isObject()) {
                node.fields().forEachRemaining(entry -> merged.put(entry.getKey(),
                        entry.getValue().isNumber() || entry.getValue().isBoolean()
                                ? entry.getValue().asText()
                                : entry.getValue()));
            }
        } catch (com.fasterxml.jackson.core.JsonProcessingException malformed) {
            // A RESULT THAT CANNOT BE READ IS AN EMPTY RESULT, AND THE SERVER'S VERDICT
            // IS WRITTEN INTO IT. The verdict does not depend on the client's shape.
            return merged;
        }

        return merged;
    }
}
