-- =====================================================================
--  db/migration/client/V25__branch_step_mode_in_published_payloads.sql
--
--  THE PUBLISHED JOURNEYS THAT NAME NO BRANCH MODE ARE GIVEN ONE.
--
--  -------------------------------------------------------------------
--  WHY THIS MIGRATION EXISTS
--
--  V24 gave the tenants that had NO published journey the platform's
--  default — and that default's payload carried an EMPTY `stepConfig`:
--
--      "stepConfig": {}
--
--  A journey whose `stepConfig` carries no `BRANCH_DETAILS` entry gives
--  the customer's branch step an EMPTY configuration. The client reads
--  no mode from it, falls back to "the bank assigns the branch", shows
--  the customer "Your branch has already been assigned" and NO branch
--  list, and submits an empty branch id — which the server refuses
--  with "branchId — is required".
--
--  The customer could neither complete the step nor see what it was
--  asking. That is the bug this backfill removes.
--
--  V24 ITSELF IS NOT EDITED. A migration that has been applied is
--  immutable — Flyway checksums it, and an edited one stops the API
--  from booting at all. So the journeys V24 already wrote are repaired
--  here, and the journeys written from now on carry the mode because
--  `DefaultJourneySeeder` writes it.
--
--  -------------------------------------------------------------------
--  WHY ONLY THE TENANTS THAT SAID NOTHING ARE TOUCHED
--
--  A tenant that published its OWN branch mode has decided how its
--  branch step behaves, and a backfill that overwrote it would
--  destroy that decision. So the `stepConfig` is rewritten only where
--  it carries no `BRANCH_DETAILS` key at all.
--
--  The mode written is the platform's default — "the customer chooses"
--  — which is what a tenant that said nothing about a step it made
--  mandatory means. It MUST match `BranchCatalog.DEFAULT_MODE`; the
--  two cannot drift, because one is written into the database and the
--  other is what the server reads at run time.
--
--  -------------------------------------------------------------------
--  WHY THIS MIGRATION IS RE-RUNNABLE
--
--    * the write is keyed on the tenant's own published version, and a
--      second run finds no `BRANCH_DETAILS`-less payload to rewrite;
--    * `jsonb_set` on an absent key CREATES it, so the second run
--      writes the same value it wrote the first time.
--
--  It is safe either way, and it does not touch any other part of the
--  payload: the modules, the risk matrix and every other key are
--  copied through unchanged.
--
--  -------------------------------------------------------------------
--  WHY THE PREDICATE IS "NO BRANCH_DETAILS KEY" AND NOT "AN EMPTY
--  stepConfig"
--
--  A tenant that published OTHER steps' configuration but no branch
--  configuration has the same defect as one that published nothing:
--  its branch step's configuration is empty either way. So the
--  predicate names the thing that is actually wrong — the missing
--  branch entry — and not one particular shape of payload.
-- =====================================================================

UPDATE client.config_versions
SET payload = jsonb_set(
        payload,
        '{stepConfig,BRANCH_DETAILS}',
        jsonb_build_object('mode', 'CUSTOMER_SELECT'),
        true
    )
WHERE status = 'PUBLISHED'
  AND payload ? 'stepConfig'
  AND NOT (payload -> 'stepConfig' ? 'BRANCH_DETAILS');
