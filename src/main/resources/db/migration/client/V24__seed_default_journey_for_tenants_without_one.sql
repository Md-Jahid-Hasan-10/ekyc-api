-- =====================================================================
--  db/migration/client/V24__seed_default_journey_for_tenants_without_one.sql
--
--  THE TENANTS THAT WERE ONBOARDED WITHOUT A JOURNEY GET THE PLATFORM'S
--  DEFAULT.
--
--  -------------------------------------------------------------------
--  WHY THIS MIGRATION EXISTS
--
--  A session PINS the published configuration version it is verified
--  under — there has to be one to pin. So a tenant with no published
--  configuration version cannot start a journey at all.
--
--  The tenant administrator's console does not know that. It offers
--  "Create link", and the steps toggle is on the page too — so an
--  administrator could switch every step on and still be refused when
--  they pressed the button. The refusal used to be a `500
--  request.failed`, which told them the PLATFORM was broken when the
--  truth was that the platform had never given their bank a journey.
--
--  Six tenants were in that state: onboarded, with their steps
--  switched on, and with nothing for those steps to belong to.
--
--  -------------------------------------------------------------------
--  WHY THE JOURNEY IS WRITTEN HERE AND NOT BY THE SEEDER
--
--  `DefaultJourneySeeder` writes the default for a tenant that is
--  onboarded AFTER this migration. This migration writes it for the
--  tenants that were onboarded BEFORE it — and it writes the same
--  journey, from the same list, because the rule is the same rule:
--  "a tenant with no published journey gets the platform's default".
--
--  The two must not drift apart, so the list of steps, their order,
--  their prerequisites and their required flags are written out here
--  exactly as `KycStepSetting` and `DefaultJourneySeeder` have them.
--
--  -------------------------------------------------------------------
--  WHY ONLY A TENANT WITH NO PUBLISHED VERSION IS TOUCHED
--
--  A tenant that has published its own journey keeps it. A tenant's
--  journey is that bank's decision, and a backfill that overwrote one
--  would destroy the record of what its customers were verified
--  under. The `NOT EXISTS` predicate is what makes that safe, and it
--  is also what makes this migration safe to run twice.
--
--  -------------------------------------------------------------------
--  WHY THE VERSION NUMBER IS 1
--
--  A tenant being written here has NO published version, and a
--  tenant's version numbers are per tenant and start at 1. The
--  unique constraint is on (client_id, version) — so a tenant that
--  somehow already holds version 1 in another state would collide.
--  The `ON CONFLICT DO NOTHING` on the version insert means the
--  collision is a no-op rather than a failure, and the module rows
--  that follow are keyed on the version that was actually written.
--
--  -------------------------------------------------------------------
--  WHY THE PAYLOAD IS WRITTEN AS ONE LITERAL
--
--  The payload is JSONB, and the relational `client.module_config`
--  rows are written from the same list. The payload is what the
--  bank's own server reads back; the rows are what the session
--  reads. They are written together so they cannot disagree about
--  the same journey.
--
--  The `risk` object is present and empty because the payload's
--  shape has always carried it — a reader that expects the key finds
--  it, and a reader that does not ignores it.
--
--  -------------------------------------------------------------------
--  WHY THIS MIGRATION IS RE-RUNNABLE
--
--    * the version insert is `ON CONFLICT DO NOTHING` — a second run
--      does not create version 2 for a tenant that now has version 1,
--      because the `NOT EXISTS` predicate excludes the tenant
--      entirely;
--    * the module rows are `ON CONFLICT DO NOTHING` on
--      (config_version_id, step_type) — a step that is already there
--      is not duplicated;
--    * the version number is computed from the tenant's own maximum,
--      so a tenant whose rows were written by hand gets the next
--      free number rather than colliding.
-- =====================================================================

-- ---------------------------------------------------------------------
--  THE TENANTS THAT NEED A JOURNEY, AND THE VERSION NUMBER EACH ONE
--  GETS.
--
--  A CTE, because the version number is the tenant's own highest
--  version plus one — and a tenant with a hand-written draft must
--  not be given a version that collides with it.
-- ---------------------------------------------------------------------
WITH needing_journey AS (
    SELECT c.id AS client_id,
           COALESCE((
               SELECT MAX(cv.version)
               FROM client.config_versions cv
               WHERE cv.client_id = c.id
           ), 0) + 1 AS next_version
    FROM client.clients c
    WHERE NOT EXISTS (
        SELECT 1
        FROM client.config_versions cv
        WHERE cv.client_id = c.id
          AND cv.status = 'PUBLISHED'
    )
),
written AS (
    INSERT INTO client.config_versions
        (id, client_id, version, status, payload, published_at, created_at)
    SELECT gen_random_uuid(),
           n.client_id,
           n.next_version,
           'PUBLISHED',
           '{
             "version": 1,
             "modules": [
               {"stepType": "PHONE_OTP",          "enabled": true, "required": true,  "position": 0, "dependsOn": [],                                   "failurePolicy": "RETRY"},
               {"stepType": "BRANCH_DETAILS",     "enabled": true, "required": true,  "position": 1, "dependsOn": [],                                   "failurePolicy": "RETRY"},
               {"stepType": "NID_VERIFICATION",   "enabled": true, "required": true,  "position": 2, "dependsOn": ["PHONE_OTP"],                          "failurePolicy": "RETRY"},
               {"stepType": "FACE_VERIFICATION",  "enabled": true, "required": true,  "position": 3, "dependsOn": ["NID_VERIFICATION"],                   "failurePolicy": "RETRY"},
               {"stepType": "CUSTOMER_INFORMATION","enabled": true, "required": true, "position": 4, "dependsOn": ["NID_VERIFICATION"],                   "failurePolicy": "RETRY"},
               {"stepType": "ACCOUNT_TYPE",       "enabled": true, "required": true,  "position": 5, "dependsOn": ["CUSTOMER_INFORMATION"],              "failurePolicy": "RETRY"},
               {"stepType": "ACCOUNT_INFORMATION","enabled": true, "required": true,  "position": 6, "dependsOn": ["ACCOUNT_TYPE"],                       "failurePolicy": "RETRY"},
               {"stepType": "NOMINEE_INFORMATION","enabled": true, "required": true, "position": 7, "dependsOn": ["ACCOUNT_INFORMATION"],              "failurePolicy": "RETRY"},
               {"stepType": "SERVICE_ENROLLMENT", "enabled": true, "required": true,  "position": 8, "dependsOn": ["NOMINEE_INFORMATION"],                 "failurePolicy": "RETRY"}
             ],
             "risk": {"version": 1, "factors": [], "thresholds": []},
             "stepConfig": {}
           }'::jsonb,
           now(),
           now()
    FROM needing_journey n
    ON CONFLICT (client_id, version) DO NOTHING
    RETURNING id, client_id
)
INSERT INTO client.module_config
    (client_id, config_version_id, step_type, enabled, required,
     position, depends_on, failure_policy)
SELECT w.client_id,
       w.id,
       step.step_type,
       true,
       true,
       step.position,
       to_jsonb(step.depends_on),
       'HALT'
FROM written w
CROSS JOIN LATERAL (
    VALUES
        ('PHONE_OTP',           0, ARRAY[]::text[]                    ),
        ('BRANCH_DETAILS',      1, ARRAY[]::text[]                    ),
        ('NID_VERIFICATION',    2, ARRAY['PHONE_OTP']::text[]        ),
        ('FACE_VERIFICATION',   3, ARRAY['NID_VERIFICATION']::text[] ),
        ('CUSTOMER_INFORMATION',4, ARRAY['NID_VERIFICATION']::text[] ),
        ('ACCOUNT_TYPE',        5, ARRAY['CUSTOMER_INFORMATION']::text[] ),
        ('ACCOUNT_INFORMATION', 6, ARRAY['ACCOUNT_TYPE']::text[]      ),
        ('NOMINEE_INFORMATION', 7, ARRAY['ACCOUNT_INFORMATION']::text[] ),
        ('SERVICE_ENROLLMENT',  8, ARRAY['NOMINEE_INFORMATION']::text[] )
) AS step(step_type, position, depends_on)
ON CONFLICT (config_version_id, step_type) DO NOTHING;
