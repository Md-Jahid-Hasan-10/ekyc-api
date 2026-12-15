-- =====================================================================
--  db/migration/client/V26__account_type_options_in_published_payloads.sql
--
--  THE PUBLISHED JOURNEYS THAT NAME NO ACCOUNT TYPES ARE GIVEN SOME.
--
--  -------------------------------------------------------------------
--  WHY THIS MIGRATION EXISTS
--
--  V24 gave the tenants that had NO published journey the platform's
--  default — and that default's payload carried a `stepConfig` with ONE
--  entry in it:
--
--      "stepConfig": {
--          "BRANCH_DETAILS": { "mode": "CUSTOMER_SELECT" }
--      }
--
--  The ACCOUNT_TYPE step was in that journey, but its configuration was
--  NOT in that payload. So the step's configuration was empty, and the
--  client reads the account types from exactly that configuration.
--
--  It read none. So it rendered the step's LEGEND and nothing under it:
--
--      Which kind of account do you want? *
--      [ Continue ]
--
--  The customer was asked which kind of account they wanted to open and
--  the page offered them NOTHING to pick. And the server — which falls
--  back to the platform's five default types when the configuration
--  names none — would have accepted any of them. The step was
--  answerable in principle and impossible in practice.
--
--  -------------------------------------------------------------------
--  WHY ONLY THE PAYLOADS THAT NAME NONE ARE TOUCHED
--
--  A tenant that published its OWN account types has decided what it
--  offers, and a backfill that overwrote it would destroy that decision.
--  So the payload is rewritten only where the `ACCOUNT_TYPE` entry is
--  ABSENT entirely — not where it is present with an empty list.
--
--  A tenant that published an empty list on purpose is saying "this
--  bank offers no account types", which is not a state the platform can
--  run, and it is not a state the seeder can produce. But it IS a
--  statement, and the rule here is the same one the seeder follows: the
--  platform fills in what the tenant did not say, and leaves alone
--  everything the tenant did say.
--
--  -------------------------------------------------------------------
--  WHY THE LIST IS THE PLATFORM'S FIVE
--
--      SAVINGS, CURRENT, STUDENT, FIXED_DEPOSIT, DPS
--
--  It MUST match the list the server ACCEPTS when the configuration
--  names none, and the list the client OFFERS when the configuration
--  names none. All three are one list — see
--  `com.ekyc.api.client.AccountTypeCatalog` — because a customer must
--  never be offered an answer the server would refuse.
--
--  The LABELS are written too. A customer reads a label, not an
--  identifier: "সঞ্চয়", not "SAVINGS". The bank's own server reads this
--  payload back as well, so the labels belong in it.
--
--  -------------------------------------------------------------------
--  WHY THIS MIGRATION IS RE-RUNNABLE
--
--    * the write is keyed on the ABSENCE of the `ACCOUNT_TYPE` key, and
--      a second run finds no payload without it;
--    * `jsonb_set` with `create_missing = true` CREATES the key, so the
--      second run writes the same value it wrote the first time.
--
--  It touches nothing else in the payload: the modules, the branch
--  step's mode and every other key are copied through unchanged.
--
--  -------------------------------------------------------------------
--  WHY THE PREDICATE IS "NO ACCOUNT_TYPE KEY" AND NOT "AN EMPTY
--  stepConfig"
--
--  A tenant that published OTHER steps' configuration but no
--  account-type configuration has the same defect as one that published
--  nothing: its account-type step's configuration is empty either way.
--  So the predicate names the thing that is actually wrong — the
--  missing account-type entry — and not one particular shape of
--  payload.
-- =====================================================================

UPDATE client.config_versions
SET payload = jsonb_set(
        payload,
        '{stepConfig,ACCOUNT_TYPE}',
        jsonb_build_object(
            'accountTypes', jsonb_build_array(
                'SAVINGS', 'CURRENT', 'STUDENT', 'FIXED_DEPOSIT', 'DPS'),
            'labels', jsonb_build_object(
                'SAVINGS', 'সঞ্চয়',
                'CURRENT', 'চলতি',
                'STUDENT', 'শিক্ষার্থী',
                'FIXED_DEPOSIT', 'ফিক্সড ডিপোজিট',
                'DPS', 'ডিপিএস'),
            'labelsEn', jsonb_build_object(
                'SAVINGS', 'Savings',
                'CURRENT', 'Current',
                'STUDENT', 'Student',
                'FIXED_DEPOSIT', 'Fixed deposit',
                'DPS', 'DPS')
        ),
        true
    )
WHERE status = 'PUBLISHED'
  AND payload ? 'stepConfig'
  AND NOT (payload -> 'stepConfig' ? 'ACCOUNT_TYPE');
