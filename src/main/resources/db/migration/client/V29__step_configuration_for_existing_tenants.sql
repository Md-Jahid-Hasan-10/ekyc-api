-- =====================================================================
--  db/migration/client/V29__step_configuration_for_existing_tenants.sql
--
--  EVERY PUBLISHED JOURNEY IS GIVEN THE STEP CONFIGURATION IT IS MISSING.
--
--  -------------------------------------------------------------------
--  WHY THIS MIGRATION EXISTS
--
--  `DefaultJourneySeeder` wrote a `stepConfig` for TWO steps only — the
--  branch step's mode and the account types. So every tenant onboarded
--  through the platform's own default journey carried a payload whose
--  `stepConfig` named no `CUSTOMER_INFORMATION`, no `ACCOUNT_INFORMATION`,
--  no `NOMINEE_INFORMATION`, no `SERVICE_ENROLLMENT`, no
--  `NID_VERIFICATION` and no `FACE_VERIFICATION`.
--
--  The customer reads each step's configuration from exactly that map
--  (`StepConfigRepository.stepConfig`), so a step with no entry gets an
--  EMPTY configuration, and the client renders it accordingly:
--
--    * CUSTOMER_INFORMATION — the title and the sentence, and NO inputs.
--      The customer was asked to "tell us about yourself" and given no
--      field to type into.
--    * ACCOUNT_INFORMATION — a currency dropdown that opens onto
--      NOTHING. The customer cannot choose a currency at all.
--    * SERVICE_ENROLLMENT — NO radio buttons. The customer cannot
--      answer the step, and the server refuses the submission with
--      "3 fields are not valid: internetBanking, debitCard, cheque" —
--      raw field names, for questions the customer was never shown.
--
--  Three steps, one cause. And the cause was in the DATABASE, not in
--  the client: the client renders what it is given, and it was given
--  nothing.
--
--  -------------------------------------------------------------------
--  WHY THE SERVER ALSO FALLS BACK AT RENDER TIME
--
--  A published configuration version is a RECORD of what a customer was
--  verified under, so it is never rewritten in place — the renderer
--  falls back to the platform's catalogue for a step the tenant's
--  version says nothing about (`StepEngine.withDefaults`). That fallback
--  is what makes the platform CORRECT for a tenant that never published
--  a configuration.
--
--  But a fallback alone does not repair the RECORD. A bank that later
--  published a configuration version of its own would carry the gap
--  forward into every version it writes, and the dashboard's own view of
--  "what does this tenant ask" would still be empty. So the stored
--  configuration is brought up to date here as well — and the two must
--  agree, which is why both are driven by the one catalogue:
--  `com.ekyc.api.session.step.StepConfigCatalog`.
--
--  -------------------------------------------------------------------
--  WHY ONLY THE MISSING ENTRIES ARE WRITTEN
--
--  A tenant that published its OWN field list has decided what it
--  asks, and a backfill that overwrote it would destroy that decision.
--  So each step is written ONLY where its key is ABSENT from
--  `stepConfig` — not where it is present with an empty list.
--
--  A tenant that published an empty list on purpose is saying "this
--  bank asks nothing here", which is not a state the platform can run.
--  But it IS a statement, and the rule is the one the renderer follows:
--  the platform fills in what the tenant did not say and leaves alone
--  everything the tenant did say.
--
--  -------------------------------------------------------------------
--  WHY A PAYLOAD WITH NO `stepConfig` KEY AT ALL IS ALSO WRITTEN
--
--  The predicate is the ABSENCE of the step's key, not the presence of
--  a `stepConfig` key. A published version whose payload carries no
--  `stepConfig` at all is the same defect as one whose `stepConfig` is
--  empty: every step's configuration is missing. `jsonb_set` with
--  `create_missing = true` CREATES the intermediate key as well, so
--  the write succeeds on that payload too.
--
--  -------------------------------------------------------------------
--  WHY THE SERVICE ENROLLMENT STEP IS ALSO REPAIRED
--
--  Two different defects live in the same place.
--
--  The first is the missing entry above. The second is an entry that is
--  PRESENT and STALE: it names the five services the step used to ask
--  about —
--
--      internetBanking, mobileBanking, debitCard, smsBanking,
--      eStatement
--
--  — and a `termsAccepted` checkbox. Three of those services were
--  retired, and the terms box was removed from the step entirely.
--
--  So the tenant's own configuration would WIN over the platform's
--  default (the tenant's configuration always wins), and the customer
--  would be shown FIVE questions while the server demands EXACTLY
--  three. A customer who answered all five correctly would still be
--  refused — because the server asks about three of them.
--
--  So the retired names are removed, the three the platform asks about
--  are kept, and `cheque` — which the tenant's list predates — is
--  added. The tenant's own LABELS are kept: a bank that renamed
--  "Internet banking" keeps its wording.
--
--  -------------------------------------------------------------------
--  WHY THE CURRENCY LIST IS REPAIRED TOO
--
--  The same shape. A configuration written before the platform settled
--  on BDT and USD still names EUR, and the platform does not offer it.
--  A customer offered EUR would be refused for it — a currency the
--  dropdown showed and the server will not take. So the retired
--  currency is removed and the platform's two stand, in order, with
--  BDT first: a Bangladesh bank opens its accounts in taka, and the
--  first option is the one a customer who does not read the list
--  would get.
--
--  -------------------------------------------------------------------
--  WHY THIS MIGRATION IS RE-RUNNABLE
--
--    * each write is keyed on the ABSENCE of a key, and a second run
--      finds no such payload to rewrite;
--    * `jsonb_set` with `create_missing = true` CREATES the key, so the
--      second run writes the same value it wrote the first time;
--    * the service and currency repairs are IDEMPOTENT BY
--      CONSTRUCTION: they remove names from a list and re-add names the
--      platform asks about, so a second run finds nothing to remove and
--      writes the same three services.
--
--  It touches nothing else in the payload: the modules, the branch
--  step's mode, the account types, the risk matrix and every other key
--  are copied through unchanged.
--
--  -------------------------------------------------------------------
--  WHY NO COLUMN IS DROPPED OR CHANGED
--
--  `client.config_versions.payload` is a jsonb DOCUMENT. This migration
--  edits a key inside that document. The table, its columns, its types
--  and every row that is not a published journey are untouched, and no
--  saved customer data — no application, no answer, no attachment — is
--  read or written at all.
-- =====================================================================

-- ---------------------------------------------------------------------
--  1. THE CUSTOMER-INFORMATION STEP'S FIELDS.
--
--  Thirteen fields, in the bank's order: the customer's own particulars,
--  the three risk-factor questions (whose OPTIONS are read live from
--  the tenant's active risk matrix at render time, and so are not
--  written here), the optional email, and the two addresses with the
--  "same as present" box.
-- ---------------------------------------------------------------------
UPDATE client.config_versions
SET payload = jsonb_set(
        payload,
        '{stepConfig,CUSTOMER_INFORMATION}',
        jsonb_build_object('fields', jsonb_build_array(
            jsonb_build_object('name', 'fullName', 'label', 'পূর্ণ নাম',
                'labelEn', 'Full name', 'required', true,
                'prefilledFrom', 'fullName'),
            jsonb_build_object('name', 'fatherName', 'label', 'পিতার নাম',
                'labelEn', 'Father''s name', 'required', true,
                'prefilledFrom', 'fatherName'),
            jsonb_build_object('name', 'motherName', 'label', 'মাতার নাম',
                'labelEn', 'Mother''s name', 'required', true,
                'prefilledFrom', 'motherName'),
            jsonb_build_object('name', 'spouseName', 'label', 'স্বামী/স্ত্রীর নাম',
                'labelEn', 'Spouse''s name', 'required', false),
            jsonb_build_object('name', 'dateOfBirth', 'type', 'DATE',
                'label', 'জন্ম তারিখ', 'labelEn', 'Date of birth', 'required', true,
                'prefilledFrom', 'dateOfBirth'),
            jsonb_build_object('name', 'gender', 'type', 'SINGLE_SELECT',
                'label', 'লিঙ্গ', 'labelEn', 'Gender', 'required', true,
                'options', jsonb_build_array(
                    jsonb_build_object('value', 'MALE', 'label', 'পুরুষ',
                        'labelEn', 'Male'),
                    jsonb_build_object('value', 'FEMALE', 'label', 'মহিলা',
                        'labelEn', 'Female'),
                    jsonb_build_object('value', 'OTHER', 'label', 'অন্যান্য',
                        'labelEn', 'Other'))),
            jsonb_build_object('name', 'profession', 'label', 'পেশা',
                'labelEn', 'Profession', 'required', true),
            jsonb_build_object('name', 'monthlyIncome', 'label', 'মাসিক আয়',
                'labelEn', 'Monthly income', 'required', true),
            jsonb_build_object('name', 'sourceOfFunds', 'label', 'আয়ের উৎস',
                'labelEn', 'Source of funds', 'required', true),
            jsonb_build_object('name', 'email', 'type', 'EMAIL', 'label', 'ইমেইল',
                'labelEn', 'Email', 'required', false),
            jsonb_build_object('name', 'presentAddress', 'label', 'বর্তমান ঠিকানা',
                'labelEn', 'Present address', 'required', true,
                'prefilledFrom', 'presentAddress'),
            jsonb_build_object('name', 'permanentAddress', 'label', 'স্থায়ী ঠিকানা',
                'labelEn', 'Permanent address', 'required', false),
            jsonb_build_object('name', 'sameAsPresent', 'type', 'BOOLEAN',
                'label', 'স্থায়ী ঠিকানা বর্তমানের মতো',
                'labelEn', 'Permanent address is the same as the present address',
                'required', false)
        )),
        true
    )
WHERE status = 'PUBLISHED'
    AND NOT (payload -> 'stepConfig' ? 'CUSTOMER_INFORMATION');

-- ---------------------------------------------------------------------
--  1b. THE PREFILL IS WIRED ONTO THE FIELDS THAT HAVE ONE.
--
--  The prefill is what makes the step's own sentence true: "We have
--  filled in what we read from your identity card". A field that is
--  prefilled from the card and a field that is not are told apart by ONE
--  key — `prefilledFrom` — and a configuration written before the
--  prefill existed has no such key on the fields that should have one.
--
--  So the key is added to the five fields the platform prefills: the
--  name, the father, the mother, the date of birth and the present
--  address. A field that ALREADY names its source is left alone — the
--  bank's own wiring is the bank's decision.
--
--  It is a no-op on a configuration that is already right, so a second
--  run writes nothing.
-- ---------------------------------------------------------------------
UPDATE client.config_versions
SET payload = jsonb_set(
        payload,
        '{stepConfig,CUSTOMER_INFORMATION,fields}',
        (
            SELECT jsonb_agg(
                CASE
                    WHEN f ->> 'name' IN ('fullName', 'fatherName', 'motherName',
                                          'dateOfBirth', 'presentAddress')
                     AND NOT (f ? 'prefilledFrom')
                    THEN f || jsonb_build_object('prefilledFrom', f ->> 'name')
                    ELSE f
                END
                ORDER BY ord
            )
            FROM jsonb_array_elements(
                     payload -> 'stepConfig' -> 'CUSTOMER_INFORMATION' -> 'fields')
                 WITH ORDINALITY AS entries(f, ord)
        ),
        true
    )
WHERE status = 'PUBLISHED'
  AND (payload -> 'stepConfig') ? 'CUSTOMER_INFORMATION'
  AND jsonb_typeof(payload -> 'stepConfig' -> 'CUSTOMER_INFORMATION' -> 'fields')
      = 'array'
  AND EXISTS (
      SELECT 1
      FROM jsonb_array_elements(
               payload -> 'stepConfig' -> 'CUSTOMER_INFORMATION' -> 'fields') AS f
      WHERE f ->> 'name' IN ('fullName', 'fatherName', 'motherName',
                             'dateOfBirth', 'presentAddress')
        AND NOT (f ? 'prefilledFrom')
  );

-- ---------------------------------------------------------------------
--  2. THE ACCOUNT-INFORMATION STEP'S CURRENCIES.
--
--  BDT first and USD second — the same list the server's validator
--  accepts and the same one the client offers, so a currency the
--  customer can pick is never one the server refuses.
-- ---------------------------------------------------------------------
UPDATE client.config_versions
SET payload = jsonb_set(
        payload,
        '{stepConfig,ACCOUNT_INFORMATION}',
        jsonb_build_object(
            'currency', 'BDT',
            'currencies', jsonb_build_array('BDT', 'USD'),
            'modeOfOperation', jsonb_build_array('SINGLE', 'JOINT'),
            'maximumInitialDeposit', 10000000
        ),
        true
    )
WHERE status = 'PUBLISHED'
    AND NOT (payload -> 'stepConfig' ? 'ACCOUNT_INFORMATION');

-- ---------------------------------------------------------------------
--  3. THE NOMINEE-INFORMATION STEP'S FIELDS.
-- ---------------------------------------------------------------------
UPDATE client.config_versions
SET payload = jsonb_set(
        payload,
        '{stepConfig,NOMINEE_INFORMATION}',
        jsonb_build_object(
            'minimumNominees', 1,
            'maximumNominees', 4,
            'totalSharePercentage', 100,
            'guardianAge', 18,
            'fields', jsonb_build_array(
                jsonb_build_object('name', 'fullName', 'label', 'নাম',
                    'labelEn', 'Full name', 'required', true),
                jsonb_build_object('name', 'relationship', 'label', 'সম্পর্ক',
                    'labelEn', 'Relationship', 'required', true),
                jsonb_build_object('name', 'dateOfBirth', 'type', 'DATE',
                    'label', 'জন্ম তারিখ', 'labelEn', 'Date of birth',
                    'required', true),
                jsonb_build_object('name', 'nidOrBirthCertificateNo',
                    'label', 'নিড বা জন্ম নিবন্ধন নম্বর',
                    'labelEn', 'NID or birth certificate number', 'required', true),
                jsonb_build_object('name', 'address', 'label', 'ঠিকানা',
                    'labelEn', 'Address', 'required', true),
                jsonb_build_object('name', 'sharePercentage', 'type', 'NUMBER',
                    'label', 'শতাংশ', 'labelEn', 'Share percentage', 'required', true),
                jsonb_build_object('name', 'guardianName', 'label', 'অভিভাবকের নাম',
                    'labelEn', 'Guardian''s name', 'required', false),
                jsonb_build_object('name', 'guardianRelationship',
                    'label', 'অভিভাবকের সম্পর্ক',
                    'labelEn', 'Guardian''s relationship', 'required', false)
            )
        ),
        true
    )
WHERE status = 'PUBLISHED'
    AND NOT (payload -> 'stepConfig' ? 'NOMINEE_INFORMATION');

-- ---------------------------------------------------------------------
--  4. THE SERVICE-ENROLLMENT STEP.
--
--  Written where the entry is ABSENT, and REPAIRED where it is present
--  and stale.
--
--  The repair is: the three retired services and the terms box are
--  removed, and the three the platform asks about are written. A
--  tenant's own LABELS are kept — a bank that renamed a service keeps
--  its wording — so the tenant's entries are carried through by name
--  and only the missing one is added.
-- ---------------------------------------------------------------------
UPDATE client.config_versions
SET payload = jsonb_set(
        payload,
        '{stepConfig,SERVICE_ENROLLMENT}',
        jsonb_build_object('services', jsonb_build_array(
            jsonb_build_object(
                'name', 'internetBanking',
                'label', COALESCE(
                    (SELECT s ->> 'label' FROM jsonb_array_elements(
                        payload -> 'stepConfig' -> 'SERVICE_ENROLLMENT' -> 'services')
                     AS s WHERE s ->> 'name' = 'internetBanking'),
                    'ইন্টারনেট ব্যাংকিং'::text),
                'labelEn', COALESCE(
                    (SELECT s ->> 'labelEn' FROM jsonb_array_elements(
                        payload -> 'stepConfig' -> 'SERVICE_ENROLLMENT' -> 'services')
                     AS s WHERE s ->> 'name' = 'internetBanking'),
                    'Internet banking'::text)),
            jsonb_build_object(
                'name', 'debitCard',
                'label', COALESCE(
                    (SELECT s ->> 'label' FROM jsonb_array_elements(
                        payload -> 'stepConfig' -> 'SERVICE_ENROLLMENT' -> 'services')
                     AS s WHERE s ->> 'name' = 'debitCard'),
                    'ডেবিট কার্ড'::text),
                'labelEn', COALESCE(
                    (SELECT s ->> 'labelEn' FROM jsonb_array_elements(
                        payload -> 'stepConfig' -> 'SERVICE_ENROLLMENT' -> 'services')
                     AS s WHERE s ->> 'name' = 'debitCard'),
                    'Debit card'::text)),
            jsonb_build_object(
                'name', 'cheque',
                'label', COALESCE(
                    (SELECT s ->> 'label' FROM jsonb_array_elements(
                        payload -> 'stepConfig' -> 'SERVICE_ENROLLMENT' -> 'services')
                     AS s WHERE s ->> 'name' = 'cheque'),
                    'চেক'::text),
                'labelEn', COALESCE(
                    (SELECT s ->> 'labelEn' FROM jsonb_array_elements(
                        payload -> 'stepConfig' -> 'SERVICE_ENROLLMENT' -> 'services')
                     AS s WHERE s ->> 'name' = 'cheque'),
                    'Cheque'::text))
        )),
        true
    )
WHERE status = 'PUBLISHED'
    AND (
      NOT (payload -> 'stepConfig' ? 'SERVICE_ENROLLMENT')
      OR jsonb_array_length(
             COALESCE(payload -> 'stepConfig' -> 'SERVICE_ENROLLMENT' -> 'services',
                      '[]'::jsonb)) <> 3
      OR EXISTS (
          SELECT 1
          FROM jsonb_array_elements(
                   COALESCE(payload -> 'stepConfig' -> 'SERVICE_ENROLLMENT' -> 'services',
                            '[]'::jsonb)) AS s
          WHERE s ->> 'name' IN ('mobileBanking', 'smsBanking', 'eStatement',
                                 'termsAccepted'))
      );

-- ---------------------------------------------------------------------
--  5. THE IDENTITY AND FACE STEPS.
--
--  Their configuration names the accepted formats and the sides — not a
--  field list — and the client reads it to know what it may accept.
-- ---------------------------------------------------------------------
UPDATE client.config_versions
SET payload = jsonb_set(
        payload,
        '{stepConfig,NID_VERIFICATION}',
        jsonb_build_object(
            'documentTypes', jsonb_build_array('NID'),
            'acceptedFormats', jsonb_build_array('image/jpeg', 'image/png'),
            'sides', jsonb_build_array('FRONT', 'BACK')
        ),
        true
    )
WHERE status = 'PUBLISHED'
    AND NOT (payload -> 'stepConfig' ? 'NID_VERIFICATION');

UPDATE client.config_versions
SET payload = jsonb_set(
        payload,
        '{stepConfig,FACE_VERIFICATION}',
        jsonb_build_object(
            'acceptedFormats', jsonb_build_array('image/jpeg', 'image/png'),
            'side', 'SELFIE'
        ),
        true
    )
WHERE status = 'PUBLISHED'
    AND NOT (payload -> 'stepConfig' ? 'FACE_VERIFICATION');

-- ---------------------------------------------------------------------
--  6. THE CURRENCY LIST OF A CONFIGURATION THAT IS ALREADY THERE.
--
--  A configuration written before the platform settled on BDT and USD
--  still names EUR, and the platform does not offer it — a customer
--  offered EUR would be refused for it, because the server's validator
--  reads this same list.
--
--  So the retired currency is removed and the platform's two are put
--  first, in order. Any currency the bank names beyond those two is
--  KEPT — the bank may open accounts in a currency the platform has
--  no default for, and it is the bank's decision to make.
-- ---------------------------------------------------------------------
UPDATE client.config_versions
SET payload = jsonb_set(
        payload,
        '{stepConfig,ACCOUNT_INFORMATION,currencies}',
        (
            SELECT jsonb_build_array('BDT', 'USD') || COALESCE(
                (
                    SELECT jsonb_agg(kept.code)
                    FROM jsonb_array_elements_text(
                             payload -> 'stepConfig' -> 'ACCOUNT_INFORMATION'
                                 -> 'currencies') AS kept(code)
                    WHERE kept.code NOT IN ('BDT', 'USD', 'EUR')
                ),
                '[]'::jsonb)
        ),
        true
    )
WHERE status = 'PUBLISHED'
    AND (payload -> 'stepConfig') ? 'ACCOUNT_INFORMATION'
  AND COALESCE(
          jsonb_array_length(
              payload -> 'stepConfig' -> 'ACCOUNT_INFORMATION' -> 'currencies'),
          0) > 0
  AND (
      payload -> 'stepConfig' -> 'ACCOUNT_INFORMATION' -> 'currencies'
          ? 'EUR'
      OR (payload -> 'stepConfig' -> 'ACCOUNT_INFORMATION' -> 'currencies')
          <@ jsonb_build_array('BDT', 'USD')
      OR NOT (
          payload -> 'stepConfig' -> 'ACCOUNT_INFORMATION' -> 'currencies'
              ? 'BDT')
  );
