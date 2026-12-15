-- =====================================================================
--  db/migration/client/V28__branch_thana_and_address.sql
--
--  A BRANCH GETS A THANA, BECAUSE A DISTRICT ALONE IS NOT WHERE A
--  CUSTOMER APPLIES.
--
--  -------------------------------------------------------------------
--  WHY THIS MIGRATION EXISTS
--
--  `client.tenant_branches` carried a `district` column and nothing
--  else. The eight branches the platform seeded for the demo banks
--  were named after the DIVISIONS — "ঢাকা বিভাগীয় কেন্দ্র", the Dhaka
--  Division headquarters — and the district column held a free-text
--  division name:
--
--      code       name                       district
--      BRANCH-001 ঢাকা বিভাগীয় কেন্দ্র          ঢাকা
--      BRANCH-002 চট্টগ্রাম বিভাগীয় কেন্দ্র      চট্টগ্রাম
--      ...
--
--  A customer does not apply to a DIVISION. A customer applies to a
--  branch, and they find that branch by asking two questions in
--  order — which district are you in, and which thana of that
--  district — and then choosing the branch. A branch that knows its
--  district but not its thana cannot be found by that route at all,
--  because the middle question has no answer.
--
--  So the branch gains a THANa, and the district stops being a
--  free-text field the administrator types and becomes a choice from
--  the platform's list of the country's 64 districts.
--
--  -------------------------------------------------------------------
--  WHY NOTHING EXISTING IS ALTERED
--
--  `district` is NOT dropped and NOT retyped. It is nullable and it
--  keeps its value, and the eight seeded branches keep the division
--  name they were given — because that name is what the bank's own
--  data says, and rewriting it would make the seeded rows disagree
--  with what the seeder wrote.
--
--  So the branch gains TWO CODE COLUMNS — `district_code` and
--  `thana_code` — alongside the free-text `district` it already had.
--  The code is what the platform validates against and what the
--  customer's answer carries; the name is what a human reads. The two
--  are kept apart because they answer different questions: the code
--  says WHICH district, and the name says how this bank spells it.
--
--  A row with no `thana_code` is a LEGACY branch — one the platform
--  seeded before this migration, which knows no thana — and the
--  customer is not offered it until the administrator has given it a
--  district and a thana. See "THE LEGACY BRANCHES" below.
--
--  -------------------------------------------------------------------
--  WHY THE THANa IS NOT A FOREIGN KEY
--
--  `locations_thanas` lives in the same schema, and a foreign key
--  would be the obvious way to say "this thana is a real thana". But
--  a foreign key would ALSO mean that a row cannot name a thana
--  that is not in the table — and the seeded branches name a
--  DIVISION, not a thana, and the column must be able to hold
--  "nothing yet" while the administrator fills it in. A foreign key
--  would forbid the transition state that every legacy row is in.
--
--  So the reference is enforced by the SERVICE, which checks the
--  thana against the district and checks both against the reference
--  tables before writing. See `BranchService.requireUsableLocation`.
--
--  -------------------------------------------------------------------
--  WHY THE DUPLICATE-NAME RULE IS A PARTIAL UNIQUE INDEX
--
--  "The same branch name cannot be used twice in the same thana of
--  the same bank" — but it CAN be used twice in DIFFERENT thanas, and
--  it CAN be used twice in the same thana of DIFFERENT banks.
--
--  A plain UNIQUE (client_id, district, thana, name) would refuse all
--  of those, because the thana and the district are NULL for a legacy
--  row and NULLs compare as distinct — so a legacy row would not
--  collide with anything, but a real row would refuse a same-named
--  branch in a different thana of the same district, which is a
--  legitimate thing for a bank to have.
--
--  A PARTIAL UNIQUE INDEX, restricted to the rows that actually name
--  a thana, refuses exactly the collision that must be refused and
--  nothing else. It also leaves the legacy rows free, which is what
--  they need: a legacy row has no thana to be unique within.
--
--  It is keyed on the THANa CODE and not on the free-text name, so
--  that "the same thana" is the same place — and two spellings of one
--  thana's name are one thana.
--
--  -------------------------------------------------------------------
--  WHY THE ADDRESS IS FREE TEXT
--
--  A branch's address is a street, a holding, a landmark — none of
--  which the platform has a table for, and none of which the customer
--  chooses from a list. So it is free text, and it is OPTIONAL: a
--  branch may be identified by its district and thana alone, and a
--  bank that does not record street addresses is not thereby wrong.
--
--  -------------------------------------------------------------------
--  THE LEGACY BRANCHES
--
--  The eight branches the platform seeded have no thana. They are
--  NOT shown to a customer, and the reason is not that they are
--  closed — it is that the platform cannot offer a branch it cannot
--  place: a customer choosing a district and a thana needs a branch
--  IN that thana, and a branch with no thana is in none of them.
--
--  They ARE shown to the administrator, with a note that the
--  district and thana must be set. Once the administrator has set
--  both, the branch becomes an ordinary branch and the customer sees
--  it.
-- =====================================================================

ALTER TABLE client.tenant_branches
    ADD COLUMN IF NOT EXISTS district_code text;

ALTER TABLE client.tenant_branches
    ADD COLUMN IF NOT EXISTS thana_code text;

ALTER TABLE client.tenant_branches
    ADD COLUMN IF NOT EXISTS thana text;

ALTER TABLE client.tenant_branches
    ADD COLUMN IF NOT EXISTS address text;

-- The customer's cascade asks for "the bank's branches in this thana"
-- and for "the bank's branches in this district". Both are read on
-- every keystroke of the customer's picker, so both are indexed.
CREATE INDEX IF NOT EXISTS idx_tenant_branches_client_thana_code
    ON client.tenant_branches (client_id, thana_code)
    WHERE thana_code IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_tenant_branches_client_district_code
    ON client.tenant_branches (client_id, district_code)
    WHERE district_code IS NOT NULL;

-- THE DUPLICATE-NAME RULE.
--
-- Partial, because the rule is about branches that NAME a thana: two
-- branches of the same bank with the same name in the same thana are
-- the same branch written twice, and the customer would be offered
-- two identical rows and could not tell them apart.
--
-- The rule is scoped to the BANK (client_id) as well as the thana:
-- two banks may both have a "Mirpur Branch", and they are different
-- branches at different addresses.
--
-- The name is compared case-insensitively, because "Mirpur Branch"
-- and "mirpur branch" are the same branch to a customer reading them
-- in a dropdown, and the platform refuses the pair that differs only
-- in case.
CREATE UNIQUE INDEX IF NOT EXISTS uq_tenant_branches_client_thana_name
    ON client.tenant_branches (client_id, lower(thana_code), lower(name))
    WHERE thana_code IS NOT NULL;

-- The name is the customer's label and it has to fit a dropdown.
--
-- The database refuses a name longer than it can render, and an
-- empty name, so that the "same name" rule above is comparing
-- something a customer can read. A name of whitespace is refused by
-- the service as well; the CHECK here is the second line, not the
-- first.
ALTER TABLE client.tenant_branches
    DROP CONSTRAINT IF EXISTS ck_tenant_branches_name_not_blank;

ALTER TABLE client.tenant_branches
    ADD CONSTRAINT ck_tenant_branches_name_not_blank
    CHECK (length(btrim(name)) > 0);

ALTER TABLE client.tenant_branches
    DROP CONSTRAINT IF EXISTS ck_tenant_branches_name_length;

ALTER TABLE client.tenant_branches
    ADD CONSTRAINT ck_tenant_branches_name_length
    CHECK (char_length(name) <= 160);

-- The same for the optional address.
ALTER TABLE client.tenant_branches
    DROP CONSTRAINT IF EXISTS ck_tenant_branches_address_length;

ALTER TABLE client.tenant_branches
    ADD CONSTRAINT ck_tenant_branches_address_length
    CHECK (address IS NULL OR char_length(address) <= 400);

-- The reference data the thana names comes from is read by the
-- service, and the service reads it with this role.
GRANT USAGE ON SCHEMA client TO ekyc_client_app;
GRANT SELECT ON client.locations_districts TO ekyc_client_app;
GRANT SELECT ON client.locations_thanas TO ekyc_client_app;
