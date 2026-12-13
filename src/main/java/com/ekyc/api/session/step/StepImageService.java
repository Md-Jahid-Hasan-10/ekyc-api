package com.ekyc.api.session.step;

import com.ekyc.api.session.SessionExceptions;
import com.ekyc.api.session.SessionTenantScope;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * The photographs a customer takes during their journey.
 *
 * <p><strong>WHY THIS SERVICE EXISTS AT ALL.</strong> Until now the platform stored
 * nothing of a customer's photographs: the NID step posted its capture's METADATA and the
 * image stayed in the browser. That was not a decision — it was the absence of anywhere to
 * put a photograph. A bank cannot check an identity card it has never seen, and a maker
 * cannot look at a face they were never shown, so the photographs have to reach the
 * platform.
 *
 * <p><strong>AND WHY THE BYTES ARE WRITTEN BY THE PLATFORM AND NOT BY THE BROWSER.</strong>
 * The browser sends the bytes; the platform decides what they are. The content type is
 * read from the bytes' own MAGIC NUMBER, never from the browser's declared type — a
 * browser will happily declare {@code image/jpeg} for a file that is a PDF, and a
 * photograph that is not a photograph would be stored as one.
 *
 * <p><strong>AND WHY NOTHING HERE LOGS THE CONTENT.</strong> A photograph of an identity
 * card carries the customer's face and their national identity number. The only things
 * this service logs are the image's id, its size and its content type.
 *
 * <p><strong>WHY A RETAKED IMAGE REPLACES THE OLD ONE.</strong> The unique index on
 * (client, session, step, side) makes the write an upsert, so a customer who retakes the
 * back of their card four times leaves ONE photograph behind — the fourth. The first
 * three would be dead photographs of an identity card, and the platform has no reason to
 * keep them.
 */
@Component
public class StepImageService {

    private static final Logger log = LoggerFactory.getLogger(StepImageService.class);

    /**
     * The largest image the platform will accept, in bytes.
     *
     * <p><strong>WHY A LIMIT AT ALL.</strong> A photograph taken on a modern phone is a
     * couple of megabytes. Twenty megabytes is comfortably above that and comfortably
     * below the point where an unbounded upload is a denial-of-service lever. The limit is
     * checked on the BYTES the platform received, so a lying {@code Content-Length} does
     * not get past it.
     */
    public static final int MAXIMUM_IMAGE_BYTES = 20 * 1024 * 1024;

    /**
     * The code for an image the platform will not accept.
     */
    public static final String IMAGE_INVALID = "session.step_image_invalid";

    /**
     * The code for an image that is too large.
     */
    public static final String IMAGE_TOO_LARGE = "session.step_image_too_large";

    /**
     * The code for a step that takes no photographs.
     */
    public static final String STEP_TAKES_NO_IMAGE = "session.step_takes_no_image";

    /**
     * The sides the platform knows.
     */
    public static final String SIDE_FRONT = "FRONT";
    public static final String SIDE_BACK = "BACK";
    public static final String SIDE_SELFIE = "SELFIE";

    private static final List<String> KNOWN_SIDES = List.of(SIDE_FRONT, SIDE_BACK, SIDE_SELFIE);

    /**
     * The JPEG magic number — {@code FF D8 FF}.
     */
    private static final byte[] JPEG_MAGIC = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF};

    /**
     * The PNG magic number — {@code 89 50 4E 47 0D 0A 1A 0A}.
     */
    private static final byte[] PNG_MAGIC =
            {(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};

    private final JdbcTemplate sessionJdbcTemplate;

    private final SessionTenantScope tenantScope;

    public StepImageService(
            @Qualifier("sessionJdbcTemplate") JdbcTemplate sessionJdbcTemplate,
            SessionTenantScope tenantScope) {
        this.sessionJdbcTemplate = sessionJdbcTemplate;
        this.tenantScope = tenantScope;
    }

    /**
     * Stores a photograph taken during a step.
     *
     * @param clientId    the tenant
     * @param sessionId   the session the photograph was taken in
     * @param stepType    the step the photograph belongs to
     * @param side        which side — 'FRONT', 'BACK' or 'SELFIE'
     * @param contentType the type the browser declared
     * @param bytes       the bytes
     * @return the stored image's facts
     */
    public StoredImage store(UUID clientId, UUID sessionId, String stepType, String side,
                             String contentType, byte[] bytes) {

        if (bytes == null || bytes.length == 0) {
            throw new SessionExceptions.Unprocessable(
                    IMAGE_INVALID,
                    "The photo was empty. Please take it again.",
                    java.util.Map.of("side", normaliseSide(side)));
        }

        if (bytes.length > MAXIMUM_IMAGE_BYTES) {
            throw new SessionExceptions.Unprocessable(
                    IMAGE_TOO_LARGE,
                    "The photo is too large. Please take it again at a lower resolution.",
                    java.util.Map.of("side", normaliseSide(side),
                            "maximumBytes", MAXIMUM_IMAGE_BYTES));
        }

        String verifiedType = verifyType(bytes);
        String normalisedSide = normaliseSide(side);

        String digest = sha256(bytes);

        return tenantScope.inScope(clientId, () -> {
            UUID id = UUID.randomUUID();

            sessionJdbcTemplate.update("""
                    INSERT INTO session.step_images
                        (id, client_id, session_id, step_type, side, content_type,
                         image_bytes, sha256, byte_size)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (client_id, session_id, step_type, side)
                    DO UPDATE SET content_type = EXCLUDED.content_type,
                                  image_bytes = EXCLUDED.image_bytes,
                                  sha256 = EXCLUDED.sha256,
                                  byte_size = EXCLUDED.byte_size,
                                  created_at = now()
                    """,
                    id, clientId, sessionId, stepType, normalisedSide, verifiedType,
                    bytes, digest, bytes.length);

            // ONLY THE FACTS. NEVER THE CONTENT.
            log.info("A step image was stored for step {} side {} ({} bytes, {}).",
                    stepType, normalisedSide, bytes.length, verifiedType);

            // The row may have been an UPDATE — so read the id back rather than assume.
            UUID storedId = sessionJdbcTemplate.queryForObject("""
                    SELECT id FROM session.step_images
                    WHERE client_id = ? AND session_id = ? AND step_type = ? AND side = ?
                    """,
                    UUID.class, clientId, sessionId, stepType, normalisedSide);

            return new StoredImage(
                    storedId == null ? id : storedId,
                    stepType,
                    normalisedSide,
                    verifiedType,
                    bytes.length,
                    digest,
                    bytes);
        });
    }

    /**
     * Reads a photograph back.
     *
     * @param clientId  the tenant
     * @param sessionId the session
     * @param stepType  the step
     * @param side      which side
     * @return the image's bytes and facts, or empty when there is no such image
     */
    public java.util.Optional<StoredImage> read(UUID clientId, UUID sessionId, String stepType,
                                                String side) {
        String normalisedSide = normaliseSide(side);

        return tenantScope.inScope(clientId, () -> {
            List<StoredImage> found = sessionJdbcTemplate.query("""
                    SELECT id, step_type, side, content_type, byte_size, sha256, image_bytes
                    FROM session.step_images
                    WHERE client_id = ? AND session_id = ? AND step_type = ? AND side = ?
                    """,
                    (resultSet, row) -> new StoredImage(
                            resultSet.getObject("id", UUID.class),
                            resultSet.getString("step_type"),
                            resultSet.getString("side"),
                            resultSet.getString("content_type"),
                            resultSet.getInt("byte_size"),
                            resultSet.getString("sha256"),
                            resultSet.getBytes("image_bytes")),
                    clientId, sessionId, stepType, normalisedSide);

            return found.isEmpty() ? java.util.Optional.empty() : java.util.Optional.of(found.get(0));
        });
    }

    /**
     * Reads every photograph of a step.
     *
     * @param clientId  the tenant
     * @param sessionId the session
     * @param stepType  the step
     * @return the images, in no particular order
     */
    public List<StoredImage> readAll(UUID clientId, UUID sessionId, String stepType) {
        return tenantScope.inScope(clientId, () -> sessionJdbcTemplate.query("""
                SELECT id, step_type, side, content_type, byte_size, sha256, image_bytes
                FROM session.step_images
                WHERE client_id = ? AND session_id = ? AND step_type = ?
                """,
                (resultSet, row) -> new StoredImage(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getString("step_type"),
                        resultSet.getString("side"),
                        resultSet.getString("content_type"),
                        resultSet.getInt("byte_size"),
                        resultSet.getString("sha256"),
                        resultSet.getBytes("image_bytes")),
                clientId, sessionId, stepType));
    }

    /**
     * Verifies what the bytes actually are.
     *
     * <p><strong>WHY THE MAGIC NUMBER AND NOT THE DECLARED TYPE.</strong> A browser's
     * declared content type is a claim. The bytes' own first few bytes are a fact. So
     * the type is read from the bytes and the claim is ignored — and a file that is
     * neither a JPEG nor a PNG is refused rather than stored under a type it does not
     * have.
     *
     * @param bytes the bytes
     * @return the verified content type
     */
    private String verifyType(byte[] bytes) {
        if (startsWith(bytes, JPEG_MAGIC)) {
            return "image/jpeg";
        }
        if (startsWith(bytes, PNG_MAGIC)) {
            return "image/png";
        }

        throw new SessionExceptions.Unprocessable(
                IMAGE_INVALID,
                "The photo was not in a format we can accept. Please take it again.",
                java.util.Map.of());
    }

    /**
     * Whether the bytes begin with the given prefix.
     */
    private boolean startsWith(byte[] bytes, byte[] prefix) {
        if (bytes.length < prefix.length) {
            return false;
        }
        for (int index = 0; index < prefix.length; index++) {
            if (bytes[index] != prefix[index]) {
                return false;
            }
        }
        return true;
    }

    /**
     * The SHA-256 of the bytes.
     *
     * @param bytes the bytes
     * @return the hex digest
     */
    private String sha256(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(bytes));
        } catch (NoSuchAlgorithmException exception) {
            // SHA-256 is required of every Java platform. If it is absent, the JVM is
            // broken in a way the platform cannot continue with.
            throw new IllegalStateException("SHA-256 is not available on this platform.",
                    exception);
        }
    }

    /**
     * The side, in the form the platform stores.
     *
     * @param side the side as the caller named it
     * @return the normalised side
     */
    private String normaliseSide(String side) {
        if (side == null) {
            throw new SessionExceptions.Unprocessable(
                    IMAGE_INVALID,
                    "The photo did not say which side it was.",
                    java.util.Map.of());
        }

        String normalised = side.trim().toUpperCase(Locale.ROOT);

        if (!KNOWN_SIDES.contains(normalised)) {
            throw new SessionExceptions.Unprocessable(
                    IMAGE_INVALID,
                    "The photo did not say which side it was.",
                    java.util.Map.of("side", normalised));
        }

        return normalised;
    }

    /**
     * A stored photograph's facts, and its bytes.
     *
     * @param id          the image's id
     * @param stepType    the step it belongs to
     * @param side        which side
     * @param contentType its verified content type
     * @param byteSize    how many bytes
     * @param sha256      the hash of the bytes
     * @param bytes       the bytes themselves
     */
    public record StoredImage(
            UUID id,
            String stepType,
            String side,
            String contentType,
            int byteSize,
            String sha256,
            byte[] bytes) {
    }
}
