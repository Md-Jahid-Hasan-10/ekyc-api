package com.ekyc.api.session.step;

import com.ekyc.api.common.CorrelationIdHolder;
import com.ekyc.api.common.CredentialKind;
import com.ekyc.api.common.TenantContextInterceptor.TenantIdentity;
import com.ekyc.api.session.SessionExceptions;
import com.ekyc.contracts.api.ApiResponse;
import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * The photographs a customer takes, and the staff who look at them.
 *
 * <p><strong>WHY UPLOADING IS SEPARATE FROM THE STEP SUBMISSION.</strong> The step
 * endpoint records WHAT HAPPENED — "the card was verified" — and the photograph is the
 * evidence for it. If the bytes were inside the step's result, then every read of that
 * result would read a photograph, and the result table is read on every list, every
 * filter and every export.
 *
 * <p>So the photograph is uploaded first and gets an id, and the step's result names that
 * id. The order matters: a photograph uploaded for a step the customer then abandons is
 * an orphan the platform has no way to know about — and an orphan photograph of an
 * identity card is personal data with no owner.
 *
 * <p><strong>AND WHY THE CUSTOMER'S SESSION IS NOT IN THE PATH.</strong> It comes from
 * the credential, like every other customer route. A caller that could name another
 * session id could attach a photograph to somebody else's journey.
 */
@RestController
@RequestMapping("/verify/v1")
public class StepImageController {

    private static final Logger log = LoggerFactory.getLogger(StepImageController.class);

    private final StepImageService imageService;

    public StepImageController(StepImageService imageService) {
        this.imageService = imageService;
    }

    /**
     * Uploads a photograph taken during a step.
     *
     * <p><strong>THE PHOTOGRAPH'S SIDE IS A PARAMETER, NOT A GUESS.</strong> The NID step
     * takes two — the front of the card and the back — and the server cannot tell them
     * apart by looking at the pixels. So the caller says which side it is, and the
     * platform refuses a side it does not know.
     *
     * @param stepType which step the photograph belongs to
     * @param side     which side — 'FRONT', 'BACK' or 'SELFIE'
     * @param file     the photograph
     * @return the stored image's facts — never the bytes
     */
    @PostMapping(path = "/steps/{stepType}/images", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<ApiResponse<StepImageController.StoredImageResponse>> upload(
            @PathVariable("stepType") String stepType,
            @RequestParam("side") String side,
            @RequestParam("file") MultipartFile file) {

        Caller caller = currentCaller();

        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException exception) {
            // THE UPLOAD ARRIVED BUT ITS BYTES COULD NOT BE READ. The caller sent
            // something the container could not finish receiving.
            log.info("The image upload for step {} could not be read.", stepType);
            throw new SessionExceptions.Unprocessable(
                    StepImageService.IMAGE_INVALID,
                    "The photo was not received properly. Please take it again.",
                    Map.of("side", side));
        }

        StepImageService.StoredImage stored = imageService.store(
                caller.clientId(), caller.sessionId(), stepType, side,
                file.getContentType(), bytes);

        return ResponseEntity.ok(ApiResponse.success(
                new StoredImageResponse(
                        stored.id(), stored.stepType(), stored.side(), stored.contentType(),
                        stored.byteSize(), stored.sha256()),
                CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Reads a photograph back.
     *
     * <p><strong>THE BYTES ARE RETURNED AS AN IMAGE, NOT AS AN ENVELOPE.</strong> An
     * envelope of base64 would be a third of the size of the image and would have to be
     * decoded by every reader. This is the one place in the platform where the response
     * is the bytes themselves, and it says so in its {@code Content-Type}.
     *
     * @param stepType which step
     * @param side     which side
     * @return the image
     */
    @GetMapping("/steps/{stepType}/images/{side}")
    public ResponseEntity<byte[]> read(
            @PathVariable("stepType") String stepType,
            @PathVariable("side") String side) {

        Caller caller = currentCaller();

        StepImageService.StoredImage stored = imageService.read(
                caller.clientId(), caller.sessionId(), stepType, side).orElse(null);

        if (stored == null) {
            throw new SessionExceptions.Unprocessable(
                    StepImageService.IMAGE_INVALID,
                    "There is no photo for that side.",
                    Map.of("stepType", stepType, "side", side));
        }

        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(stored.contentType()))
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "inline; filename=\"" + stored.side().toLowerCase(java.util.Locale.ROOT)
                                + "\"")
                .body(stored.bytes());
    }

    /**
     * The caller: the tenant and the session, both from the credential.
     */
    private Caller currentCaller() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null
                || !(authentication.getPrincipal() instanceof TenantIdentity identity)) {
            throw new SessionExceptions.Unprocessable(
                    "session.unauthenticated",
                    "This endpoint requires a customer session token.",
                    Map.of());
        }

        CredentialKind kind = CredentialKind.of(authentication);
        if (kind != CredentialKind.SESSION_TOKEN) {
            log.info("A {} credential was presented to a customer session route.",
                    kind == null ? "unidentified" : kind);
            throw new SessionExceptions.Unprocessable(
                    "session.unauthenticated",
                    "This endpoint requires a customer session token.",
                    Map.of());
        }

        Object details = authentication.getDetails();
        if (!(details instanceof UUID sessionId)) {
            throw new SessionExceptions.Unprocessable(
                    "session.unauthenticated",
                    "The session token did not resolve to a session.",
                    Map.of());
        }

        return new Caller(identity.clientId(), sessionId);
    }

    /**
     * The caller of a customer route.
     *
     * @param clientId  the tenant
     * @param sessionId the session
     */
    private record Caller(UUID clientId, UUID sessionId) {
    }

    /**
     * A stored photograph's facts.
     *
     * <p><strong>AND NOT ITS BYTES.</strong> The customer is told the id, the size, the
     * verified type and the hash. The bytes come back from the read endpoint, and they
     * come back only to the session that owns them.
     *
     * @param id          the image's id
     * @param stepType    the step it belongs to
     * @param side        which side
     * @param contentType its verified content type
     * @param byteSize    how many bytes
     * @param sha256      the hash of the bytes
     */
    public record StoredImageResponse(
            UUID id,
            String stepType,
            String side,
            String contentType,
            int byteSize,
            String sha256) {
    }
}
