-- =====================================================================
--  db/migration/client/V6__create_client_compliance_policies.sql
--
--  THE FLOORS. What this tenant may NOT go below.
--
--  -------------------------------------------------------------------
--  WHY THESE ARE ALL DEFAULTS AND NOT NULL
--
--  Every column here is a FLOOR — a minimum the tenant may not go
--  below — and every one of them defaults to the RESTRICTIVE value:
--
--    screening_mandatory          default true
--    screening_on_risk_only       default false
--    consent_required             default true
--    phone_otp_required           default true
--    four_eyes_required           default true
--    notify_bank_on_decision      default true
--    notify_customer_on_decision  default true
--
--  The reason is that a tenant record is created ONCE, by onboarding,
--  and the policy row may never be written at all. A tenant with no
--  policy row must behave like a tenant with the strictest policy —
--  not like a tenant with the laxest.
--
--  The alternative is a nullable column per policy, and then every read
--  has to distinguish "the tenant set this to false" from "the tenant
--  never said", which are different answers to a compliance question.
--  One table with a NOT NULL DEFAULT gives one answer.
--
--  -------------------------------------------------------------------
--  WHY screening_mandatory AND screening_on_risk_only BOTH EXIST
--
--  They look contradictory and they are not. `screening_mandatory`
--  means a screening check is part of this tenant's flow at all.
--  `screening_on_risk_only` means it is applied ONLY when the risk
--  assessment says it is needed, rather than to every applicant.
--
--  So the meaningful combinations are:
--
--    mandatory=true,  on_risk_only=false  -> screen everyone
--    mandatory=true,  on_risk_only=true   -> screen only the risky ones
--    mandatory=false, on_risk_only=true   -> INCONSISTENT
--
--  The third is refused by the CHECK constraint below, because a
--  screening that is only performed on high-risk applicants is not
--  screening at all — it is a screening with a hole in it, and the
--  combination reads as "we screen people when we feel like it".
--
--  -------------------------------------------------------------------
--  WHY notify_customer_on_decision IS HERE AND NOT IN
--  notification_preferences
--
--  Because it answers a different question, and the two questions have
--  to be kept apart (decision D24).
--
--  `notify_customer_on_decision` answers: **DO WE notify the customer
--  at all?** It is a switch the bank's COMPLIANCE function sets — a
--  bank that has taken over its own customer messaging turns this off
--  and the platform goes silent to the end user.
--
--  `decision_email_enabled` and `decision_sms_enabled`, in
--  notification_preferences, answer: **WHICH CHANNELS do we use, if we
--  are notifying?** They are channel selectors, not switches.
--
--  Effective customer delivery =
--
--    notify_customer_on_decision AND (decision_email_enabled OR decision_sms_enabled)
--
--  Putting the "do we notify" switch in the preferences table would let
--  the two tables disagree, and a disagreement means we notify a
--  customer the bank asked us not to notify. There is ONE switch, and
--  it is in the compliance table, because that is where compliance
--  settings live.
--
--  -------------------------------------------------------------------
--  WHY notify_bank_on_decision IS SEPARATE AND CANNOT BE COUPLED
--
--  Turning off customer notification must not silence the bank. The
--  bank's WEBHOOK is how the bank learns to send its own message —
--  coupling the two would break the bank's integration the moment it
--  takes over customer messaging (decision D25).
--
--  -------------------------------------------------------------------
--  WHY THE RETENTION DAYS DEFAULT TO FIVE YEARS
--
--  1825 days is five years including leap days, which is the
--  regulatory floor for KYC records in most of the jurisdictions this
--  platform serves. The defaults are the FLOOR, so a tenant that
--  writes no policy row keeps records for the full period.
--
--  There is no CHECK constraint preventing a shorter retention,
--  because the floor is a per-jurisdiction legal matter that the
--  tenant's compliance function sets and the platform does not
--  second-guess. What the platform does is refuse to go BELOW its own
--  default by accident — a column that silently defaults to a
--  shorter period would be the failure.
-- =====================================================================

CREATE TABLE client.client_compliance_policies (
    -- The tenant these policies belong to, and the primary key.
    --
    -- One row per client, structurally — see V3's header on why the
    -- primary key is the tenant's own id.
    client_id uuid PRIMARY KEY REFERENCES client.clients (id) ON DELETE CASCADE,

    -- Whether a screening check is part of this tenant's flow.
    screening_mandatory boolean NOT NULL DEFAULT true,

    -- Whether screening is applied only when the risk assessment
    -- demands it.
    --
    -- The CHECK below refuses this being true while screening_mandatory
    -- is false — see the header.
    screening_on_risk_only boolean NOT NULL DEFAULT false,

    -- How long the tenant keeps customer documents, in days.
    document_retention_days int NOT NULL DEFAULT 1825,

    -- How long the tenant keeps audit records, in days.
    audit_retention_days int NOT NULL DEFAULT 1825,

    -- Whether the customer must give explicit consent.
    consent_required boolean NOT NULL DEFAULT true,

    -- Whether a phone OTP is required.
    phone_otp_required boolean NOT NULL DEFAULT true,

    -- Whether a case must be approved by someone other than the person
    -- who submitted it.
    --
    -- The FOUR-EYES rule (task 4.14 enforces it). True by default,
    -- because a control that is off unless someone remembers to turn it
    -- on is not a control.
    four_eyes_required boolean NOT NULL DEFAULT true,

    -- Whether the BANK is told when a decision is made.
    --
    -- Independent of notify_customer_on_decision — see the header and
    -- decision D25.
    notify_bank_on_decision boolean NOT NULL DEFAULT true,

    -- Whether the CUSTOMER is told when a decision is made.
    --
    -- The single switch for "do we contact the customer at all". See
    -- the header and decision D24.
    notify_customer_on_decision boolean NOT NULL DEFAULT true,

    updated_at timestamptz NOT NULL DEFAULT now(),

    -- The consistency rule, enforced by the database.
    --
    -- A screening that only happens on high-risk applicants is not
    -- screening. Making the pair consistent here means the
    -- impossible combination cannot be stored at all, rather than
    -- being storable and then meaning nothing.
    CONSTRAINT screening_mandatory_when_risk_only
        CHECK (NOT (screening_on_risk_only AND NOT screening_mandatory))
);

ALTER TABLE client.client_compliance_policies ENABLE ROW LEVEL SECURITY;
ALTER TABLE client.client_compliance_policies FORCE ROW LEVEL SECURITY;

-- ONE policy, with BOTH clauses. See V3's header for why both are
-- written out rather than relying on the fallback.
CREATE POLICY tenant_isolation ON client.client_compliance_policies
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
    WITH CHECK (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- The API's own role for this schema.
GRANT USAGE ON SCHEMA client TO ekyc_client_app;
GRANT SELECT, INSERT, UPDATE ON client.client_compliance_policies TO ekyc_client_app;
