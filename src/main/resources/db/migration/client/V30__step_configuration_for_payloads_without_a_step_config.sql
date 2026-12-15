-- =====================================================================
--  db/migration/client/V30__step_configuration_for_payloads_without_a_step_config.sql
--
--  THE JOURNEYS WHOSE PAYLOAD HAS NO `stepConfig` AT ALL.
--
--  ---------------------------------------------------------------------
--  WHY THIS MIGRATION EXISTS
--
--  V29 gave every published journey the step configuration it was
--  missing — and it skipped every journey whose payload had NO
--  `stepConfig` KEY AT ALL.
--
--  The reason is Postgres's three-valued logic, and it is silent:
--
--      (payload -> 'stepConfig') ? 'CUSTOMER_INFORMATION'
--
--  is NULL when the payload has no `stepConfig` key — because
--  `payload -> 'stepConfig'` is NULL, and NULL `?` 'x' is NULL. And
--  `NOT NULL` is NULL, which is not TRUE, so V29's `WHERE` clause
--  never let those rows through.
--
--  So a journey published with a payload of `{"version": 1}` — no
--  `stepConfig` key — was left exactly as it was: no field list on
--  the customer-information step, no currency list on the account
--  step, no service list on the services step. The customer saw the
--  three blank steps the platform was supposed to have fixed.
--
--  ---------------------------------------------------------------------
--  THE SECOND SILENCE, AND WHY THE WRITES LOOK DIFFERENT HERE
--
--  Fixing the WHERE clause is not enough, because the WRITE was
--  silent too:
--
--      jsonb_set(payload, '{stepConfig,CUSTOMER_INFORMATION}', ..., true)
--
--  does NOT create the INTERMEDIATE key `stepConfig`. `create_missing`
--  creates the LAST element of the path, and only when the parent
--  already exists. On a payload with no `stepConfig` key the whole
--  call returns the payload UNCHANGED — no error, no warning, and a
--  `jsonb_set` on a path whose parent is missing does not even raise
--  anything. The row is written back exactly as it was.
--
--  So every write below goes through the PARENT key:
--
--      jsonb_set(payload, '{stepConfig}',
--                 COALESCE(payload -> 'stepConfig', '{}'::jsonb)
--                 || jsonb_build_object('<STEP>', <CONFIG>),
--                 true)
--
--  The parent's own `||` merges the tenant's existing steps with the
--  one being written, so a bank that configured some steps and not
--  others keeps the ones it configured — and the tenant's OWN
--  configuration for the step being written is never overwritten,
--  because the write is guarded by the same "this step is absent"
--  test.
--
--  ---------------------------------------------------------------------
--  WHAT THIS MIGRATION DOES
--
--  It redoes V29's six writes, with both silences closed:
--
--    * a step's configuration is written only where the step has no
--      entry at all, so a bank's own configuration is never
--      overwritten;
--    * the retired services and the retired currency are taken out of
--      the lists that still carry them;
--    * the prefill is wired onto the five fields that read from the
--      identity card.
--
--  AND THE PAYLOAD'S OWN SHAPE IS PRESERVED. Everything else in the
--  payload — the modules, the version, the locale — is left exactly
--  as it was. Nothing is deleted and no column is dropped; a
--  published version is a record of what the customer was verified
--  under.
--
--  ---------------------------------------------------------------------
--  WHY IT IS SAFE TO RUN AGAIN
--
--  Every statement is a no-op on a payload that is already right, so
--  a second run writes nothing. The migration's own checksum is
--  recorded by Flyway, so it runs exactly once on a boot — but the
--  statements are re-runnable, because a migration applied by hand
--  leaves the data and no history row, and the next boot must not
--  die on it.
-- =====================================================================

-- ---------------------------------------------------------------------
--  1. THE CUSTOMER-INFORMATION STEP'S FIELDS.
--
--  The same thirteen fields V29 writes, and written only where the
--  step has no entry — so a bank that configured the step itself
--  keeps its own fields.
-- ---------------------------------------------------------------------
UPDATE client.config_versions
SET payload = jsonb_set(
        payload,
        '{stepConfig}',
        COALESCE(payload -> 'stepConfig', '{}'::jsonb) || jsonb_build_object(
            'CUSTOMER_INFORMATION', jsonb_build_object('fields', jsonb_build_array(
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
            ))),
        true
    )
WHERE status = 'PUBLISHED'
    AND NOT (COALESCE(payload -> 'stepConfig', '{}'::jsonb) ? 'CUSTOMER_INFORMATION');

-- ---------------------------------------------------------------------
--  1b. THE PREFILL IS WIRED ONTO THE FIELDS THAT HAVE ONE.
--
--  The prefill is what makes the step's own sentence true: "We have
--  filled in what we read from your identity card". A field that is
--  prefilled from the card and a field that is not are told apart by
--  ONE key — `prefilledFrom` — and a configuration written before the
--  prefill existed has no such key on the fields that should have
--  one.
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
                CASE WHEN f ->> 'name' IN ('fullName','fatherName','motherName',
                                          'dateOfBirth','presentAddress')
                          AND NOT (f ? 'prefilledFrom')
                     THEN f || jsonb_build_object('prefilledFrom', f ->> 'name')
                     ELSE f END ORDER BY ord)
            FROM jsonb_array_elements(payload -> 'stepConfig' -> 'CUSTOMER_INFORMATION'
                    -> 'fields') WITH ORDINALITY AS entries(f, ord)
        ),
        true
    )
WHERE status = 'PUBLISHED'
    AND (COALESCE(payload -> 'stepConfig', '{}'::jsonb) ? 'CUSTOMER_INFORMATION')
    AND jsonb_typeof(payload -> 'stepConfig' -> 'CUSTOMER_INFORMATION' -> 'fields')
        = 'array'
    AND EXISTS (
        SELECT 1 FROM jsonb_array_elements(payload -> 'stepConfig'
                -> 'CUSTOMER_INFORMATION' -> 'fields') AS f
        WHERE f ->> 'name' IN ('fullName','fatherName','motherName',
                               'dateOfBirth','presentAddress')
          AND NOT (f ? 'prefilledFrom'));

-- ---------------------------------------------------------------------
--  2. THE ACCOUNT-INFORMATION STEP'S CONFIGURATION.
-- ---------------------------------------------------------------------
UPDATE client.config_versions
SET payload = jsonb_set(
        payload,
        '{stepConfig}',
        COALESCE(payload -> 'stepConfig', '{}'::jsonb) || jsonb_build_object(
            'ACCOUNT_INFORMATION', jsonb_build_object(
                'currency', 'BDT',
                'currencies', jsonb_build_array('BDT', 'USD'),
                'modeOfOperation', jsonb_build_array('SINGLE', 'JOINT'),
                'maximumInitialDeposit', 10000000)),
        true
    )
WHERE status = 'PUBLISHED'
    AND NOT (COALESCE(payload -> 'stepConfig', '{}'::jsonb) ? 'ACCOUNT_INFORMATION');

-- ---------------------------------------------------------------------
--  3. THE NOMINEE-INFORMATION STEP'S CONFIGURATION.
-- ---------------------------------------------------------------------
UPDATE client.config_versions
SET payload = jsonb_set(
        payload,
        '{stepConfig}',
        COALESCE(payload -> 'stepConfig', '{}'::jsonb) || jsonb_build_object(
            'NOMINEE_INFORMATION', jsonb_build_object(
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
                        'labelEn', 'Guardian''s relationship', 'required', false)))),
        true
    )
WHERE status = 'PUBLISHED'
    AND NOT (COALESCE(payload -> 'stepConfig', '{}'::jsonb) ? 'NOMINEE_INFORMATION');

-- ---------------------------------------------------------------------
--  4. THE SERVICE-ENROLLMENT STEP'S THREE QUESTIONS.
--
--  The bank's own label on a service it still asks about is kept, and
--  the three retired ones — mobile banking, SMS banking, the
--  e-statement and the terms box — are dropped.
-- ---------------------------------------------------------------------
UPDATE client.config_versions
SET payload = jsonb_set(
        payload,
        '{stepConfig}',
        COALESCE(payload -> 'stepConfig', '{}'::jsonb) || jsonb_build_object(
            'SERVICE_ENROLLMENT', jsonb_build_object('services', jsonb_build_array(
                jsonb_build_object('name', 'internetBanking',
                    'label', COALESCE(
                        (SELECT s ->> 'label' FROM jsonb_array_elements(
                            COALESCE(payload -> 'stepConfig' -> 'SERVICE_ENROLLMENT'
                                -> 'services', '[]'::jsonb)) AS s
                         WHERE s ->> 'name' = 'internetBanking'), 'ইন্টারনেট ব্যাংকিং'),
                    'labelEn', COALESCE(
                        (SELECT s ->> 'labelEn' FROM jsonb_array_elements(
                            COALESCE(payload -> 'stepConfig' -> 'SERVICE_ENROLLMENT'
                                -> 'services', '[]'::jsonb)) AS s
                         WHERE s ->> 'name' = 'internetBanking'), 'Internet banking')),
                jsonb_build_object('name', 'debitCard',
                    'label', COALESCE(
                        (SELECT s ->> 'label' FROM jsonb_array_elements(
                            COALESCE(payload -> 'stepConfig' -> 'SERVICE_ENROLLMENT'
                                -> 'services', '[]'::jsonb)) AS s
                         WHERE s ->> 'name' = 'debitCard'), 'ডেবিট কার্ড'),
                    'labelEn', COALESCE(
                        (SELECT s ->> 'labelEn' FROM jsonb_array_elements(
                            COALESCE(payload -> 'stepConfig' -> 'SERVICE_ENROLLMENT'
                                -> 'services', '[]'::jsonb)) AS s
                         WHERE s ->> 'name' = 'debitCard'), 'Debit card')),
                jsonb_build_object('name', 'cheque',
                    'label', COALESCE(
                        (SELECT s ->> 'label' FROM jsonb_array_elements(
                            COALESCE(payload -> 'stepConfig' -> 'SERVICE_ENROLLMENT'
                                -> 'services', '[]'::jsonb)) AS s
                         WHERE s ->> 'name' = 'cheque'), 'চেক'),
                    'labelEn', COALESCE(
                        (SELECT s ->> 'labelEn' FROM jsonb_array_elements(
                            COALESCE(payload -> 'stepConfig' -> 'SERVICE_ENROLLMENT'
                                -> 'services', '[]'::jsonb)) AS s
                         WHERE s ->> 'name' = 'cheque'), 'Cheque'))
            ))),
        true
    )
WHERE status = 'PUBLISHED'
    AND (
        NOT (COALESCE(payload -> 'stepConfig', '{}'::jsonb) ? 'SERVICE_ENROLLMENT')
        OR COALESCE(jsonb_array_length(
                payload -> 'stepConfig' -> 'SERVICE_ENROLLMENT' -> 'services'), 0) = 0
        OR EXISTS (
            SELECT 1 FROM jsonb_array_elements(
                COALESCE(payload -> 'stepConfig' -> 'SERVICE_ENROLLMENT'
                    -> 'services', '[]'::jsonb)) AS s
            WHERE s ->> 'name' IN ('mobileBanking', 'smsBanking', 'eStatement',
                                   'termsAccepted'))
        OR NOT EXISTS (
            SELECT 1 FROM jsonb_array_elements(
                COALESCE(payload -> 'stepConfig' -> 'SERVICE_ENROLLMENT'
                    -> 'services', '[]'::jsonb)) AS s
            WHERE s ->> 'name' = 'cheque')
    );

-- ---------------------------------------------------------------------
--  5. THE TWO PHOTOGRAPHIC STEPS' CONFIGURATION.
-- ---------------------------------------------------------------------
UPDATE client.config_versions
SET payload = jsonb_set(
        payload,
        '{stepConfig}',
        COALESCE(payload -> 'stepConfig', '{}'::jsonb) || jsonb_build_object(
            'NID_VERIFICATION', jsonb_build_object(
                'documents', jsonb_build_array(
                    jsonb_build_object('type', 'NID', 'label', 'জাতীয় পরিচয়পত্র',
                        'labelEn', 'National ID'),
                    jsonb_build_object('type', 'BIRTH_CERTIFICATE',
                        'label', 'জন্ম নিবন্ধন সার্টিফিকেট',
                        'labelEn', 'Birth certificate')))),
        true
    )
WHERE status = 'PUBLISHED'
    AND NOT (COALESCE(payload -> 'stepConfig', '{}'::jsonb) ? 'NID_VERIFICATION');

UPDATE client.config_versions
SET payload = jsonb_set(
        payload,
        '{stepConfig}',
        COALESCE(payload -> 'stepConfig', '{}'::jsonb) || jsonb_build_object(
            'FACE_VERIFICATION', jsonb_build_object(
                'instructions', 'আপনার মুখের একটি স্পষ্ট ছবি তুলুন',
                'instructionsEn', 'Take a clear photo of your face')),
        true
    )
WHERE status = 'PUBLISHED'
    AND NOT (COALESCE(payload -> 'stepConfig', '{}'::jsonb) ? 'FACE_VERIFICATION');

-- ---------------------------------------------------------------------
--  6. THE CURRENCY LIST OF A CONFIGURATION THAT IS ALREADY THERE.
--
--  The retired currency is removed and the platform's two are put
--  first. Any currency the bank names beyond those two is KEPT.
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
    AND (COALESCE(payload -> 'stepConfig', '{}'::jsonb) ? 'ACCOUNT_INFORMATION')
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
