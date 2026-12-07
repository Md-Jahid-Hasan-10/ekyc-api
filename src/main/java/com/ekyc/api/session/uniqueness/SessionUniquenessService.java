package com.ekyc.api.session.uniqueness;

import com.ekyc.api.session.resume.ResumeService;
import com.ekyc.api.session.uniqueness.UniquenessRepository.BlockingSession;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * The uniqueness rule: at most ONE active session per {@code (tenant, customerReference)}.
 *
 * <p><strong>THE RULE, AND WHAT EACH STATUS DOES.</strong>
 *
 * <table>
 *   <caption>Which statuses block a new session</caption>
 *   <tr><th>Status</th><th>Blocks?</th><th>Why</th></tr>
 *   <tr><td>{@code IN_PROGRESS}</td><td><strong>yes</strong></td>
 *       <td>The journey is running. A second one would be a second journey for the same
 *           customer, and the customer would have two handoff codes and no way to tell which
 *           is theirs.</td></tr>
 *   <tr><td>{@code ABANDONED}</td><td><strong>no</strong></td>
 *       <td>PRD §13.4: "FAILED, ABANDONED, EXPIRED → Yes, immediately. A failed attempt is
 *           not a customer relationship." The customer stopped — nothing was decided — so
 *           they may start a fresh journey at once. They may ALSO return to the abandoned
 *           journey and resume it: the resume path is additive, so the two do not compete.
 *           </td></tr>
 *   <tr><td>{@code FAILED}</td><td><strong>no</strong></td>
 *       <td>A terminal failure is OUR failure, not the customer's. The customer must not be
 *           locked out by their own failure — that is the task's own words, and it is the
 *           right rule: a bank that refuses a customer because their document was
 *           unreadable has locked a legitimate customer out of the product.</td></tr>
 *   <tr><td>everything else</td><td><strong>no</strong></td>
 *       <td>{@code ACCEPTED}, {@code REJECTED} and the pending states are a different
 *           subject — the re-KYC interval, which is a per-tenant policy and not this
 *           rule.</td></tr>
 * </table>
 *
 * <p><strong>THE CHECK RUNS AT SESSION CREATION, BEFORE ANY OTP IS SENT.</strong> That is
 * the whole reason the check is here and not at the phone-OTP step. A check at the OTP step
 * would need the phone number first, and asking "is this phone bound to a live session?"
 * and branching on the answer is a phone-number enumeration oracle. Here the platform is
 * asked about a CUSTOMER REFERENCE, and the caller supplied the customer reference itself —
 * so there is nothing to enumerate. The rule and the oracle are two different questions,
 * asked of two different identifiers, at two different moments, and only one of them is
 * asked before the phone number exists.
 *
 * <p><strong>THE REFUSAL IS SUCCESS-SHAPED, AND IT CARRIES THE EXISTING SESSION'S RESUME
 * PATH.</strong> The refusal is not an error and it does not say "a session already
 * exists" — an error-shaped answer about an existing session is an informative answer, and
 * the task requires the refusal to be indistinguishable in shape from a creation. So the
 * refusal returns the SAME response type, with the same fields, and the fields carry the
 * existing session's resume link.
 *
 * <p><strong>WHY A RESUME LINK AND NOT A NEW HANDOFF CODE.</strong> The session row stores
 * the handoff code as a HASH — a lookup does not need the value back — so the original
 * handoff URL cannot be recovered. Minting a fresh handoff code would overwrite the one the
 * bank may ALREADY have handed to the customer, and that customer would arrive at a URL
 * that no longer works. A resume link is additive: the original handoff URL keeps working,
 * the resume URL is a second way into the same journey, and neither breaks the other.
 *
 * <p><strong>AND THE RESPONSE BODY NEVER CONTAINS A PHONE NUMBER.</strong> The response
 * type carries no contact field at all, and the refusal adds none. There is nothing to leak
 * because there is nothing there.
 *
 * <p><strong>THE ATOMICITY IS THE PARTIAL UNIQUE INDEX, AND THE LOSER READS THE WINNER.</strong>
 * See {@link UniquenessRepository} for why the conflict is handled inside the statement
 * rather than caught as an exception.
 */
@Service
public class SessionUniquenessService {

    private static final Logger log = LoggerFactory.getLogger(SessionUniquenessService.class);

    /**
     * The status of a journey that is running.
     */
    public static final String STATUS_IN_PROGRESS = "IN_PROGRESS";

    /**
     * The status of a journey the customer walked away from.
     */
    public static final String STATUS_ABANDONED = "ABANDONED";

    /**
     * The channel a resume link is delivered on when the platform issues it itself.
     *
     * <p><strong>{@code LINK}, AND NOT {@code SMS} OR {@code EMAIL}.</strong> The link is
     * handed to the bank in the response, and the bank passes it to the customer through
     * whatever channel the bank uses. The platform did not send it, so claiming it was sent
     * by SMS would be a false record in the token's own channel column.
     */
    private static final String CHANNEL_LINK = "LINK";

    private final UniquenessRepository repository;

    private final ResumeService resumeService;

    public SessionUniquenessService(
            UniquenessRepository repository,
            ResumeService resumeService) {
        this.repository = repository;
        this.resumeService = resumeService;
    }

    /**
     * Finds the session that blocks a new one, if there is one.
     *
     * <p><strong>THE ACTIVE SESSION IS CHECKED FIRST, AND IT IS CHECKED WITHOUT A
     * WINDOW.</strong> An {@code IN_PROGRESS} session blocks for as long as it is
     * {@code IN_PROGRESS} — which is bounded by the session's own expiry and by whatever
     * moves it out of that state. There is no "the customer has been in progress for a week,
     * let them start again" rule, because an in-progress journey whose customer never came
     * back is exactly the abandoned case, and the abandoned case does not block at all.
     *
     * <p><strong>AND THERE IS ONLY ONE THING THAT BLOCKS.</strong> PRD §13.4: "FAILED,
     * ABANDONED, EXPIRED → Yes, immediately. A failed attempt is not a customer
     * relationship."
     *
     * <p>So an {@code ABANDONED} session does NOT block, and neither does a
     * {@code FAILED} one. The customer may start a fresh journey immediately, and they
     * may ALSO return to the abandoned journey and resume it — the resume path is
     * additive, so a new session and a resumed session can both be true at once, and
     * neither breaks the other.
     *
     * <p><strong>THE 24-HOUR ABANDONED WINDOW THAT USED TO BE HERE IS GONE, AND IT
     * WAS A DESIGN ERROR.</strong> It contradicted §13.4's "immediately" outright, and it
     * was mutually exclusive with the abandonment sweep: a session swept to ABANDONED at
     * expiry would block a new journey for 24 hours <em>after</em> the customer had
     * already been away for the full session TTL — a 48-hour total block that no reading
     * of the PRD supports. D112's rationale (the window matched the resume link's TTL)
     * is superseded: blocking and resumability are separate questions, and the resume
     * link is now what makes an abandoned journey resumable.
     *
     * <p>MUST run inside the tenant scope.
     *
     * @param clientId         the tenant
     * @param customerReference the bank's identifier for the customer
     * @param now              the moment of the check
     * @return the blocking session, or empty if a new session may be created
     */
    public Optional<BlockingSession> findBlockingSession(UUID clientId, String customerReference,
            Instant now) {

        // ONLY THE ACTIVE SESSION BLOCKS.
        //
        // The `now` parameter is kept because it is part of the method's contract and
        // because a caller that passes it expects the check to be taken at that moment;
        // but the rule no longer has a window to apply it to.
        return repository.findActive(clientId, customerReference);
    }

    /**
     * Builds the resume path for an existing session.
     *
     * <p><strong>MUST run inside the tenant scope, ON THE SAME CONNECTION AS THE REFUSAL.</strong>
     * The resume token is written to the database, and a write made outside the transaction
     * that decided to return it would survive a rollback of that transaction and point at a
     * session that does not exist. See
     * {@link ResumeService#issueLinkWithinScope}.
     *
     * @param clientId the tenant
     * @param session  the session the customer continues
     * @return the resume URL and the token it carries
     */
    public ResumeService.ResumeLink resumePathFor(UUID clientId, BlockingSession session) {
        log.info("Session {} is already active for this customer reference — the creation was "
                + "answered with the session's resume path rather than a second session.",
                session.sessionId());

        return resumeService.issueLinkWithinScope(clientId, session.sessionId(), CHANNEL_LINK);
    }
}
