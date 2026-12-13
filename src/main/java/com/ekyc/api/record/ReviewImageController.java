package com.ekyc.api.record;

import com.ekyc.api.common.CorrelationIdHolder;
import com.ekyc.api.common.TenantContextInterceptor.TenantIdentity;
import com.ekyc.api.auth.AuthService;
import com.ekyc.api.session.step.StepImageService;
import java.util.List;
import java.util.Locale;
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
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The photographs a reviewer has to see — the identity card and the selfie.
 *
 * <p><strong>WHY THE REVIEWER NEEDS A SEPARATE ROUTE FOR THE BYTES.</strong> The case
 * carries the step's RESULT — the verdict, the status, the image identifiers. The bytes
 * live in {@code session.step_images}, which the record role holds no privilege on. So
 * the reviewer asks for the bytes here, and this route serves them from the session
 * schema under the session's own tenant scope.
 *
 * <p><strong>AND WHY THE CUSTOMER'S OWN READ ROUTE IS NOT REUSED.</strong> The customer's
 * route is bound to the session token, and it reads the session the CALLER is in. A
 * reviewer is not in the customer's session and cannot be — so the reviewer needs a
 * route that takes the session id as a parameter and is bound to the reviewer's own
 * staff token.
 *
 * <p><strong>AND WHY THE TENANT COMES FROM THE STAFF TOKEN AND NEVER FROM THE PATH.</strong>
 * The session id is looked up through the tenant scope, and the tenant scope is set from
 * the reviewer's token. So a reviewer who names another bank's session id reads nothing:
 * the row is not visible under their tenant, and the route says the image is not there.
 * There is no way to read another bank's photograph by naming it.
 *
 * <p><strong>AND WHY NOTHING HERE LOGS THE CONTENT.</strong> The log lines carry the
 * image's id, its side and its size — never the bytes and never anything about the
 * person in the photograph.
 *
 * <p><strong>AND WHY THE PLATFORM TIER IS REFUSED.</strong> The platform tier manages
 * banks; a bank's cases are judged by that bank's own staff. The same rule the case
 * list and the case detail already follow, for the same reason: the photographs are the
 * most sensitive thing on the case, and the platform tier has no business reading them.
 */
@RestController
@RequestMapping("/dashboard/v1/reviews/records")
public class ReviewImageController {

    private static final Logger log = LoggerFactory.getLogger(ReviewImageController.class);

    /**
     * The platform tier's own role code.
     */
    private static final String PLATFORM_ADMIN_ROLE = "PLATFORM_ADMIN";

    /**
     * The steps whose photographs a reviewer may read.
     */
    private static final List<String> PHOTOGRAPHIC_STEPS = List.of(
            "NID_VERIFICATION",
            "FACE_VERIFICATION");

    private final RecordService recordService;

    private final AuthService authService;

    private final StepImageService imageService;

    /**
     * @param recordService the merged-records service
     * @param authService   the role reader
     * @param imageService  the photograph store
     */
    public ReviewImageController(RecordService recordService, AuthService authService,
            StepImageService imageService) {
        this.recordService = recordService;
        this.authService = authService;
        this.imageService = imageService;
    }

    /**
     * The photographs of one step, as the images themselves.
     *
     * <p><strong>THE BYTES COME BACK AS AN IMAGE, NOT AS AN ENVELOPE.</strong> The one
     * place in the platform where the response is the bytes themselves, and it says so in
     * its {@code Content-Type}. An envelope of base64 would be a third of the size of the
     * image and would have to be decoded by every reader.
     *
     * @param id       the session id or the application id
     * @param stepType which step's photographs
     * @param side     which side — 'FRONT', 'BACK' or 'SELFIE'
     * @return the image
     */
    @GetMapping("/{id}/images/{stepType}/{side}")
    public ResponseEntity<byte[]> read(@PathVariable UUID id,
            @PathVariable("stepType") String stepType,
            @PathVariable("side") String side) {

        UUID clientId = currentClientId();

        refusePlatformAdministrator(clientId);

        String step = stepType == null ? "" : stepType.trim().toUpperCase(Locale.ROOT);
        if (!PHOTOGRAPHIC_STEPS.contains(step)) {
            throw new RecordExceptions.Unprocessable(
                    "record.unknown_image_step",
                    "That step has no photographs. The photographic steps are: "
                            + String.join(", ", PHOTOGRAPHIC_STEPS) + ".",
                    Map.of("stepType", stepType));
        }

        KycRecord record = recordService.find(clientId, id)
                .orElseThrow(RecordExceptions.RecordNotFound::new);

        StepImageService.StoredImage stored = imageService
                .read(clientId, record.sessionId(), step, side)
                .orElse(null);

        if (stored == null) {
            throw new RecordExceptions.Unprocessable(
                    "record.image_not_found",
                    "There is no photo for that side.",
                    Map.of("stepType", step, "side", side));
        }

        // ONLY THE FACTS. NEVER THE CONTENT.
        log.info("A reviewer read the {} {} photograph of a case ({} bytes, {}).",
                step, stored.side(), stored.byteSize(), stored.contentType());

        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(stored.contentType()))
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "inline; filename=\"" + stored.side().toLowerCase(Locale.ROOT) + "\"")
                .body(stored.bytes());
    }

    /**
     * The calling tenant.
     *
     * <p><strong>IT COMES FROM THE STAFF TOKEN, NEVER FROM THE REQUEST.</strong>
     *
     * @return the tenant's identifier
     */
    private UUID currentClientId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();

        if (authentication == null
                || !(authentication.getPrincipal() instanceof TenantIdentity identity)) {
            throw new RecordExceptions.Unprocessable(
                    "record.unauthenticated",
                    "This endpoint requires the reviewer's staff token.",
                    Map.of());
        }

        return identity.clientId();
    }

    /**
     * The calling staff user.
     *
     * @return the user's identifier
     */
    private UUID currentUserId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();

        if (authentication == null || !(authentication.getDetails() instanceof UUID userId)) {
            throw new RecordExceptions.Unprocessable(
                    "record.unauthenticated",
                    "This endpoint requires the reviewer's staff token.",
                    Map.of());
        }

        return userId;
    }

    /**
     * Refuses the platform tier.
     *
     * @param clientId the calling tenant
     */
    private void refusePlatformAdministrator(UUID clientId) {
        List<String> roles = authService.rolesOf(clientId, currentUserId());

        boolean isPlatformAdmin = roles.stream()
                .anyMatch(PLATFORM_ADMIN_ROLE::equals);

        if (isPlatformAdmin) {
            throw new org.springframework.security.access.AccessDeniedException(
                    "A bank's cases are reviewed by that bank's own staff; the platform tier "
                            + "manages banks.");
        }
    }
}
