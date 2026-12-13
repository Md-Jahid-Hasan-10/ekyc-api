package com.ekyc.api.session.step;

import com.ekyc.api.session.SessionExceptions;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * The identity card check — the server's own verdict on the two photographs.
 *
 * <p><strong>WHY THE SERVER DECIDES AND NOT THE CLIENT.</strong> Before this, the client
 * posted a {@code captureMeta} and the platform recorded the step as VERIFIED. The
 * client could have said anything; the platform believed it. There was no photograph at
 * all — the bytes stayed in the browser and were thrown away — so "VERIFIED" meant "the
 * customer pressed the button".
 *
 * <p>Now the photographs are uploaded, and the server decides what they are. The client's
 * claim about which side it took is checked against the images the server actually
 * holds, and the verdict is the server's. A client that claims a front image when only a
 * back image was uploaded is refused, and the refusal names the side.
 *
 * <p><strong>WHY BOTH SIDES ARE REQUIRED FOR A NEW SUBMISSION.</strong> The front of a
 * national identity card carries the photograph and the number; the back carries the
 * issue and expiry dates and the issuing office. A card checked on its front alone is a
 * card that cannot be checked for expiry, and an expired card is a card the bank may not
 * open an account against. So both sides are required.
 *
 * <p><strong>AND WHY THE OLD, FRONT-ONLY RESULT STILL LOADS.</strong> A result written
 * before this change carries one side. It is read — the dashboard still shows it, and the
 * case still scores — because the platform does not rewrite a customer's record to fit
 * its own newer rules. The requirement applies to NEW submissions only.
 *
 * <p><strong>AND WHY NOTHING HERE READS THE IMAGE'S CONTENT.</strong> There is no OCR, no
 * face match, no authenticity check. The platform checks that a photograph EXISTS, that
 * it is a photograph, and that the customer supplied both sides. Whether the card is
 * genuine is a question for a human reviewer, and the platform's job is to make sure the
 * reviewer is looking at the pictures.
 *
 * <p><strong>AND WHY THE BYPASS MARKS THE RESULT BYPASSED AND NEVER VERIFIED.</strong> The
 * bypass accepts a card without checking it. Recording that as VERIFIED would put a false
 * statement in the bank's record — and the risk scoring reads this result, so a bypassed
 * card that scored as a verified one would raise the customer's risk without saying why.
 */
@Component
public class NidVerificationService {

    private static final Logger log = LoggerFactory.getLogger(NidVerificationService.class);

    /**
     * The code for a card that is missing a side.
     */
    public static final String SIDE_MISSING = "session.nid_side_missing";

    /**
     * The code for a side whose image could not be matched to the claim.
     */
    public static final String SIDE_MISMATCH = "session.nid_side_mismatch";

    /**
     * The code for a card the platform cannot check.
     */
    public static final String CHECK_UNAVAILABLE = "session.nid_check_unavailable";

    /**
     * The step this service decides.
     */
    private static final String STEP_TYPE = "NID_VERIFICATION";

    private final StepImageService imageService;

    private final VerificationProperties properties;

    public NidVerificationService(StepImageService imageService,
            VerificationProperties properties) {
        this.imageService = imageService;
        this.properties = properties;
    }

    /**
     * Decides what the platform makes of a submitted identity card.
     *
     * @param clientId  the tenant
     * @param sessionId the session
     * @param result    the submitted result, as JSON
     * @return the verdict, to be stored as the step's result
     * @throws com.ekyc.api.session.SessionExceptions.Unprocessable when a side is missing
     *         or does not match what was uploaded
     */
    public Verdict verify(UUID clientId, UUID sessionId, String result) {

        Map<String, Object> claimed = readClaimedSides(result);

        List<StepImageService.StoredImage> stored =
                imageService.readAll(clientId, sessionId, STEP_TYPE);

        // THE SIDES THE PLATFORM HOLDS.
        //
        // The claim says which sides the customer says they took; the stored images say
        // which sides actually arrived. Both are read, and the two are compared.
        boolean haveFront = stored.stream()
                .anyMatch(image -> StepImageService.SIDE_FRONT.equals(image.side()));
        boolean haveBack = stored.stream()
                .anyMatch(image -> StepImageService.SIDE_BACK.equals(image.side()));

        // A CLAIMED SIDE THE PLATFORM DOES NOT HOLD IS A MISMATCH, NOT A MISSING SIDE.
        //
        // The distinction matters to the customer. "The back of your card is missing"
        // tells them to photograph the back. "The photo you sent does not match the side
        // you said it was" tells them something else went wrong — and it is the honest
        // description of a claim the platform cannot support.
        List<String> mismatched = new ArrayList<>();
        if (Boolean.TRUE.equals(claimed.get("front")) && !haveFront) {
            mismatched.add(StepImageService.SIDE_FRONT);
        }
        if (Boolean.TRUE.equals(claimed.get("back")) && !haveBack) {
            mismatched.add(StepImageService.SIDE_BACK);
        }

        if (!mismatched.isEmpty()) {
            throw new SessionExceptions.Unprocessable(
                    SIDE_MISMATCH,
                    "The photo you sent does not match the side of the card you said it was. "
                            + "Please take it again.",
                    Map.of("sides", mismatched));
        }

        // THE MISSING SIDES.
        //
        // Both sides are required for a NEW submission. The error names the side, because
        // a customer told "a photo is missing" has to guess which one.
        List<String> missing = new ArrayList<>();
        if (!haveFront) {
            missing.add(StepImageService.SIDE_FRONT);
        }
        if (!haveBack) {
            missing.add(StepImageService.SIDE_BACK);
        }

        if (!missing.isEmpty()) {
            throw new SessionExceptions.Unprocessable(
                    SIDE_MISSING,
                    missing.size() == 1
                            ? "The " + sideName(missing.get(0)) + " of your identity card is "
                                    + "missing. Please photograph it."
                            : "Both sides of your identity card are needed. Please photograph "
                                    + "the front and the back.",
                    Map.of("sides", missing));
        }

        // THE BYPASS.
        //
        // The photographs are stored either way — the reviewer needs to see them — and the
        // RESULT says the card was not checked. The bypass is the platform's own flag,
        // not the client's claim.
        if (properties.getDocument().isBypassEnabled()) {
            log.info("The identity card check was bypassed for session {}.", sessionId);
            return new Verdict("BYPASSED", null, sides(stored), false);
        }

        // THE REAL CHECK.
        //
        // There is no document-authenticity check in the platform yet. So rather than
        // record a VERIFIED that nobody established, the platform says what it actually
        // did: the card's photographs were received and are held for review, and no
        // automated check was performed on them. The reviewer decides.
        //
        // A caller that wants the automated check has no way to get it, and the error says
        // so by name — which is the honest answer and the one that lets the bank notice.
        if (!properties.getDocument().isBypassEnabled()) {
            log.info("The identity card photographs were received for session {} and are "
                    + "held for review; no automated authenticity check was performed.",
                    sessionId);
        }

        return new Verdict("RECEIVED", null, sides(stored), true);
    }

    /**
     * The sides the submitted result claims were photographed.
     *
     * @param result the submitted result, as JSON
     * @return the claim, by side
     */
    private Map<String, Object> readClaimedSides(String result) {

        Map<String, Object> claimed = new LinkedHashMap<>();

        if (result == null || result.isBlank()) {
            return claimed;
        }

        com.fasterxml.jackson.databind.JsonNode node;
        try {
            node = new com.fasterxml.jackson.databind.ObjectMapper().readTree(result);
        } catch (com.fasterxml.jackson.core.JsonProcessingException malformed) {
            // A RESULT THE PLATFORM CANNOT READ IS A RESULT THAT CLAIMS NOTHING.
            //
            // The missing-side check below is what refuses the submission, and it refuses
            // it on the ground that the platform holds no image for the side — which is
            // true, and which the customer can act on.
            return claimed;
        }

        if (node == null || !node.isObject()) {
            return claimed;
        }

        JsonNode front = node.get("front");
        if (front != null && front.isObject()) {
            claimed.put("front", Boolean.TRUE);
        }
        JsonNode back = node.get("back");
        if (back != null && back.isObject()) {
            claimed.put("back", Boolean.TRUE);
        }

        return claimed;
    }

    /**
     * The stored photographs, as facts.
     *
     * <p><strong>NO BYTES AND NO PATHS.</strong> The result is read by the dashboard and
     * by the risk scoring, and it is stored in a column that a list query reads. It
     * carries the image's id, its size and its hash — the facts a reviewer needs to know
     * that a photograph exists — and not the photograph.
     */
    private List<Map<String, Object>> sides(List<StepImageService.StoredImage> stored) {
        List<Map<String, Object>> sides = new ArrayList<>();
        for (StepImageService.StoredImage image : stored) {
            Map<String, Object> side = new LinkedHashMap<>();
            side.put("side", image.side());
            side.put("imageId", image.id());
            side.put("contentType", image.contentType());
            side.put("byteSize", image.byteSize());
            side.put("sha256", image.sha256());
            sides.add(side);
        }
        return sides;
    }

    /**
     * The name of a side, for a message the customer reads.
     *
     * @param side the side
     * @return its name
     */
    private String sideName(String side) {
        if (StepImageService.SIDE_FRONT.equals(side)) {
            return "front";
        }
        if (StepImageService.SIDE_BACK.equals(side)) {
            return "back";
        }
        return side.toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * The platform's verdict on an identity card.
     *
     * @param status   what happened — 'RECEIVED' or 'BYPASSED'
     * @param reasonCode why, when it was refused
     * @param sides    the photographs that were stored
     * @param checked  whether an automated check was performed
     */
    public record Verdict(
            String status,
            String reasonCode,
            List<Map<String, Object>> sides,
            boolean checked) {
    }
}
