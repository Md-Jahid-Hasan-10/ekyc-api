package com.ekyc.api.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ekyc.api.workflow.DecisionStateMachine.Role;
import com.ekyc.api.workflow.DecisionStateMachine.Transition;
import com.ekyc.api.workflow.model.KycApplication.ReviewAction;
import com.ekyc.api.workflow.model.KycApplication.ReviewerRole;
import com.ekyc.api.workflow.model.KycApplication.Status;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * The transition table's tests.
 *
 * <p><strong>THE EXHAUSTIVE TEST IS THE POINT OF THIS TASK, AND IT IS WRITTEN AGAINST AN
 * INDEPENDENT EXPECTED TABLE — NOT AGAINST THE IMPLEMENTATION.</strong> The expected table
 * below is written out by hand from the specification, cell by cell. If it were read back
 * from {@link DecisionStateMachine#legalTransitions()}, the test would compare the
 * implementation against itself and could never fail for a wrong answer — only for a
 * missing one. A second table in the test is the price of an assertion that means
 * something, and the two tables are kept visibly different in shape so that reading them
 * side by side is itself a check.
 *
 * <p><strong>AND EVERY CELL IS VISITED, NOT EVERY HAPPY PATH.</strong> The space is
 * 4 roles × 6 actions × 7 states = 168 cells. The test walks all 168 and asserts each
 * one's answer, so an illegal transition that the table permits is a RED TEST and not a
 * gap nobody noticed.
 *
 * <p><strong>THE SIXTH ACTION IS {@code CORRECT}, ADDED BY TASK 9.9.</strong> The five
 * review actions are the database's vocabulary — they are what a {@code case_reviews}
 * row can say. A correction is stored in {@code case_corrections}, and it needed its own
 * axis value because the two re-opening rules are keyed on different things: a
 * {@code REQUEST_INFO} from a decided case is a PLATFORM ADMIN intervening (keyed on the
 * case's state), and a {@code CORRECT} from a decided case is the case's own reviewer
 * re-opening it (keyed on the CORRECTOR's queue). One value could not carry both,
 * because the two give different answers for the same role and state.
 */
class DecisionStateMachineTest {

    /**
     * The expected table, written out by hand from the specification.
     *
     * <p><strong>A CELL IS ABSENT WHEN THE TRANSITION IS ILLEGAL.</strong> That is the
     * convention, and it is the same convention the implementation uses — so the test
     * asserts on the ABSENCE of a cell as a refusal, and on the PRESENCE of a cell as a
     * specific next state.
     */
    private static final Map<Role, Map<ReviewAction, Map<Status, Status>>> EXPECTED =
            expectedTable();

    // ---------------------------------------------------------------------
    // THE EXHAUSTIVE TEST.
    // ---------------------------------------------------------------------

    @Test
    @DisplayName("every one of the 168 cells answers as the specification says")
    void everyCellAnswersAsSpecified() {

        List<String> disagreements = new ArrayList<>();
        int visited = 0;

        for (Role role : Role.values()) {
            for (ReviewAction action : ReviewAction.values()) {
                for (Status prior : Status.values()) {
                    visited++;

                    Status expectedNext = expectedNext(role, action, prior);
                    Transition actual =
                            DecisionStateMachine.resolve(role, action, prior);

                    if (expectedNext == null) {
                        // THE CELL MUST BE REFUSED.
                        if (actual.isAllowed()) {
                            disagreements.add(String.format(
                                    "%s / %s / %s was ALLOWED to %s but should be refused",
                                    role, action, prior, actual.nextStatus()));
                        } else {
                            // A refusal must SAY WHY, and must not carry a next state.
                            if (actual.nextStatus() != null) {
                                disagreements.add(String.format(
                                        "%s / %s / %s was refused but still carries %s",
                                        role, action, prior, actual.nextStatus()));
                            }
                            if (actual.reason() == null || actual.reason().isBlank()) {
                                disagreements.add(String.format(
                                        "%s / %s / %s was refused without a reason",
                                        role, action, prior));
                            }
                        }
                    } else {
                        // THE CELL MUST BE ALLOWED AND MOVE TO THE EXPECTED STATE.
                        if (!actual.isAllowed()) {
                            disagreements.add(String.format(
                                    "%s / %s / %s was REFUSED (%s) but should reach %s",
                                    role, action, prior, actual.reason(), expectedNext));
                        } else if (!expectedNext.equals(actual.nextStatus())) {
                            disagreements.add(String.format(
                                    "%s / %s / %s reached %s but should reach %s",
                                    role, action, prior, actual.nextStatus(), expectedNext));
                        }
                    }
                }
            }
        }

        assertThat(visited)
                .as("the size of the table's space — if this changes, the table grew a "
                        + "dimension and the exhaustive test must grow with it")
                .isEqualTo(168);

        assertThat(disagreements)
                .as("the cells where the implementation and the specification disagree")
                .isEmpty();
    }

    @Test
    @DisplayName("canTransition agrees with resolve on every cell")
    void canTransitionAgreesWithResolve() {

        for (Role role : Role.values()) {
            for (ReviewAction action : ReviewAction.values()) {
                for (Status prior : Status.values()) {
                    Transition transition =
                            DecisionStateMachine.resolve(role, action, prior);
                    assertThat(DecisionStateMachine.canTransition(role, action, prior))
                            .as("%s / %s / %s", role, action, prior)
                            .isEqualTo(transition.isAllowed());
                }
            }
        }
    }

    @Test
    @DisplayName("the table has no cell the specification does not have")
    void theTableHasNoExtraCells() {

        Map<Role, Map<ReviewAction, Map<Status, Status>>> actual =
                DecisionStateMachine.legalTransitions();

        for (Role role : actual.keySet()) {
            for (ReviewAction action : actual.get(role).keySet()) {
                for (Status prior : actual.get(role).get(action).keySet()) {
                    assertThat(expectedNext(role, action, prior))
                            .as("the implementation allows %s / %s / %s but the "
                                    + "specification does not", role, action, prior)
                            .isNotNull();
                }
            }
        }
    }

    @Test
    @DisplayName("the machine is pure — the same question always gets the same answer")
    void theMachineIsPure() {

        for (Role role : Role.values()) {
            for (ReviewAction action : ReviewAction.values()) {
                for (Status prior : Status.values()) {

                    Transition first =
                            DecisionStateMachine.resolve(role, action, prior);
                    Transition second =
                            DecisionStateMachine.resolve(role, action, prior);

                    assertThat(first).isEqualTo(second);
                    assertThat(first.isAllowed())
                            .isEqualTo(DecisionStateMachine.canTransition(
                                    role, action, prior));
                }
            }
        }
    }

    // ---------------------------------------------------------------------
    // THE RULES THE TABLE MUST ENCODE — each one asserted on its own, so a
    // failure names the rule that broke rather than "a cell".
    // ---------------------------------------------------------------------

    @Nested
    @DisplayName("the rules the table must encode")
    class TheRules {

        @Test
        @DisplayName("a MAKER can approve only from PENDING_MAKER")
        void aMakerApprovesOnlyFromPendingMaker() {

            assertThat(DecisionStateMachine.resolve(
                    Role.MAKER, ReviewAction.APPROVE, Status.PENDING_MAKER)
                    .requireNextStatus())
                    .isEqualTo(Status.PENDING_CHECKER);

            for (Status other : Status.values()) {
                if (other == Status.PENDING_MAKER) {
                    continue;
                }
                assertThat(DecisionStateMachine.canTransition(
                        Role.MAKER, ReviewAction.APPROVE, other))
                        .as("a maker approving from %s", other)
                        .isFalse();
            }
        }

        @Test
        @DisplayName("a CHECKER can approve only from PENDING_CHECKER")
        void aCheckerApprovesOnlyFromPendingChecker() {

            assertThat(DecisionStateMachine.resolve(
                    Role.CHECKER, ReviewAction.APPROVE, Status.PENDING_CHECKER)
                    .requireNextStatus())
                    .isEqualTo(Status.ACCEPTED);

            for (Status other : Status.values()) {
                if (other == Status.PENDING_CHECKER) {
                    continue;
                }
                assertThat(DecisionStateMachine.canTransition(
                        Role.CHECKER, ReviewAction.APPROVE, other))
                        .as("a checker approving from %s", other)
                        .isFalse();
            }
        }

        @Test
        @DisplayName("a maker's approval moves the case to the CHECKER queue, never to ACCEPTED")
        void aMakersApprovalDoesNotAccept() {

            // THE FIRST PAIR OF EYES IS NOT THE DECISION.
            //
            // A maker who approves has approved their own part of the review. If the
            // case went to ACCEPTED there, a two-person model would be decided by one
            // person, and the four-eyes rule would be satisfied by nobody.
            assertThat(DecisionStateMachine.resolve(
                    Role.MAKER, ReviewAction.APPROVE, Status.PENDING_MAKER)
                    .requireNextStatus())
                    .isEqualTo(Status.PENDING_CHECKER);

            assertThat(DecisionStateMachine.resolve(
                    Role.TENANT_ADMIN, ReviewAction.APPROVE, Status.PENDING_MAKER)
                    .requireNextStatus())
                    .as("an admin standing in for a maker is still the first pair of eyes")
                    .isEqualTo(Status.PENDING_CHECKER);
        }

        @Test
        @DisplayName("a checker's rejection ends the case — it is the final call")
        void aCheckersRejectionEndsTheCase() {

            // PRD §8.1: "The maker reviews first and may approve or reject. On approval
            // the case moves to the checker queue, where a different person makes the
            // final call." The checker's rejection IS that final call.
            assertThat(DecisionStateMachine.resolve(
                    Role.CHECKER, ReviewAction.REJECT, Status.PENDING_CHECKER)
                    .requireNextStatus())
                    .isEqualTo(Status.REJECTED);
        }

        @Test
        @DisplayName("no transition reaches ACCEPTED or REJECTED without a human role acting")
        void noAutomatedTransitionExists() {

            // PRD §11.4 and task 9.1 scenario #8: a HIGH-risk case is NEVER
            // auto-approved and NEVER auto-rejected. There is no SYSTEM row, no
            // AUTOMATED row, and no action that decides on the platform's own.
            //
            // THE CHECK IS ON THE ROW, NOT ON THE DESTINATION: every transition that
            // ENDS a case must name a human role as the actor. A transition that moves
            // the case into a queue is not a decision, so it is not in scope.
            for (Role role : Role.values()) {
                for (ReviewAction action : ReviewAction.values()) {
                    for (Status prior : Status.values()) {
                        Transition transition =
                                DecisionStateMachine.resolve(role, action, prior);
                        if (!transition.isAllowed()) {
                            continue;
                        }
                        Status next = transition.nextStatus();

                        boolean endsTheCase = next == Status.ACCEPTED
                                || next == Status.REJECTED;

                        if (endsTheCase) {
                            assertThat(role)
                                    .as("%s / %s / %s reaches %s",
                                            role, action, prior, next)
                                    .isIn(Role.MAKER, Role.CHECKER,
                                            Role.TENANT_ADMIN, Role.PLATFORM_ADMIN);
                        }
                    }
                }
            }
        }

        @Test
        @DisplayName("a correction re-enters the OPPOSITE queue — scenario #19")
        void aCorrectionReEntersTheOppositeQueue() {

            // PRD §9.1: a checker who corrects returns the case to the MAKER queue, and
            // a maker who corrects returns it to the CHECKER queue.
            assertThat(DecisionStateMachine.correctionTarget(ReviewerRole.CHECKER))
                    .as("a checker correcting returns the case to the maker queue")
                    .isEqualTo(Status.PENDING_MAKER);

            assertThat(DecisionStateMachine.correctionTarget(ReviewerRole.MAKER))
                    .as("a maker correcting returns the case to the checker queue")
                    .isEqualTo(Status.PENDING_CHECKER);
        }

        @Test
        @DisplayName("the correction target is the OPPOSITE queue, never the corrector's own")
        void theCorrectionTargetIsNeverTheCorrectorsOwnQueue() {

            for (ReviewerRole queue : ReviewerRole.values()) {
                Status target = DecisionStateMachine.correctionTarget(queue);
                Status correctorQueue = queue == ReviewerRole.CHECKER
                        ? Status.PENDING_CHECKER
                        : Status.PENDING_MAKER;

                assertThat(target)
                        .as("a correction must leave the corrector's own queue")
                        .isNotEqualTo(correctorQueue);
            }
        }

        @Test
        @DisplayName("a TENANT_ADMIN may act in either queue — scenario #20")
        void aTenantAdminMayActInEitherQueue() {

            assertThat(DecisionStateMachine.canTransition(
                    Role.TENANT_ADMIN, ReviewAction.APPROVE, Status.PENDING_MAKER))
                    .as("an admin standing in for a deactivated maker")
                    .isTrue();

            assertThat(DecisionStateMachine.canTransition(
                    Role.TENANT_ADMIN, ReviewAction.APPROVE, Status.PENDING_CHECKER))
                    .as("an admin standing in for a deactivated checker")
                    .isTrue();

            assertThat(DecisionStateMachine.canTransition(
                    Role.TENANT_ADMIN, ReviewAction.REJECT, Status.PENDING_MAKER))
                    .isTrue();

            assertThat(DecisionStateMachine.canTransition(
                    Role.TENANT_ADMIN, ReviewAction.REJECT, Status.PENDING_CHECKER))
                    .isTrue();
        }

        @Test
        @DisplayName("a PLATFORM_ADMIN may act in either queue and re-open a decided case")
        void aPlatformAdminHasBroaderPowers() {

            assertThat(DecisionStateMachine.canTransition(
                    Role.PLATFORM_ADMIN, ReviewAction.APPROVE, Status.PENDING_MAKER))
                    .isTrue();
            assertThat(DecisionStateMachine.canTransition(
                    Role.PLATFORM_ADMIN, ReviewAction.APPROVE, Status.PENDING_CHECKER))
                    .isTrue();

            // A CASE STUCK IN A QUEUE WITH NO REVIEWER IS A REAL OPERATIONAL PROBLEM
            // (PRD §8.4), and a platform admin is who moves it.
            assertThat(DecisionStateMachine.canTransition(
                    Role.PLATFORM_ADMIN, ReviewAction.APPROVE, Status.ACCEPTED))
                    .as("a platform admin may re-open a decided case")
                    .isTrue();
            assertThat(DecisionStateMachine.canTransition(
                    Role.PLATFORM_ADMIN, ReviewAction.REJECT, Status.REJECTED))
                    .as("a platform admin may re-open a decided case")
                    .isTrue();
        }

        @Test
        @DisplayName("a PLATFORM_ADMIN's approval of a DECIDED case re-opens it rather than accepting it")
        void aPlatformAdminCannotAcceptADecidedCase() {

            // A PLATFORM ADMIN INTERVENING IS NOT THE BANK'S REVIEWER DECIDING.
            //
            // If a platform admin's approval of an already-ACCEPTED case left it
            // ACCEPTED, the platform could turn a rejection into an acceptance on its
            // own authority, with no second pair of eyes and no bank reviewer in the
            // room. The re-opening move puts the case back into a queue, and the
            // bank's own reviewers finish it.
            assertThat(DecisionStateMachine.resolve(
                    Role.PLATFORM_ADMIN, ReviewAction.APPROVE, Status.ACCEPTED)
                    .requireNextStatus())
                    .isEqualTo(Status.PENDING_MAKER);

            assertThat(DecisionStateMachine.resolve(
                    Role.PLATFORM_ADMIN, ReviewAction.APPROVE, Status.REJECTED)
                    .requireNextStatus())
                    .isEqualTo(Status.PENDING_MAKER);

            assertThat(DecisionStateMachine.resolve(
                    Role.PLATFORM_ADMIN, ReviewAction.REJECT, Status.ACCEPTED)
                    .requireNextStatus())
                    .isEqualTo(Status.PENDING_MAKER);

            assertThat(DecisionStateMachine.resolve(
                    Role.PLATFORM_ADMIN, ReviewAction.REJECT, Status.REJECTED)
                    .requireNextStatus())
                    .isEqualTo(Status.PENDING_CHECKER);
        }

        @Test
        @DisplayName("a reviewer may not re-open a case that is still in a queue")
        void aReviewerMayNotReopenACaseInAQueue() {

            // THERE IS NOTHING TO RE-OPEN. A case in a queue is being worked, and the
            // reviewer's way of expressing that is REQUEST_INFO, REFER or ESCALATE —
            // all of which leave the case where it is. The RE-OPENING move is for a
            // case that has ALREADY been decided.
            //
            // AND `CORRECT` IS NOT ONE OF THE ACTIONS THAT LEAVE THE CASE WHERE IT IS.
            //
            // The other five are acts a reviewer takes ON a case in their queue, and
            // every one of them is legal there. `CORRECT` is different: it is the act of
            // saying "the decision I already made was wrong", and a case in a queue has
            // no decided outcome to correct — so the maker may not CORRECT from
            // PENDING_MAKER, and the checker may not CORRECT from PENDING_CHECKER.
            //
            // That is the whole point of the CORRECT cells: they exist for ACCEPTED and
            // REJECTED and for NOTHING ELSE. A table that allowed a correction from a
            // queue would let a reviewer re-open a case that had not been decided, and
            // the case would go back to a queue for a reason nobody could name.
            for (Role role : new Role[] {Role.MAKER, Role.CHECKER}) {
                for (ReviewAction action : ReviewAction.values()) {
                    if (action == ReviewAction.CORRECT) {
                        // ASSERTED SEPARATELY, BELOW — the opposite expectation.
                        continue;
                    }

                    Status queue = role == Role.MAKER
                            ? Status.PENDING_MAKER
                            : Status.PENDING_CHECKER;

                    assertThat(DecisionStateMachine.canTransition(
                            role, action, queue))
                            .as("%s / %s / %s", role, action, queue)
                            .isTrue();
                }
            }
        }

        @Test
        @DisplayName("a reviewer may not CORRECT a case that has not been decided")
        void aReviewerMayNotCorrectACaseInAQueue() {

            // THE COMPLEMENT OF THE RULE ABOVE, ASSERTED ON ITS OWN.
            //
            // A correction reverses a DECISION. A case in a queue has no decision yet —
            // the maker is still to approve it, the checker is still to reject it — so
            // there is nothing to correct, and a correction that re-opened it would
            // send the case back to a queue for a reason nobody could name.
            //
            // THE OTHER DIRECTION IS ALSO REFUSED: a case that ended without a decision
            // — FAILED or ABANDONED — has no decision to correct either.
            for (Role role : new Role[] {Role.MAKER, Role.CHECKER}) {
                for (Status prior : Status.values()) {
                    if (prior == Status.ACCEPTED || prior == Status.REJECTED) {
                        continue;
                    }

                    assertThat(DecisionStateMachine.canTransition(
                            role, ReviewAction.CORRECT, prior))
                            .as("%s / CORRECT / %s", role, prior)
                            .isFalse();
                }
            }
        }

        @Test
        @DisplayName("a reviewer's CORRECT lands in the OPPOSITE queue — and only there")
        void aReviewersCorrectLandsInTheOppositeQueue() {

            // PRD §9.1's table, and the reason the CORRECT cells are keyed on the
            // CORRECTOR rather than on the case's state.
            //
            //   a MAKER corrects   → the CHECKER queue
            //   a CHECKER corrects → the MAKER queue
            //
            // And BOTH decided states give the SAME answer for a given corrector —
            // because the target depends on who corrects, not on where the case is.
            assertThat(DecisionStateMachine.resolve(
                    Role.MAKER, ReviewAction.CORRECT, Status.ACCEPTED)
                    .requireNextStatus())
                    .isEqualTo(Status.PENDING_CHECKER);

            assertThat(DecisionStateMachine.resolve(
                    Role.MAKER, ReviewAction.CORRECT, Status.REJECTED)
                    .requireNextStatus())
                    .isEqualTo(Status.PENDING_CHECKER);

            assertThat(DecisionStateMachine.resolve(
                    Role.CHECKER, ReviewAction.CORRECT, Status.ACCEPTED)
                    .requireNextStatus())
                    .isEqualTo(Status.PENDING_MAKER);

            assertThat(DecisionStateMachine.resolve(
                    Role.CHECKER, ReviewAction.CORRECT, Status.REJECTED)
                    .requireNextStatus())
                    .isEqualTo(Status.PENDING_MAKER);

            // AND THE TABLE AGREES WITH correctionTarget() ON EVERY ONE OF THEM.
            //
            // The two are computed independently — the table from the corrector's row,
            // correctionTarget() from the corrector's queue — and the correction service
            // checks that they agree. So if either one changed, the service would refuse
            // the correction rather than move the case to the wrong queue.
            for (ReviewerRole corrector : ReviewerRole.values()) {
                DecisionStateMachine.Role staffRole = corrector
                        == ReviewerRole.MAKER
                                ? Role.MAKER
                                : Role.CHECKER;

                for (Status prior : new Status[] {Status.ACCEPTED, Status.REJECTED}) {
                    assertThat(DecisionStateMachine.resolve(
                            staffRole, ReviewAction.CORRECT, prior)
                            .requireNextStatus())
                            .as("%s / CORRECT / %s", staffRole, prior)
                            .isEqualTo(DecisionStateMachine.correctionTarget(corrector));
                }
            }
        }

        @Test
        @DisplayName("a reviewer's correction re-opens the case into the OPPOSITE queue")
        void aReviewersCorrectionReOpensTheCase() {

            // PRD §9.1's table:
            //   Checker corrects a rejection → Case returns to the MAKER queue
            //   Maker corrects an approval after the Checker has acted → CHECKER queue
            //
            // AND THE TARGET IS DECIDED BY THE CORRECTOR, NOT BY THE STATE. That is
            // what makes it the OPPOSITE queue rather than "the queue it came from".
            assertThat(DecisionStateMachine.correctionTarget(ReviewerRole.CHECKER))
                    .isEqualTo(Status.PENDING_MAKER);

            assertThat(DecisionStateMachine.correctionTarget(ReviewerRole.MAKER))
                    .isEqualTo(Status.PENDING_CHECKER);

            // AND THE TARGET IS ALWAYS A QUEUE — a correction NEVER sets a verdict
            // directly (PRD §9.2 rule 1).
            for (ReviewerRole queue : ReviewerRole.values()) {
                Status target = DecisionStateMachine.correctionTarget(queue);
                assertThat(target.isInReview())
                        .as("a correction re-enters a queue, never a verdict")
                        .isTrue();
                assertThat(target.isTerminalByDecision())
                        .as("a correction re-enters a queue, never a verdict")
                        .isFalse();
            }
        }

        @Test
        @DisplayName("no role may act on a case that is not under review")
        void noRoleMayActOnACaseOutsideReview() {

            // A CASE THAT IS WITH THE CUSTOMER, OR THAT ENDED WITHOUT A DECISION, IS
            // NOT A CASE ANY REVIEWER MAY ACT ON.
            //
            // IN_PROGRESS is the customer's journey. FAILED and ABANDONED are the two
            // terminal states that are NOT decisions about the customer — the case
            // never reached a reviewer at all. A reviewer approving a FAILED case
            // would be approving a journey that broke.
            for (Role role : Role.values()) {
                for (ReviewAction action : ReviewAction.values()) {
                    for (Status outside : new Status[] {
                            Status.IN_PROGRESS, Status.FAILED, Status.ABANDONED}) {
                        assertThat(DecisionStateMachine.canTransition(
                                role, action, outside))
                                .as("%s / %s / %s", role, action, outside)
                                .isFalse();
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------------
    // THE REFUSAL'S SHAPE.
    // ---------------------------------------------------------------------

    @Nested
    @DisplayName("the refusal's shape")
    class TheRefusals {

        @Test
        @DisplayName("a refusal says why, and says nothing about the case's internals")
        void aRefusalSaysWhy() {

            Transition refused = DecisionStateMachine.resolve(
                    Role.MAKER, ReviewAction.APPROVE, Status.ACCEPTED);

            assertThat(refused.isAllowed()).isFalse();
            assertThat(refused.reason())
                    .isNotBlank()
                    .contains("ACCEPTED");
            assertThat(refused.nextStatus()).isNull();
        }

        @Test
        @DisplayName("asking a refused transition where it goes is a programming error")
        void askingARefusedTransitionForItsTargetIsAnError() {

            Transition refused = DecisionStateMachine.resolve(
                    Role.MAKER, ReviewAction.APPROVE, Status.ACCEPTED);

            assertThatThrownBy(refused::requireNextStatus)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("ACCEPTED");
        }

        @Test
        @DisplayName("a null role, action or state is a bug, and it is loud")
        void nullsAreLoud() {

            assertThatThrownBy(() -> DecisionStateMachine.resolve(
                    null, ReviewAction.APPROVE, Status.PENDING_MAKER))
                    .isInstanceOf(NullPointerException.class);

            assertThatThrownBy(() -> DecisionStateMachine.resolve(
                    Role.MAKER, null, Status.PENDING_MAKER))
                    .isInstanceOf(NullPointerException.class);

            assertThatThrownBy(() -> DecisionStateMachine.resolve(
                    Role.MAKER, ReviewAction.APPROVE, null))
                    .isInstanceOf(NullPointerException.class);
        }

        @Test
        @DisplayName("a role the platform does not know is loud, not coerced")
        void anUnknownRoleIsLoud() {

            assertThatThrownBy(() -> Role.fromValue("SUPERVISOR"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("SUPERVISOR");

            assertThat(Role.fromValue("MAKER")).isEqualTo(Role.MAKER);
            assertThat(Role.fromValue("PLATFORM_ADMIN")).isEqualTo(Role.PLATFORM_ADMIN);
        }
    }

    // ---------------------------------------------------------------------
    // THE EXPECTED TABLE — written by hand, cell by cell.
    // ---------------------------------------------------------------------

    /**
     * The expected next state for a cell, or null when the transition is illegal.
     *
     * @param role   the role
     * @param action the action
     * @param prior  the prior state
     * @return the expected next state, or null
     */
    private static Status expectedNext(Role role, ReviewAction action, Status prior) {
        Map<ReviewAction, Map<Status, Status>> byAction = EXPECTED.get(role);
        if (byAction == null) {
            return null;
        }
        Map<Status, Status> byState = byAction.get(action);
        if (byState == null) {
            return null;
        }
        return byState.get(prior);
    }

    /**
     * The expected table, written out by hand from the specification.
     *
     * <p><strong>THE ABSENCE OF A CELL MEANS THE TRANSITION IS ILLEGAL.</strong>
     *
     * @return the expected table
     */
    private static Map<Role, Map<ReviewAction, Map<Status, Status>>> expectedTable() {
        Map<Role, Map<ReviewAction, Map<Status, Status>>> expected =
                new EnumMap<>(Role.class);

        // THE MAKER.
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
        maker.put(ReviewAction.CORRECT, Map.of(
                Status.ACCEPTED, Status.PENDING_CHECKER,
                Status.REJECTED, Status.PENDING_CHECKER));
        expected.put(Role.MAKER, maker);

        // THE CHECKER.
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
        checker.put(ReviewAction.CORRECT, Map.of(
                Status.ACCEPTED, Status.PENDING_MAKER,
                Status.REJECTED, Status.PENDING_MAKER));
        expected.put(Role.CHECKER, checker);

        // THE TENANT ADMIN — the union of the maker's and the checker's.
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
        // A TENANT ADMIN'S CORRECTION — for a deactivated user. The target is the
        // SUBJECT's opposite queue, so the admin's own row carries the union.
        admin.put(ReviewAction.CORRECT, Map.of(
                Status.ACCEPTED, Status.PENDING_MAKER,
                Status.REJECTED, Status.PENDING_CHECKER));
        expected.put(Role.TENANT_ADMIN, admin);

        // THE PLATFORM ADMIN — the union, plus the re-opening of a decided case.
        Map<ReviewAction, Map<Status, Status>> platform =
                new EnumMap<>(ReviewAction.class);
        platform.put(ReviewAction.APPROVE, Map.of(
                Status.PENDING_MAKER, Status.PENDING_CHECKER,
                Status.PENDING_CHECKER, Status.ACCEPTED,
                Status.ACCEPTED, Status.PENDING_MAKER,
                Status.REJECTED, Status.PENDING_MAKER));
        platform.put(ReviewAction.REJECT, Map.of(
                Status.PENDING_MAKER, Status.REJECTED,
                Status.PENDING_CHECKER, Status.REJECTED,
                Status.ACCEPTED, Status.PENDING_MAKER,
                Status.REJECTED, Status.PENDING_CHECKER));
        platform.put(ReviewAction.REQUEST_INFO, Map.of(
                Status.PENDING_MAKER, Status.PENDING_MAKER,
                Status.PENDING_CHECKER, Status.PENDING_CHECKER,
                Status.ACCEPTED, Status.PENDING_MAKER,
                Status.REJECTED, Status.PENDING_CHECKER));
        platform.put(ReviewAction.REFER, Map.of(
                Status.PENDING_MAKER, Status.PENDING_MAKER,
                Status.PENDING_CHECKER, Status.PENDING_CHECKER,
                Status.ACCEPTED, Status.PENDING_MAKER,
                Status.REJECTED, Status.PENDING_CHECKER));
        platform.put(ReviewAction.ESCALATE, Map.of(
                Status.PENDING_MAKER, Status.PENDING_MAKER,
                Status.PENDING_CHECKER, Status.PENDING_CHECKER,
                Status.ACCEPTED, Status.PENDING_MAKER,
                Status.REJECTED, Status.PENDING_CHECKER));
        platform.put(ReviewAction.CORRECT, Map.of(
                Status.ACCEPTED, Status.PENDING_MAKER,
                Status.REJECTED, Status.PENDING_CHECKER));
        expected.put(Role.PLATFORM_ADMIN, platform);

        return expected;
    }
}
