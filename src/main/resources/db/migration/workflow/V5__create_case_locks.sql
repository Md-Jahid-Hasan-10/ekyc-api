-- =====================================================================
--  db/migration/workflow/V5__create_case_locks.sql
--
--  THE LOCK THAT STOPS TWO REVIEWERS ACTING ON THE SAME CASE.
--
--  -------------------------------------------------------------------
--  WHAT THIS TABLE IS
--
--  One row per locked case. The row says: this case is being worked
--  by this reviewer, until this moment.
--
--  -------------------------------------------------------------------
--  WHY A LOCK TABLE AND NOT A COLUMN ON `kyc_applications`
--
--  A column on the applications table — `locked_by uuid`,
--  `locked_until timestamptz` — is the obvious design and it is wrong,
--  for a reason worth stating precisely:
--
--  With a column, ACQUIRING the lock is a read-then-write: read the
--  row, see it is unlocked, write your own id into it. Two reviewers
--  doing that at the same time both read "unlocked", both write, and
--  the second write WINS. Both reviewers believe they hold the lock,
--  and both act. That is the exact failure the lock exists to prevent.
--
--  With a lock TABLE, acquiring the lock is an INSERT with a
--  uniqueness constraint underneath it, and the database arbitrates:
--  the second insert is refused. The lock is won by the database's
--  own concurrency, not by the application's good manners.
--
--  -------------------------------------------------------------------
--  WHY `expires_at` IS NOT NULL
--
--  A lock that never expires is a deadlock: if the reviewer closes
--  their laptop, the case is locked forever and no one can work it.
--  Every lock has a deadline, and after the deadline the lock is
--  reclaimable.
--
--  This is why `locked_at` has a default of now() and `expires_at`
--  has NO default: the duration is the caller's decision (a long
--  review of a complex case deserves longer than a quick check), and
--  a default would quietly apply one bank's expectation to every
--  case.
--
--  -------------------------------------------------------------------
--  WHY THE LOCK IS DELETED, NOT MARKED EXPIRED
--
--  A released lock is DELETED. The lock table holds only live locks,
--  so "is this case locked?" is "does a row exist?", and the table
--  stays small — one row per case being worked RIGHT NOW, rather than
--  one row per case ever locked.
--
--  The history of who locked what and when is in the audit trail
--  (the worker's `audit_events`), not here. This table answers a
--  question about the PRESENT; the trail answers questions about the
--  PAST. Keeping the past here would make the present query slow
--  for no benefit.
--
--  -------------------------------------------------------------------
--  WHY `locked_at` AND `expires_at` MUST AGREE
--
--  A lock whose expiry is BEFORE its acquisition is a lock that was
--  already dead when it was taken, and the CHECK constraint refuses
--  to store it. The check is not cosmetic: it catches a clock skew
--  between the API and the database, or a caller that computed the
--  expiry wrongly, at the moment the row is written rather than at
--  the moment somebody tries to use a broken lock.
--
--  -------------------------------------------------------------------
--  WHY FORCE ROW LEVEL SECURITY
--
--  Same reason as every other schema (D43). The NULLIF(current_setting(
--  'app.client_id', true), '') expression is load-bearing in both
--  halves. A request with no tenant context sees ZERO rows.
--  Fail-closed.
-- =====================================================================

CREATE TABLE workflow.case_locks (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant this lock belongs to.
    client_id uuid NOT NULL,

    -- The case that is locked. UNIQUE — one live lock per case.
    --
    -- The UNIQUE constraint is the whole mechanism: acquiring the
    -- lock is an INSERT, and a second INSERT for the same case is
    -- refused by the database rather than won by whichever writer
    -- happened to be last. See the header note.
    application_id uuid NOT NULL,

    -- WHO holds the lock. NOT NULL — a lock held by nobody is not a
    -- lock.
    locked_by uuid NOT NULL,

    -- WHEN the lock was taken.
    locked_at timestamptz NOT NULL DEFAULT now(),

    -- WHEN the lock lapses. NOT NULL, and no default — see the header
    -- note. A lock without a deadline is a deadlock.
    expires_at timestamptz NOT NULL,

    CONSTRAINT uq_case_locks_application UNIQUE (application_id),

    -- The expiry must be after the acquisition. Without this, a lock
    -- can be born dead — which happens when a caller computes the
    -- expiry wrongly, or when the API's clock and the database's
    -- disagree.
    CONSTRAINT ck_case_locks_expiry_after_lock CHECK (expires_at > locked_at)
);

-- The expiry sweep: "which locks have lapsed?" This is the query that
-- reclaims a lock whose holder went away.
CREATE INDEX idx_case_locks_expires_at ON workflow.case_locks (expires_at);

-- The tenant-scoped listing.
CREATE INDEX idx_case_locks_client ON workflow.case_locks (client_id, locked_at DESC);

-- "Which cases is this reviewer holding?" — used to show a reviewer
-- their own open work, and to release their locks on logout.
CREATE INDEX idx_case_locks_locked_by ON workflow.case_locks (locked_by);

ALTER TABLE workflow.case_locks ENABLE ROW LEVEL SECURITY;
ALTER TABLE workflow.case_locks FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON workflow.case_locks
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- The API's own role for this schema.
GRANT USAGE ON SCHEMA workflow TO ekyc_workflow_app;
GRANT SELECT, INSERT, DELETE ON workflow.case_locks TO ekyc_workflow_app;
