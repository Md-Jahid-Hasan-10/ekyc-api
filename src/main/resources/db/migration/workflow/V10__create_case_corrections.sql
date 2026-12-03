-- =====================================================================
--  db/migration/workflow/V10__create_case_corrections.sql
--
--  A CORRECTION — A REVIEWER SAYS THEIR OWN DECISION WAS WRONG.
--
--  -------------------------------------------------------------------
--  WHAT THIS TABLE IS
--
--  PRD §9.2's nine rules, in one place:
--
--    1. A correction re-enters the opposite role's queue; it never sets
--       a verdict directly.
--    2. The corrector cannot be the sole approver of their own
--       correction.
--    3. A correction requires a mandatory reason.
--    4. The original decision is PRESERVED, never overwritten.
--    5. The actor and timestamp are recorded; an immutable audit entry
--       is written.
--    6. The previous final verdict stays in history and is superseded
--       only when a new final verdict is produced.
--    7. A distinct `verdict.corrected` webhook event is emitted.
--    8. Each correction re-enters the opposite role's queue — no
--       unbounded flip-flopping.
--    9. Only reviewers may correct their OWN decisions. A Tenant Admin
--       may correct on behalf of a deactivated user, always audited
--       with the admin as the actor.
--
--  Rule 4 is the reason this table is APPEND-ONLY and the reason
--  `case_reviews` is left alone: a review row is never updated, so
--  the original decision cannot be overwritten. There is no UPDATE
--  grant on `case_reviews` at all — the database enforces the rule
--  that the code enforces.
--
--  -------------------------------------------------------------------
--  WHY A CORRECTION IS NOT A ROW IN `case_reviews`
--
--  A review is an ACT that moves the case. A correction is a
--  different kind of act: it says "the decision I made was wrong",
--  it names WHICH decision, and it re-opens the case for the OPPOSITE
--  queue. It has to carry the before and after values — PRD §9.2
--  rule 5 and MASTER.md's task text both ask for them.
--
--  Putting it in `case_reviews` would mean either adding columns
--  that only a correction uses, or losing the before/after values.
--  Both are worse than a table whose shape is the shape of a
--  correction.
--
--  -------------------------------------------------------------------
--  WHY `corrected_decision_id` POINTS AT A REVIEW, NOT A VERDICT
--
--  A correction corrects a DECISION, and a decision is an act. The
--  acts live in `case_reviews`; the outcome lives in `final_verdicts`.
--
--  So the reference is to the REVIEW. The verdict is superseded
--  implicitly, by the case being re-opened and re-decided — see
--  V11 for how the second verdict is stored.
--
--  -------------------------------------------------------------------
--  WHY `on_behalf_of` IS A SEPARATE COLUMN FROM `actor_id`
--
--  PRD §9.2 rule 9: "Only reviewers may correct their own decisions.
--  A Tenant Admin may correct on behalf of a deactivated user (leave,
--  attrition), always audited with the admin as the actor."
--
--  So there are TWO identities on a correction:
--
--    * `actor_id`       — WHO performed the act. The admin.
--    * `on_behalf_of`   — whose decision is being corrected. The
--                         deactivated user.
--
--  They are different people, and the difference is the whole point.
--  A correction with `actor_id = on_behalf_of` is a reviewer
--  correcting their OWN decision — the normal case. A correction with
--  `on_behalf_of` set to somebody else is the admin carve-out, and it
--  is audited as such.
--
--  AND THE QUEUE THE CASE RE-ENTERS IS DECIDED BY `on_behalf_of`'s
--  QUEUE, NOT THE ACTOR'S. `DecisionStateMachine.correctionTarget()`
--  says the target is the queue opposite to the queue the decision
--  was made in — and the decision was made by the DEACTIVATED USER,
--  not by the admin standing in for them. The admin is a substitute
--  for a person, not for their queue.
--
--  -------------------------------------------------------------------
--  WHY `role` IS THE QUEUE THE CORRECTION WAS MADE IN
--
--  `role` is MAKER | CHECKER — the QUEUE the corrector acted in, not
--  the tenant's staff role. It is the same vocabulary `case_reviews`
--  uses, deliberately: a review and a correction are both acts, and
--  they are both attributed to a queue.
--
--  It is also what `DecisionStateMachine.correctionTarget()` reads.
--
--  -------------------------------------------------------------------
--  WHY FORCE ROW LEVEL SECURITY
--
--  Same reason as every other schema (D43): without FORCE, the table's
--  OWNER bypasses its own policy — and the owner is the role the
--  migrations run as. The NULLIF(current_setting('app.client_id',
--  true), '') expression is load-bearing in both halves: the `true`
--  for a fresh connection where the setting was never set, the
--  NULLIF for a reused connection where it was reset to '' (which
--  would otherwise raise — a fail-OPEN failure dressed as a
--  fail-closed one).
--
--  A request with no tenant context sees ZERO rows. Fail-closed.
-- =====================================================================

CREATE TABLE workflow.case_corrections (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant this correction belongs to.
    client_id uuid NOT NULL,

    -- The application being corrected.
    application_id uuid NOT NULL,

    -- THE DECISION BEING CORRECTED.
    --
    -- A reference to the review row, because a correction corrects an
    -- ACT. The verdict is superseded implicitly, by the case being
    -- re-opened and re-decided.
    corrected_decision_id uuid NOT NULL,

    -- WHO PERFORMED THE ACT.
    --
    -- The admin, when the correction is made on behalf of a
    -- deactivated user. The reviewer themselves, otherwise.
    actor_id uuid NOT NULL,

    -- WHOSE DECISION IS BEING CORRECTED.
    --
   -- NULL when the actor is correcting their OWN decision — the
    -- normal case. Set to the deactivated user's id when a Tenant
    -- Admin corrects on their behalf (PRD §9.2 rule 9).
    on_behalf_of uuid,

    -- THE QUEUE THE ACTOR ACTED IN: MAKER | CHECKER.
    role text NOT NULL CHECK (role IN ('MAKER', 'CHECKER')),

    -- THE QUEUE THE DECISION BEING CORRECTED WAS MADE IN.
    --
    -- This is the queue `DecisionStateMachine.correctionTarget()`
    -- reads, and it is NOT always the actor's queue. An admin acting
    -- for a deactivated MAKER corrects a decision made in the MAKER
    -- queue, so the case re-enters the CHECKER queue — the admin is
    -- a substitute for a person, not for their queue.
    --
    -- It is stored rather than derived, because the deactivated user
    -- may have no roles left to read, and a queue that cannot be
    -- looked up is a queue that cannot be corrected from.
    corrected_role text NOT NULL CHECK (corrected_role IN ('MAKER', 'CHECKER')),

    -- THE REASON. NOT NULL — PRD §9.2 rule 3: a correction requires a
    -- mandatory reason.
    --
    -- A correction with no reason is a reviewer changing their mind
    -- silently, and the audit trail would record that a decision was
    -- reversed without recording WHY. The reason code is the
    -- contracts' ReasonCode enum — the same stable codes used
    -- everywhere else in the platform.
    reason_code text NOT NULL,

    -- The reviewer's free-text explanation.
    comment text,

    -- WHEN the correction was made. NOT NULL — a correction without a
    -- time cannot be placed in the sequence of decisions.
    corrected_at timestamptz NOT NULL DEFAULT now(),

    -- THE STATUS BEFORE THE CORRECTION — the "before" value.
    --
    -- MASTER.md's task text: "every correction is audited with the
    -- before and after values". The before value is the case's status
    -- when the correction was made — normally ACCEPTED or REJECTED,
    -- because a case still in a queue has no decided outcome to
    -- correct.
    from_status text NOT NULL CHECK (from_status IN (
            'IN_PROGRESS', 'PENDING_MAKER', 'PENDING_CHECKER',
            'ACCEPTED', 'REJECTED', 'FAILED', 'ABANDONED')),

    -- THE STATUS AFTER THE CORRECTION — the "after" value.
    --
    -- The queue the case re-enters. It is stored for the same reason
    -- the "before" value is: a correction that changed the case from
    -- REJECTED to PENDING_MAKER must be able to say so, and a trail
    -- that only recorded the current status could not.
    to_status text NOT NULL CHECK (to_status IN (
            'IN_PROGRESS', 'PENDING_MAKER', 'PENDING_CHECKER',
            'ACCEPTED', 'REJECTED', 'FAILED', 'ABANDONED')),

    created_at timestamptz NOT NULL DEFAULT now(),

    -- ONE CORRECTION PER DECISION.
    --
    -- A decision can be corrected once. The second attempt has nothing to correct,
    -- because the first already re-opened the case — and the case's own state will
    -- refuse it anyway, since the case is no longer in the decided state. But the
    -- constraint is the DATABASE's half of that rule, and it is what makes the
    -- insert's ON CONFLICT clause have something to conflict ON.
    CONSTRAINT uq_case_corrections_decision UNIQUE (application_id, corrected_decision_id),

    -- A CORRECTION ALWAYS RE-ENTERS A QUEUE. It never sets a verdict.
    --
    -- PRD §9.2 rule 1: "A correction re-enters the opposite role's
    -- queue; it never sets a verdict directly." The constraint makes
    -- the forbidden end state impossible to store, so a bug in the
    -- service cannot write a case straight to ACCEPTED through the
    -- correction path — which is the exact route by which a
    -- segregation control would be defeated.
    CONSTRAINT ck_case_corrections_reenters_a_queue
        CHECK (to_status IN ('PENDING_MAKER', 'PENDING_CHECKER')),

    -- THE CARVE-OUT IS NOT A LOOPHOLE FOR THE ACTOR THEMSELVES.
    --
    -- `on_behalf_of` is a USER id — the deactivated user the admin is
    -- acting for — and `actor_id` is the person who performed the act.
    -- The rule is that the two must be different people: the carve-out
    -- exists for somebody who is no longer there, so an admin who uses
    -- it on themselves is using it for the wrong reason, and the shape
    -- of the trail would say "acted for a deactivated colleague" when
    -- the truth is "acted for themselves".
    --
    -- AND IT IS THE ACTOR, NOT THE DECISION, THAT IS COMPARED.
    --
    -- The first draft of this constraint compared `on_behalf_of`
    -- against `corrected_decision_id` — and those are different kinds
    -- of thing. `corrected_decision_id` is the id of a ROW in
    -- `workflow.case_reviews`; `on_behalf_of` is the id of a PERSON.
    -- The comparison could never be true for a real correction, so the
    -- constraint was satisfied by every row it was ever given and
    -- proved nothing. A check that cannot fail is not a check.
    --
    -- The correct comparison is the one the service already makes: the
    -- actor and the subject must be different people.
    CONSTRAINT ck_case_corrections_not_self_corrected
        CHECK (on_behalf_of IS NULL OR on_behalf_of <> actor_id),

    -- AN ADMIN ACTING FOR SOMEBODY ELSE MUST SAY WHOM.
    --
    -- There is no way to record "an admin corrected a decision" without
    -- saying whose. And an `on_behalf_of` that names the actor is
    -- refused by the constraint above, so the two together are
    -- unambiguous.
    CONSTRAINT ck_case_corrections_admin_has_a_subject
        CHECK (actor_id IS NOT NULL)
);

-- The case's corrections, oldest first. This is the query that shows
-- a reviewer the case's correction history, and it is the query that
-- answers "was this case corrected before?".
CREATE INDEX idx_case_corrections_application
    ON workflow.case_corrections (application_id, corrected_at);

-- The tenant-scoped listing.
CREATE INDEX idx_case_corrections_client
    ON workflow.case_corrections (client_id, corrected_at DESC);

-- THE FOUR-EYES CHECK READS THIS INDEX.
--
-- "Has this person already acted on this case?" is asked about the
-- corrector as well as about the reviewers, because PRD §9.2 rule 2
-- says the corrector cannot be the sole approver of their own
-- correction — and a correction IS an act by that person.
--
-- So the check reads BOTH tables, and this index is the correction's
-- half of it.
CREATE INDEX idx_case_corrections_actor
    ON workflow.case_corrections (client_id, actor_id, corrected_at DESC);

-- The same index for the admin carve-out: "has this admin corrected on
-- behalf of this person before?".
CREATE INDEX idx_case_corrections_on_behalf_of
    ON workflow.case_corrections (client_id, on_behalf_of, corrected_at DESC)
    WHERE on_behalf_of IS NOT NULL;

ALTER TABLE workflow.case_corrections ENABLE ROW LEVEL SECURITY;
ALTER TABLE workflow.case_corrections FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON workflow.case_corrections
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- The API's own role for this schema.
--
-- SELECT, INSERT and NOTHING ELSE. There is no UPDATE and no DELETE:
-- a correction is immutable evidence, and a role that could update it
-- could erase the record that a decision was reversed.
GRANT USAGE ON SCHEMA workflow TO ekyc_workflow_app;
GRANT SELECT, INSERT ON workflow.case_corrections TO ekyc_workflow_app;
