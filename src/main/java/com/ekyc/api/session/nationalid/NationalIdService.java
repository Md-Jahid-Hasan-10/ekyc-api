package com.ekyc.api.session.nationalid;

import com.ekyc.api.session.FieldEncryptionService;
import com.ekyc.api.session.SessionTenantScope;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * The national ID index: one canonical row per identity, and every later sighting RECORDED
 * AND FLAGGED rather than refused.
 *
 * <p><strong>THIS IS RISK R17, AND IT IS A DELIBERATE LIMITATION.</strong>
 *
 * <p>A duplicate national ID is a FLAG for review, not an automatic refusal. The reasons
 * are worth stating, because "just block it" looks obviously safer and is not:
 *
 * <ul>
 *   <li><strong>A TRANSCRIPTION ERROR looks exactly like a duplicate.</strong> A bank
 *       officer keying {@code 01712345678} as {@code 0171234567B} has produced a false
 *       duplicate, and an automatic block would refuse a legitimate customer over a typo —
 *       with the customer told nothing about why.</li>
 *   <li><strong>A LEGITIMATE RE-APPLICATION exists.</strong> A customer refused yesterday
 *       may reapply today, and a bank may require the journey to run again.</li>
 *   <li><strong>A HOUSEHOLD SHARED A PHONE, not an identity.</strong> Some identities are
 *       used by more than one person — a student ID used by a sibling, a business NID used
 *       by a relative.</li>
 *   <li><strong>A BAD ACTOR WOULD WORK AROUND IT ANYWAY.</strong> A block tells the
 *       attacker "this one is blocked" and nothing else.</li>
 * </ul>
 *
 * <p>So the duplicate is recorded and FLAGGED, a reviewer sees it, and a human decides.
 * The cost of that choice is that a determined duplicate sometimes gets through to a human
 * — and the benefit is that a legitimate customer is not refused by a machine over a
 * keystroke. The flag makes the case VISIBLE, which is the thing that helps the reviewer
 * either way.
 *
 * <p><strong>THE DUPLICATE IS A ROW OF ITS OWN, AND THAT IS THE POINT.</strong> If the
 * second sighting were refused, the table would hold one row per identity with a boolean on
 * it, and a reviewer could never learn that three journeys claimed the same NID — the
 * second and third were turned away at the door and never recorded. The flag is only
 * useful if the flagged rows EXIST. So the canonical row is unique (V18's partial unique
 * index) and the duplicates are rows of their own, each one flagged and each one naming the
 * session that produced it.
 *
 * <p><strong>AND WHERE THE CHECK RUNS IS NOT HERE.</strong> The design places the NID check
 * at SUBMIT time, after the identity has been captured by OCR — OCR is not accurate enough
 * to block on, and the identity does not exist before then. This service is the BEHAVIOUR
 * the index implements; the step that calls it is a later task's.
 */
@Service
public class NationalIdService {

    private static final Logger log = LoggerFactory.getLogger(NationalIdService.class);

    private final NationalIdRepository repository;

    private final SessionTenantScope tenantScope;

    public NationalIdService(NationalIdRepository repository, SessionTenantScope tenantScope) {
        this.repository = repository;
        this.tenantScope = tenantScope;
    }

    /**
     * Indexes a national ID sighting for a tenant.
     *
     * <p><strong>THE SCOPE IS OPENED HERE, BECAUSE A WRITE OUTSIDE A SCOPE IS REFUSED.</strong>
     * The {@code national_id_index} table has RLS enabled AND forced, and its policy has
     * only a {@code USING} clause — so on an INSERT, PostgreSQL uses that clause as the
     * row check, and a row whose {@code client_id} does not match the connection's
     * {@code app.client_id} setting is refused with "new row violates row-level security
     * policy".
     *
     * <p>That means a caller who forgot the scope would get a hard, confusing failure
     * rather than a silent wrong write — but a hard failure is still a failure the caller
     * has to know how to avoid. So this service opens the scope itself, and the
     * {@link #indexWithinScope} variant exists for the caller that already owns one.
     * This is the same shape as {@code ResumeService.issueLink} and
     * {@code ResumeService.issueLinkWithinScope}.
     *
     * @param clientId   the tenant
     * @param nationalId the national ID, in the clear
     * @param sessionId  the session that captured this sighting, or null
     * @return what was recorded
     */
    public IndexingResult index(UUID clientId, String nationalId, UUID sessionId) {
        return tenantScope.inScope(clientId,
                () -> indexWithinScope(clientId, nationalId, sessionId));
    }

    /**
     * Indexes a national ID sighting for a tenant, WITHOUT opening a scope.
     *
     * <p><strong>THE CALLER OWNS THE SCOPE HERE, AND THAT IS THE POINT.</strong> A write
     * made outside the transaction that read the canonical row would not see that row, and
     * the two would disagree about whether this sighting is canonical — which is the very
     * decision the index exists to make.
     *
     * <p>MUST run inside the tenant scope.
     *
     * @param clientId   the tenant
     * @param nationalId the national ID, in the clear
     * @param sessionId  the session that captured this sighting, or null
     * @return what was recorded
     */
    public IndexingResult indexWithinScope(UUID clientId, String nationalId, UUID sessionId) {
        String hash = FieldEncryptionService.hash(normalise(nationalId));

        Optional<UUID> canonical = repository.insertCanonical(clientId, hash, sessionId);

        if (canonical.isPresent()) {
            log.info("A national ID was indexed for tenant {} — the first sighting, so it is "
                    + "the canonical row.", clientId);
            return IndexingResult.canonical(canonical.get());
        }

        // THE DUPLICATE. It is RECORDED and FLAGGED, not refused.
        //
        // The canonical row is read rather than assumed, because the insert's conflict
        // handling tells us only that SOME canonical row exists — not which one, and not
        // whether it is the one this sighting would have been.
        Optional<NationalIdRepository.CanonicalRow> existing =
                repository.findCanonical(clientId, hash);

        UUID duplicateId = repository.insertDuplicate(clientId, hash, sessionId);

        log.info("A national ID was indexed for tenant {} and it DUPLICATED one already held "
                        + "by session {} — the sighting was recorded and FLAGGED for review, "
                        + "and the customer was NOT refused.",
                clientId, existing.map(NationalIdRepository.CanonicalRow::sessionId).orElse(null));

        return IndexingResult.duplicate(duplicateId,
                existing.map(NationalIdRepository.CanonicalRow::sessionId).orElse(null));
    }

    /**
     * Normalises the national ID.
     *
     * <p><strong>THE NORMALISATION IS THE PLATFORM'S, AND IT IS WRITTEN DOWN.</strong> A
     * national ID is case-folded, its whitespace stripped, and the Bangladesh NID
     * separators removed — so {@code 1234-5678901} and {@code 12345678901} are the SAME
     * identity. Without that, a duplicate check compares strings that differ only in
     * punctuation, and the check misses the duplicates it exists to find.
     */
    private String normalise(String nationalId) {
        if (nationalId == null || nationalId.isBlank()) {
            throw new IllegalArgumentException(
                    "A national ID is required to index an identity.");
        }

        return nationalId.trim()
                .replaceAll("\\s+", "")
                .replace("-", "")
                .toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * What an indexing did.
     *
     * @param canonical      whether the sighting was the FIRST one
     * @param rowId          the row that was written
     * @param firstSessionId the session that held the canonical row, or null
     */
    public record IndexingResult(boolean canonical, UUID rowId, UUID firstSessionId) {

        static IndexingResult canonical(UUID rowId) {
            return new IndexingResult(true, rowId, null);
        }

        static IndexingResult duplicate(UUID rowId, UUID firstSessionId) {
            return new IndexingResult(false, rowId, firstSessionId);
        }
    }
}
