package com.ekyc.api.workflow;

import com.ekyc.api.workflow.model.KycApplication;
import com.ekyc.api.workflow.model.KycApplication.ReviewAction;
import com.ekyc.api.workflow.model.KycApplication.Status;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;

/**
 * The transition table — the authority on what is legal.
 *
 * <p><strong>THIS IS A DATA STRUCTURE, NOT A BRANCH.</strong> The whole point of the table
 * is that the answer to "what may a checker do here?" is the SAME answer everywhere, and
 * that the answer is <em>readable</em> rather than inferred. A scattering of {@code if}
 * statements across three services is three places to forget a rule, and the place it is
 * forgotten is the place where a case moves to a state it should never have reached.
 *
 * <p><strong>AND IT IS PURE.</strong> It reads no database, calls no service, and has no
 * side effects. It takes inputs and returns outputs. That is what makes it exhaustively
 * testable — every one of the 4 × 5 × 7 = 140 cells of the table can be asserted against an
 * expected answer, and a table that consulted the database could only be tested against
 * the database.
 *
 * <p><strong>THE MACHINE IS STATELESS.</strong> Two calls with the same arguments give the
 * same answer, always. Nothing is remembered between calls, because a stateful table would
 * make the answer depend on the order the calls arrived in — and the order two reviewers
 * act in is precisely the thing that must not decide the outcome.
 *
 * <h2>The three dimensions</h2>
 *
 * <p><strong>THE ROLE AXIS IS THE TENANT'S STAFF ROLE, NOT THE REVIEWER'S QUEUE ROLE.</strong>
 * There are three role vocabularies in the platform and they are different sets:
 *
 * <ul>
 *   <li>{@code auth.user_roles.role} and the contracts' {@code ReviewRole} — {@code MAKER},
 *       {@code CHECKER}, {@code TENANT_ADMIN}, {@code PLATFORM_ADMIN}. Four values.</li>
 *   <li>{@code workflow.case_reviews.role} and {@code case_status_history.actor_role} —
 *       {@code MAKER}, {@code CHECKER} (and {@code SYSTEM} in the history table). The
 *       QUEUE a person acted in.</li>
 * </ul>
 *
 * <p>This table's role axis is the FIRST of those, because the question it answers is
 * "what may a person <em>holding this staff role</em> do?" — and the second vocabulary
 * answers a different question, "in which queue did they act?". A reviewer holding both
 * {@code MAKER} and {@code CHECKER} is one person who may act in either queue, and the
 * four-eyes rule — which is about PEOPLE and not about roles — is what stops them filling
 * both. That rule is not in this table, because it needs the case's history, and this
 * table must stay pure.
 *
 * <h2>What the table does NOT encode, and why</h2>
 *
 * <p><strong>THE FOUR-EYES RULE IS NOT HERE.</strong> It needs the case's review history —
 * who has already acted — and the table has no history. It is enforced in
 * {@link ReviewService} and {@link VerdictService}, against the review rows. What this
 * table <em>can</em> encode is the role's standing to make the decision at all, which is
 * the half that is a fact about roles rather than about people.
 *
 * <p><strong>THE HIGH-RISK RULE IS NOT HERE, BUT ITS CONSEQUENCE IS.</strong> No transition
 * in this table moves a case to {@code ACCEPTED} or {@code REJECTED} without a named human
 * role acting. There is no row anywhere whose action is "the system decided", because
 * PRD §11.4 and task 9.1's scenario #8 both say a HIGH-risk case is never auto-approved
 * and never auto-rejected — and a table that could say "any role may approve this case"
 * would have an automated path through it.
 *
 * <h2>The action axis</h2>
 *
 * <p><strong>THE ACTION AXIS IS THE DATABASE'S VOCABULARY, NOT THE PROMPT'S.</strong>
 * MASTER.md task 9.2's prompt names six actions — {@code APPROVE}, {@code REJECT},
 * {@code REQUEST_CORRECTION}, {@code CORRECT}, {@code ESCALATE}, {@code RETURN_TO_MAKER}
 * — but {@code workflow.case_reviews.action} admits exactly five: {@code APPROVE},
 * {@code REJECT}, {@code REFER}, {@code REQUEST_INFO}, {@code ESCALATE}. The two sets share
 * three values. A table whose action axis the {@code case_reviews} table cannot store
 * would be describing transitions that could never be written down — and the table's whole
 * value is that it is the authority on what actually happens.
 *
 * <p>So the axis is the database's five, and the three the prompt names are handled the
 * way PRD §9 handles them: they are not three more actions, they are the CORRECTION
 * mechanism. PRD §9.2 rule 1 says a correction "re-enters the opposite role's queue; it
 * never sets a verdict directly" — so a correction is not an action on this table's axis
 * at all, it is a <em>route</em> through it, and PRD §8.2 says plainly that "There is no
 * send-back-for-correction state". A correction arrives as a {@code REQUEST_INFO} review
 * (the reviewer's act of asking) and it re-opens the case into the opposite queue, which
 * is what {@link #correctionTarget} computes. See D118.
 *
 * <h2>Scenario #19 — a correction re-enters the OPPOSITE queue</h2>
 *
 * <p>PRD §9.1's table is the authority:
 *
 * <table>
 *   <caption>Correction routing</caption>
 *   <tr><th>Corrector</th><th>Next queue</th></tr>
 *   <tr><td>Checker corrects a rejection</td><td>Maker</td></tr>
 *   <tr><td>Maker corrects an approval after the Checker acted</td><td>Checker</td></tr>
 * </table>
 *
 * <p>So the correction's target is determined by WHO corrects — not by the state the case
 * happens to be in, and not by the role the corrector holds. A checker who corrects sends
 * the case to the maker queue; a maker who corrects sends it to the checker queue. The
 * corrector cannot be the sole approver of their own correction, which is PRD §9.2 rule 2
 * and the reason the correction lands in the OPPOSITE queue rather than back with itself.
 *
 * <h2>Scenario #20 — a Tenant Admin acting on behalf of a deactivated user</h2>
 *
 * <p>PRD §9.2 rule 9: "Only reviewers may correct <strong>their own</strong> decisions. A
 * Tenant Admin may correct <strong>on behalf of a deactivated user</strong> (leave,
 * attrition), always audited with the admin as the actor."
 *
 * <p>So {@code TENANT_ADMIN} may act on a case in either queue — but the action it takes
 * is <strong>recorded as the admin</strong>, not as the deactivated user. The table says
 * the admin may act; it does not say the admin may impersonate. The impersonation is a
 * separate, narrower permission (the admin is acting FOR a specific named user), and
 * conflating "may act" with "may act as" is how an admin's action ends up in the trail
 * attributed to somebody who never acted.
 *
 * <p><strong>AND A PLATFORM_ADMIN'S BROADER POWERS DO NOT REACH THE VERDICT.</strong> The
 * prompt requires that "a PLATFORM_ADMIN has broader powers but still cannot approve their
 * own Maker decision if the review model requires two people — the four-eyes rule is not
 * bypassable by role". The four-eyes rule is about people and is enforced elsewhere
 * (above), so what the table encodes is the honest part: a platform admin may act in
 * either queue and may intervene on a decided case, but a platform admin is a
 * <em>reviewer acting under the review model</em>, and the review model decides how many
 * people are needed. A platform admin who is also the maker on a case is one person, and
 * the four-eyes rule says one person is not two.
 *
 * <h2>Why the table is built as an explicit enumeration and not as rules</h2>
 *
 * <p>Every cell is written out. A table built from rules ("a maker may approve only from
 * PENDING_MAKER") is more compact and hides the interesting cases behind the rule that
 * produces them; an explicit enumeration can be read, audited against the specification,
 * and — the reason that matters most — <strong>exhaustively tested</strong>. The test
 * iterates all 140 cells against an expected answer, so a cell that was forgotten is a
 * RED TEST rather than a gap nobody noticed.
 */
public final class DecisionStateMachine {

    /**
     * The role a person holds on the case.
     *
     * <p><strong>THE TENANT'S STAFF ROLE.</strong> The same four values as
     * {@code auth.user_roles.role} and the contracts' {@code ReviewRole}, and for the same
     * reason: the column's CHECK constraint is the enforcement point, so the set of roles
     * that can exist is the set of roles the platform can reason about.
     */
    public enum Role {

        /** Reviews in the maker queue — the first pair of eyes. */
        MAKER,

        /** Reviews in the checker queue — the second pair of eyes. */
        CHECKER,

        /** Administers the tenant. May act on a case on behalf of a deactivated user. */
        TENANT_ADMIN,

        /** Operates the platform across tenants. Broader powers, not a bypass of the rules. */
        PLATFORM_ADMIN;

        /**
         * Reads a stored value.
         *
         * @param value the stored value
         * @return the role
         */
        public static Role fromValue(String value) {
            for (Role role : values()) {
                if (role.name().equals(value)) {
                    return role;
                }
            }
            throw new IllegalArgumentException(
                    "Unknown staff role: " + value
                            + ". The database and this enum have diverged, and coercing the "
                            + "value into a known one would let a role the platform does not "
                            + "know about decide a case.");
        }
    }

    /**
     * The outcome of asking the table.
     *
     * <p><strong>A REFUSAL IS AN OUTCOME, NOT AN EXCEPTION.</strong> The table's callers
     * are services that have to <em>report</em> a refusal alongside the other answers, and
     * an exception thrown out of a pure function makes the function's result type a
     * partial function — which is exactly what a table must not be. So the answer is
     * always an object, and the object says whether the transition was allowed.
     *
     * @param allowed    whether the transition is legal
     * @param nextStatus the state the case moves to, when it is allowed
     * @param reason     why it was refused, when it was refused
     */
    public record Transition(boolean allowed,
            Status nextStatus,
            String reason) {

        /**
         * A legal transition.
         *
         * @param nextStatus the state the case moves to
         * @return the transition
         */
        public static Transition allowed(Status nextStatus) {
            return new Transition(true, nextStatus, null);
        }

        /**
         * An illegal transition.
         *
         * @param reason why it was refused
         * @return the transition
         */
        public static Transition refused(String reason) {
            return new Transition(false, null, reason);
        }

        /**
         * Whether the transition is legal.
         *
         * @return whether it is legal
         */
        public boolean isAllowed() {
            return allowed;
        }

        /**
         * The next state, when the transition is legal.
         *
         * @return the next state
         * @throws IllegalStateException if the transition was refused
         */
        public Status requireNextStatus() {
            if (!allowed) {
                throw new IllegalStateException(
                        "This transition was refused: " + reason
                                + ". Asking a refused transition where it goes has no answer.");
            }
            return nextStatus;
        }
    }

    /**
     * The table itself — {@code (role, action, priorState)} to the next state.
     *
     * <p><strong>A MAP OF MAPS OF MAPS, AND EVERY CELL WRITTEN OUT.</strong> The
     * alternative — deriving the answer from rules — is compact and hides the cases that
     * matter behind the rule that produces them. This enumeration can be read against the
     * specification line by line, and it can be tested exhaustively: every cell is either
     * in the map with a known answer or absent, and the test asserts the absence means
     * "refused" for all of them.
     */
    private static final Map<Role, Map<ReviewAction, Map<Status, Status>>> TABLE =
            buildTable();

    private DecisionStateMachine() {
        // Not instantiable. This class is a namespace, and the table is static.
    }

    /**
     * Whether a transition is legal.
     *
     * @param role       the role acting
     * @param action     the action
     * @param priorState the state the case is in
     * @return whether the transition is legal
     */
    public static boolean canTransition(Role role, ReviewAction action, Status priorState) {
        return resolve(role, action, priorState).isAllowed();
    }

    /**
     * The staff role that acts in a queue.
     *
     * <p><strong>THE QUEUE ROLE IS NOT A STAFF ROLE, AND THE TABLE ASKS ITS QUESTION IN
     * STAFF ROLES.</strong> There are two role vocabularies in this module and they are
     * different sets — the class javadoc says so at length. {@code case_reviews.role} and
     * {@link #correctionTarget} speak the QUEUE ({@code MAKER}, {@code CHECKER}); this
     * table's role axis is the STAFF role ({@code MAKER}, {@code CHECKER},
     * {@code TENANT_ADMIN}, {@code PLATFORM_ADMIN}). A caller holding the QUEUE role has to
     * put it into the table's vocabulary somehow, and the answer must be the SAME answer
     * everywhere.
     *
     * <p><strong>SO THE ANSWER LIVES HERE, AND NOT IN THE CALLERS.</strong> The mapping
     * was written out in two services — {@link ReviewService} and {@link VerdictService} —
     * and each kept a private copy. Two copies of a mapping is two places for it to drift,
     * and the drift would not be loud: a queue role that mapped to the wrong staff role
     * would simply make a legal transition illegal, and the table would report a refusal
     * for a rule that does not exist. One copy, here, is the fix.
     *
     * <p><strong>AND IT IS TOTAL.</strong> The queue role has exactly two values and both
     * of them are mapped, so there is no input this method cannot answer. A method that
     * could return null for a third value would put a null into the table's axis, and the
     * table answers a null with an exception (D116's totality rule) — which would be a
     * programming error reported as a crash rather than as a refusal.
     *
     * @param queueRole the queue a person acted in
     * @return the staff role that acts in that queue
     */
    public static Role staffRole(KycApplication.ReviewerRole queueRole) {
        Objects.requireNonNull(queueRole, "queueRole must not be null");

        return switch (queueRole) {
            case MAKER -> Role.MAKER;
            case CHECKER -> Role.CHECKER;
        };
    }

    /**
     * Resolves a transition.
     *
     * <p><strong>AN UNKNOWN ROLE, ACTION OR STATE IS A PROGRAMMING ERROR, NOT A
     * REFUSAL.</strong> A refusal means "this actor may not do this here" — a fact about
     * the world. A null argument means the caller asked a question the table cannot
     * answer, and answering it with "refused" would make a broken caller look like a
     * correctly-refused request. So the arguments are checked and the answer is an
     * exception, because an exception here is a bug and a bug should be loud.
     *
     * @param role       the role acting
     * @param action     the action
     * @param priorState the state the case is in
     * @return the transition — legal, with its next state, or refused, with its reason
     */
    public static Transition resolve(Role role, ReviewAction action, Status priorState) {
        Objects.requireNonNull(role, "role must not be null");
        Objects.requireNonNull(action, "action must not be null");
        Objects.requireNonNull(priorState, "priorState must not be null");

        Map<ReviewAction, Map<Status, Status>> byAction = TABLE.get(role);
        if (byAction == null) {
            return Transition.refused(
                    "That role has no transitions defined on this platform.");
        }

        Map<Status, Status> byState = byAction.get(action);
        if (byState == null) {
            return Transition.refused(
                    "That action is not available to this role.");
        }

        Status next = byState.get(priorState);
        if (next == null) {
            return Transition.refused(
                    "That action is not allowed while the case is " + priorState.value() + ".");
        }

        return Transition.allowed(next);
    }

    /**
     * The queue a correction re-enters.
     *
     * <p><strong>THE TARGET IS DECIDED BY WHO CORRECTS, NOT BY WHERE THE CASE IS.</strong>
     * PRD §9.1: a checker who corrects returns the case to the <em>maker</em> queue, and a
     * maker who corrects returns it to the <em>checker</em> queue. The correction lands in
     * the opposite queue from the corrector, because PRD §9.2 rule 2 says the corrector
     * cannot be the sole approver of their own correction — a checker who corrects and
     * then approved their own correction would defeat the four-eyes rule, and PRD v1.0
     * §9.5's free correction is called out in the corpus as "the most likely route by
     * which a four-eyes control is defeated".
     *
     * <p><strong>AND THE ADMIN ACTING ON BEHALF OF SOMEONE ELSE DOES NOT INHERIT THEIR
     * QUEUE.</strong> PRD §9.2 rule 9 says the admin acts <em>on behalf of a deactivated
     * user</em>, and the admin is recorded as the actor. The correction re-enters the
     * opposite queue from the queue the DEACTIVATED USER occupied — because the rule is
     * about the queue the decision was made in, and the admin is a substitute for that
     * person, not a substitute for their queue. A tenant admin who corrects on behalf of
     * a deactivated maker sends the case to the checker queue, and vice versa.
     *
     * @param correctorQueue the queue the corrector acted in — the queue of the user they
     *                       act for
     * @return the queue the case re-enters
     */
    public static Status correctionTarget(KycApplication.ReviewerRole correctorQueue) {
        Objects.requireNonNull(correctorQueue,
                "correctorQueue must not be null. A correction with no queue to correct "
                        + "from has no target, and guessing one would send a case to a "
                        + "queue nobody chose.");

        return correctorQueue == KycApplication.ReviewerRole.CHECKER
                ? Status.PENDING_MAKER
                : Status.PENDING_CHECKER;
    }

    /**
     * Every legal transition, for the exhaustive test.
     *
     * <p><strong>THE TABLE READS ITSELF BACK.</strong> The exhaustive test does not
     * re-enumerate the table by hand — it asks this method for the cells that ARE legal
     * and asserts that every other cell in the 140-cell space is refused. A hand-written
     * copy of the table in the test would be a second table, and a second table is the
     * thing this class exists to prevent.
     *
     * @return the legal transitions, keyed by role and action
     */
    public static Map<Role, Map<ReviewAction, Map<Status, Status>>> legalTransitions() {
        return Collections.unmodifiableMap(TABLE);
    }

    /**
     * Builds the table.
     *
     * <p><strong>EVERY CELL IS WRITTEN OUT, AND THE ABSENCE OF A CELL IS THE REFUSAL.</strong>
     * The table is built by declaring, for each role, which actions it may take and from
     * which states — so a cell that was forgotten is absent, and absent means refused.
     *
     * @return the table
     */
    private static Map<Role, Map<ReviewAction, Map<Status, Status>>> buildTable() {
        Map<Role, Map<ReviewAction, Map<Status, Status>>> table = new EnumMap<>(Role.class);

        // ----------------------------------------------------------------
        // THE MAKER — the first pair of eyes.
        //
        // The maker works the maker queue. A maker may approve or reject a
        // case that is waiting for the maker, and approving moves it to the
        // CHECKER queue, not to ACCEPTED — because the maker's approval is
        // the first of two pairs of eyes, and a case that went straight to
        // ACCEPTED on a maker's word would be decided by one person.
        //
        // A maker may also ASK for information, REFER a case, and ESCALATE
        // it, and those three actions leave the case where it is: they are
        // acts, not transitions. Escalation raises the case for the humans;
        // it does not move it to another queue, because what escalation
        // escalates TO is a configuration decision rather than a state.
        //
        // THE MAKER'S CORRECTION, FROM A DECIDED CASE.
        //
        // PRD §9.2 rule 9: "Only reviewers may correct their own decisions."
        // So a maker who has acted and wants that act revisited re-opens
        // the case — and PRD §9.1 says a maker's correction goes to the
        // CHECKER queue.
        //
        // AND THE TARGET IS THE SAME FOR BOTH DECIDED STATES, WHICH IS THE POINT.
        //
        // PRD §9.1's table is keyed on WHO CORRECTS, not on where the case is:
        //
        //   Checker corrects a rejection  → the MAKER queue
        //   Maker corrects an approval    → the CHECKER queue
        //
        // So a maker's correction always goes to the CHECKER queue — whether the case
        // was ACCEPTED or REJECTED. The case's state does not decide it; the
        // corrector's queue does. And that is exactly why the two decided states
        // share ONE target here: they are two cells with the SAME answer, because
        // the answer depends on the row (the maker), not on the column (the state).
        //
        // THAT IS WHAT MAKES THE CORRECTION KEYED ON THE CORRECTOR RATHER THAN ON
        // THE CASE. `correctionTarget()` computes the same answer independently —
        // from the corrector's queue — and the correction service checks that the
        // two agree, so neither one can drift without the other noticing.
        //
        // And PRD §9.2 rule 8 calls the reason out: "Each correction re-enters the
        // opposite role's queue, so there is no unbounded flip-flopping between two
        // people." A maker's correction never returns the case to the maker — and
        // the four-eyes check (in ReviewService) refuses the maker who corrected
        // from acting on the case again, so the case cannot be decided by the
        // person whose judgement was just overturned.
        //
        // THE MAKER MAY NOT CORRECT A CASE THAT IS STILL IN A QUEUE. There is
        // nothing to re-open: the case has no decided outcome yet, so there is no
        // decision to correct. Only ACCEPTED and REJECTED have cells.
        // ----------------------------------------------------------------
        Map<ReviewAction, Map<Status, Status>> maker = new EnumMap<>(ReviewAction.class);
        maker.put(ReviewAction.APPROVE, Map.of(
                Status.PENDING_MAKER, Status.PENDING_CHECKER));
        maker.put(ReviewAction.REJECT, Map.of(
                Status.PENDING_MAKER, Status.REJECTED));
        maker.put(ReviewAction.REQUEST_INFO, Map.of(
                Status.PENDING_MAKER, Status.PENDING_MAKER));
        maker.put(ReviewAction.REFER, Map.of(
                Status.PENDING_MAKER, Status.PENDING_MAKER));
        maker.put(ReviewAction.ESCALATE, Map.of(
                Status.PENDING_MAKER, Status.PENDING_MAKER));
        // A MAKER'S CORRECTION GOES TO THE CHECKER QUEUE — for either decided state.
        //
        // See the note above: the target is keyed on the CORRECTOR, so both decided
        // states share one answer.
        maker.put(ReviewAction.CORRECT, Map.of(
                Status.ACCEPTED, Status.PENDING_CHECKER,
                Status.REJECTED, Status.PENDING_CHECKER));
        table.put(Role.MAKER, maker);

        // ----------------------------------------------------------------
        // THE CHECKER — the second pair of eyes.
        //
        // The checker works the checker queue. A checker may approve or
        // reject a case waiting for the checker, and approving moves it to
        // ACCEPTED — because by the time a checker acts, the maker has
        // already had their say, and the two together are the decision.
        //
        // A CHECKER'S REJECTION ENDS THE CASE. PRD §8.1: "The maker
        // reviews first and may approve or reject. On approval the case
        // moves to the checker queue, where a different person makes the
        // final call." The checker's rejection IS that final call, so it
        // ends the case. A checker who disagrees may instead ASK
        // (REQUEST_INFO), and the correction mechanism then re-enters the
        // maker queue — but that is a different route, not this table's
        // "may this action happen from this state".
        //
        // THE CHECKER'S CORRECTION, FROM A DECIDED CASE.
        //
        // Same reasoning as the maker's: PRD §9.2 rule 9 lets a reviewer
        // correct their own decision, and PRD §9.1 says a checker's
        // correction goes to the MAKER queue. The checker who rejected a
        // case and now corrects it sends it back to the maker — and that
        // is the scenario #19 shape exactly.
        // ----------------------------------------------------------------
        Map<ReviewAction, Map<Status, Status>> checker = new EnumMap<>(ReviewAction.class);
        checker.put(ReviewAction.APPROVE, Map.of(
                Status.PENDING_CHECKER, Status.ACCEPTED));
        checker.put(ReviewAction.REJECT, Map.of(
                Status.PENDING_CHECKER, Status.REJECTED));
        checker.put(ReviewAction.REQUEST_INFO, Map.of(
                Status.PENDING_CHECKER, Status.PENDING_CHECKER));
        checker.put(ReviewAction.REFER, Map.of(
                Status.PENDING_CHECKER, Status.PENDING_CHECKER));
        checker.put(ReviewAction.ESCALATE, Map.of(
                Status.PENDING_CHECKER, Status.PENDING_CHECKER));
        // A CHECKER'S CORRECTION GOES TO THE MAKER QUEUE — for either decided state.
        //
        // PRD §9.1: "Checker corrects a rejection → the case returns to the MAKER
        // queue." And the target is keyed on the CORRECTOR, so the case's state does
        // not change the answer.
        checker.put(ReviewAction.CORRECT, Map.of(
                Status.ACCEPTED, Status.PENDING_MAKER,
                Status.REJECTED, Status.PENDING_MAKER));
        table.put(Role.CHECKER, checker);

        // ----------------------------------------------------------------
        // THE TENANT ADMIN — may act on a case on behalf of a DEACTIVATED
        // USER, and that action is audited (scenario #20).
        //
        // PRD §9.2 rule 9: "Only reviewers may correct their own decisions.
        // A Tenant Admin may correct on behalf of a deactivated user
        // (leave, attrition), always audited with the admin as the actor."
        //
        // So the admin may act in EITHER queue — the admin is stepping in
        // for a person who is no longer there to act. What the admin may
        // NOT do is approve a case in a way that skips the second pair of
        // eyes: an admin's approval in the maker queue moves the case to
        // the CHECKER queue, exactly as a maker's does, because the admin
        // is acting in the maker's place and the rule the case was
        // admitted under still applies.
        //
        // The constraint that actually bites is NOT "the admin cannot
        // approve" — it is that the admin's approval is ONE person's
        // approval, whoever they are standing in for. If the admin stands
        // in for the deactivated MAKER, the case still needs a checker. If
        // the admin stands in for the deactivated CHECKER, then a maker
        // already acted and the admin supplies the second pair of eyes.
        //
        // So the admin's table is the UNION of the maker's and the
        // checker's, and the four-eyes rule — which is about PEOPLE —
        // decides whether that is sufficient. The table cannot express
        // that, and that is exactly why the four-eyes rule lives
        // elsewhere: this table says the admin MAY act, and the
        // four-eyes check says whether the case has the two distinct
        // people it needs.
        //
        // AND THE ADMIN MAY RE-OPEN A DECIDED CASE, for the same reason
        // the reviewers may: PRD §9.2 rule 9's admin carve-out is a
        // CORRECTION power, and a correction re-opens the case.
        // ----------------------------------------------------------------
        Map<ReviewAction, Map<Status, Status>> admin = new EnumMap<>(ReviewAction.class);
        admin.put(ReviewAction.APPROVE, Map.of(
                Status.PENDING_MAKER, Status.PENDING_CHECKER,
                Status.PENDING_CHECKER, Status.ACCEPTED));
        admin.put(ReviewAction.REJECT, Map.of(
                Status.PENDING_MAKER, Status.REJECTED,
                Status.PENDING_CHECKER, Status.REJECTED));
        admin.put(ReviewAction.REQUEST_INFO, Map.of(
                Status.PENDING_MAKER, Status.PENDING_MAKER,
                Status.PENDING_CHECKER, Status.PENDING_CHECKER));
        admin.put(ReviewAction.REFER, Map.of(
                Status.PENDING_MAKER, Status.PENDING_MAKER,
                Status.PENDING_CHECKER, Status.PENDING_CHECKER));
        admin.put(ReviewAction.ESCALATE, Map.of(
                Status.PENDING_MAKER, Status.PENDING_MAKER,
                Status.PENDING_CHECKER, Status.PENDING_CHECKER));
        // A TENANT ADMIN'S CORRECTION — for a DEACTIVATED USER.
        //
        // PRD §9.2 rule 9: "A Tenant Admin may correct on behalf of a deactivated
        // user (leave, attrition), always audited with the admin as the actor."
        //
        // AND THE TARGET IS THE SUBJECT'S QUEUE, NOT THE ADMIN'S. The decision being
        // corrected was made in the DEACTIVATED USER's queue, and PRD §9.1 says the case
        // returns to the OPPOSITE queue FROM THAT ONE. The admin is standing in for a
        // person, not for their queue.
        //
        // So the table cannot answer this from the admin's row alone — and the
        // correction service does not ask it from the admin's row. It asks the table
        // about the SUBJECT's role, which is the MAKER's or the CHECKER's row, and
        // that row's CORRECT cell carries the subject's opposite queue.
        //
        // The cells below are therefore the union: an admin may re-open a decided case,
        // and the case lands in whichever queue is opposite to the SUBJECT's. They
        // exist so that the ADMIN's row is not empty for CORRECT — an empty row would
        // read as "an admin may never correct", which is false.
        //
        // AND THE ADMIN CORRECTING THEIR OWN DECISION IS REFUSED BY THE SERVICE, not
        // here — the table says a correction is legal from a decided state; it does not
        // say who is allowed to perform one, and that question needs the history.
        admin.put(ReviewAction.CORRECT, Map.of(
                Status.ACCEPTED, Status.PENDING_MAKER,
                Status.REJECTED, Status.PENDING_CHECKER));
        table.put(Role.TENANT_ADMIN, admin);

        // ----------------------------------------------------------------
        // THE PLATFORM ADMIN — broader powers, but NOT a bypass.
        //
        // The prompt: "a PLATFORM_ADMIN has broader powers but still
        // cannot approve their own Maker decision if the review model
        // requires two people — the four-eyes rule is not bypassable by
        // role."
        //
        // The four-eyes rule is enforced against the review ROWS by
        // ReviewService and VerdictService, and it does not read the
        // acting role. A platform admin who made the maker's review
        // cannot be the checker's review, whichever role they invoke —
        // because the rule counts PEOPLE.
        //
        // So the platform admin's table is the union of the maker's and
        // the checker's, for the same reason the tenant admin's is: the
        // platform admin acts in whichever queue the case is in, and the
        // four-eyes rule decides whether that is enough.
        //
        // THE ONE THING THE PLATFORM ADMIN MAY DO THAT A TENANT ADMIN
        // MAY NOT: act on a case whose tenant CANNOT PROGRESS IT.
        //
        // The prompt says a platform admin "has broader powers", and
        // PRD §8.3 names the platform's own operational reality — a
        // case in a queue with no available reviewer must be visible as
        // STUCK (PRD §8.4), and somebody has to be able to move it. The
        // tenant admin may act on behalf of a DEACTIVATED user (a person
        // who was there and is not any more); the platform admin may act
        // when the problem is that the tenant has nobody.
        //
        // SO A PLATFORM ADMIN'S APPROVAL OF A DECIDED CASE DOES NOT
        // ACCEPT IT. It RE-OPENS the case into the maker queue, because
        // a platform admin intervening is not the same as the bank's
        // reviewer deciding, and a case that goes straight to ACCEPTED on
        // a platform admin's word would have been decided by one person
        // who is not even the bank's employee.
        //
        // The platform admin may REJECT a decided case, and that rejection
        // lands in the CHECKER queue rather than ending the case — for
        // the same reason: the re-opening moves the case back into a
        // queue, and the bank's own reviewers finish it.
        // ----------------------------------------------------------------
        Map<ReviewAction, Map<Status, Status>> platformAdmin = new EnumMap<>(ReviewAction.class);
        platformAdmin.put(ReviewAction.APPROVE, Map.of(
                Status.PENDING_MAKER, Status.PENDING_CHECKER,
                Status.PENDING_CHECKER, Status.ACCEPTED,
                Status.ACCEPTED, Status.PENDING_MAKER,
                Status.REJECTED, Status.PENDING_MAKER));
        platformAdmin.put(ReviewAction.REJECT, Map.of(
                Status.PENDING_MAKER, Status.REJECTED,
                Status.PENDING_CHECKER, Status.REJECTED,
                Status.ACCEPTED, Status.PENDING_MAKER,
                Status.REJECTED, Status.PENDING_CHECKER));
        platformAdmin.put(ReviewAction.REQUEST_INFO, Map.of(
                Status.PENDING_MAKER, Status.PENDING_MAKER,
                Status.PENDING_CHECKER, Status.PENDING_CHECKER,
                Status.ACCEPTED, Status.PENDING_MAKER,
                Status.REJECTED, Status.PENDING_CHECKER));
        platformAdmin.put(ReviewAction.REFER, Map.of(
                Status.PENDING_MAKER, Status.PENDING_MAKER,
                Status.PENDING_CHECKER, Status.PENDING_CHECKER,
                Status.ACCEPTED, Status.PENDING_MAKER,
                Status.REJECTED, Status.PENDING_CHECKER));
        platformAdmin.put(ReviewAction.ESCALATE, Map.of(
                Status.PENDING_MAKER, Status.PENDING_MAKER,
                Status.PENDING_CHECKER, Status.PENDING_CHECKER,
                Status.ACCEPTED, Status.PENDING_MAKER,
                Status.REJECTED, Status.PENDING_CHECKER));
        // A PLATFORM ADMIN'S CORRECTION.
        //
        // The platform admin intervenes where the tenant has nobody — and PRD §8.4 says
        // a case with no available reviewer must be visible as STUCK. So the platform
        // admin may re-open a decided case, and the target is the same one the
        // platform admin's other re-opening cells name: the MAKER queue for an
        // ACCEPTED case and the CHECKER queue for a REJECTED one.
        //
        // AND THAT IS A DIFFERENT RULE FROM THE CORRECTOR'S, DELIBERATELY. The
        // platform admin is not correcting THEIR OWN decision — they are intervening,
        // and the case's state says which queue the bank's reviewers are in. The
        // reviewer's correction is keyed on the CORRECTOR, and the two rules are kept
        // apart because they answer different questions.
        platformAdmin.put(ReviewAction.CORRECT, Map.of(
                Status.ACCEPTED, Status.PENDING_MAKER,
                Status.REJECTED, Status.PENDING_CHECKER));
        table.put(Role.PLATFORM_ADMIN, platformAdmin);

        return Collections.unmodifiableMap(table);
    }
}
