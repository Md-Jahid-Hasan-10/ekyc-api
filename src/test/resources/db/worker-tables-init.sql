-- ---------------------------------------------------------------------------
-- The WORKER's tables, in the API's integration-test fixture.
--
-- WHY THIS FILE EXISTS
--
-- The permanent-tenant-erasure function (client/V35) deletes rows from the
-- WORKER's schemas as well as the API's own. `audit.audit_events` is the one
-- that matters most: it is append-only by design and has NO foreign key to
-- `client.clients`, so nothing else would ever remove it — a deletion that
-- skipped it would leave the tenant's ENTIRE case trail behind.
--
-- The worker's tables are created by the WORKER's own Flyway instance, which
-- does not run in the API's test database. So this file stands in for them:
-- it creates the seventeen tenant-owned tables the erasure has to empty, with
-- the SAME columns, the same CHECK constraints, the same foreign keys, the
-- same indexes and the same row-level-security policies as the worker's own
-- migrations.
--
-- IT IS A COPY, AND THE COPY IS THE POINT
--
-- These statements were extracted from
-- `ekyc-worker/src/main/resources/db/migration/<schema>/V*.sql` — the tables,
-- the indexes, the RLS enablement, the policies and the webhook idempotency
-- constraint. The worker's GRANTs are NOT copied: they name roles
-- (`ekyc_document_service`, `ekyc_risk_service`, `ekyc_webhook_discovery` and
-- others) that the API's fixture does not create, and the API has no business
-- granting anything in the worker's schemas.
--
-- The erasure function is owned by `ek_admin` — the database's superuser — so
-- it deletes these rows through BYPASSRLS and the absence of any DELETE grant
-- to the app roles. That is exactly as it is in production: the deployed
-- database has these tables, created by the worker, and the API's function
-- erases them without the API ever having held a grant on them.
--
-- WHY THE ERASURE FUNCTION GUARDS THESE DELETES ANYWAY
--
-- `client/V35` erases the worker's tables through a `to_regclass`-guarded
-- dynamic DELETE rather than a static `DELETE FROM audit.audit_events`. A
-- static statement against a table that is not deployed raises 'relation does
-- not exist' and rolls the WHOLE erasure back — so an API deployed against a
-- database where the worker has not yet been deployed could not erase a bank
-- at all. The guard keeps the function working on a partially-deployed
-- database while still emptying every table that IS there.
--
-- WHEN THE WORKER'S SCHEMA CHANGES, THIS FILE MUST CHANGE WITH IT.
--
-- `TenantDeletionIT.theTableListIsStillTheOneTheDatabaseHas()` compares the
-- test's list of tenant-owned tables against the database's own answer, and
-- the no-orphans proof asserts that EVERY one of them is empty after the
-- erasure. A table added to the worker without being added here is caught by
-- that test rather than silently skipped.
-- ---------------------------------------------------------------------------

-- ===== from ekyc-worker/audit/V1__create_audit_events.sql =====
CREATE TABLE audit.audit_events (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    
    
    event_id uuid NOT NULL UNIQUE,

    client_id uuid NOT NULL,
    session_id uuid,
    application_id uuid,

    
    
    sequence_number bigint NOT NULL,

    event_type text NOT NULL,
    
    action text NOT NULL,
    resource_type text,
    resource_id text,

    actor_type text NOT NULL,
    actor_id text,

    payload jsonb NOT NULL,
    
    
    payload_hash text NOT NULL,

    occurred_at timestamptz NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT now(),

    correlation_id text,

    
    
    previous_hash text,
    event_hash text NOT NULL
);
CREATE UNIQUE INDEX idx_audit_chain ON audit.audit_events (client_id, sequence_number);
CREATE INDEX idx_audit_client_sequence ON audit.audit_events (client_id, sequence_number);
ALTER TABLE audit.audit_events ENABLE ROW LEVEL SECURITY;
ALTER TABLE audit.audit_events FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON audit.audit_events
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- ===== from ekyc-worker/audit/V2__create_audit_retention.sql =====
CREATE INDEX IF NOT EXISTS idx_audit_client_occurred_at
    ON audit.audit_events (client_id, occurred_at);

-- ===== from ekyc-worker/document/V1__create_documents.sql =====
CREATE TABLE document.documents (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    
    client_id uuid NOT NULL,

    
    
    session_id uuid,

    
    
    
    document_type text NOT NULL CHECK (document_type IN ('FRONT', 'BACK')),

    
    
    encrypted_content bytea NOT NULL,

    
    
    
    
    
    encryption_tag bytea NOT NULL,

    
    
    
    encryption_iv bytea NOT NULL,

    
    
    wrapped_data_key bytea NOT NULL,

    
    
    encryption_key_version integer NOT NULL,

    mime_type text NOT NULL,
    byte_size bigint NOT NULL,
    sha256_hash text NOT NULL,

    
    status text NOT NULL DEFAULT 'STORED'
        CHECK (status IN ('STORED', 'QUALITY_REJECTED', 'QUARANTINED', 'DELETED')),

    uploaded_at timestamptz NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_documents_client_session
    ON document.documents (client_id, session_id);
CREATE INDEX idx_documents_client_created_at
    ON document.documents (client_id, created_at);
ALTER TABLE document.documents ENABLE ROW LEVEL SECURITY;
ALTER TABLE document.documents FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON document.documents
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- ===== from ekyc-worker/face/V1__create_face_tables.sql =====
CREATE TABLE face.liveness_results (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    
    client_id uuid NOT NULL,

    
    session_id uuid NOT NULL,

    
    application_id uuid,

    
    
    
    
    
    outcome text NOT NULL,

    
    reason_code text,

    
    score double precision,

    
    provider_name text NOT NULL,
    model_version text NOT NULL,

    
    image_sha256 text NOT NULL,

    
    
    
    
    
    
    client_measurements jsonb,

    
    created_at timestamptz NOT NULL DEFAULT now(),

    
    
    
    
    
    CONSTRAINT liveness_outcome_valid
        CHECK (outcome IN ('LIVE', 'NOT_LIVE', 'SPOOF_DETECTED')),

    
    
    
    
    
    
    CONSTRAINT liveness_outcome_reason_code
        CHECK (
            (outcome = 'LIVE' AND reason_code IS NULL)
            OR (outcome = 'NOT_LIVE' AND reason_code = 'LIVENESS_FAILED')
            OR (outcome = 'SPOOF_DETECTED' AND reason_code = 'LIVENESS_SPOOF_DETECTED')
        ),

    
    CONSTRAINT liveness_score_valid
        CHECK (score IS NULL OR (score >= 0 AND score <= 1)),

    
    
    
    
    
    CONSTRAINT liveness_provider_provenance
        CHECK (provider_name <> '' AND model_version <> '')
);
CREATE INDEX liveness_results_session_idx
    ON face.liveness_results (client_id, session_id, created_at DESC);
CREATE TABLE face.face_match_results (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    
    client_id uuid NOT NULL,

    
    session_id uuid NOT NULL,

    
    application_id uuid,

    
    matched boolean NOT NULL,

    
    similarity double precision NOT NULL,

    
    
    
    
    
    
    threshold double precision NOT NULL,

    
    reason_code text,

    
    provider_name text NOT NULL,
    model_version text NOT NULL,

    
    selfie_sha256 text NOT NULL,
    document_sha256 text NOT NULL,

    
    created_at timestamptz NOT NULL DEFAULT now(),

    
    CONSTRAINT face_match_similarity_valid
        CHECK (similarity >= 0 AND similarity <= 1),

    CONSTRAINT face_match_threshold_valid
        CHECK (threshold >= 0 AND threshold <= 1),

    
    
    
    
    CONSTRAINT face_match_matched_reason_code
        CHECK (
            (matched AND reason_code IS NULL)
            OR (NOT matched AND reason_code = 'FACE_MATCH_BELOW_THRESHOLD')
        ),

    
    
    
    
    
    
    CONSTRAINT face_match_score_agrees_with_verdict
        CHECK (
            (matched AND similarity >= threshold)
            OR (NOT matched AND similarity < threshold)
        ),

    
    CONSTRAINT face_match_provider_provenance
        CHECK (provider_name <> '' AND model_version <> ''),

    
    
    
    
    
    CONSTRAINT face_match_distinct_images
        CHECK (selfie_sha256 <> document_sha256)
);
CREATE INDEX face_match_results_session_idx
    ON face.face_match_results (client_id, session_id, created_at DESC);
ALTER TABLE face.liveness_results ENABLE ROW LEVEL SECURITY;
ALTER TABLE face.liveness_results FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON face.liveness_results
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
    WITH CHECK (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);
ALTER TABLE face.face_match_results ENABLE ROW LEVEL SECURITY;
ALTER TABLE face.face_match_results FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON face.face_match_results
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
    WITH CHECK (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- ===== from ekyc-worker/notification/V1__create_notification_log.sql =====
CREATE TABLE notification.notification_log (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    
    client_id uuid NOT NULL,

    
    session_id uuid NOT NULL,

    
    application_id uuid,

    
    channel text NOT NULL,

    
    
    
    
    
    
    recipient text,

    
    template_key text NOT NULL,

    
    
    
    
    
    
    
    
    
    
    template_params jsonb,

    
    
    
    
    
    
    
    provider_name text,
    provider_message_id text,

    
    status text NOT NULL,

    
    
    
    
    
    error text,

    
    
    
    
    
    
    correlation_id text NOT NULL,

    created_at timestamptz NOT NULL DEFAULT now(),

    
    
    
    
    
    
    CONSTRAINT notification_log_status_valid
        CHECK (status IN ('SENT', 'FAILED', 'SKIPPED_NO_ADDRESS', 'SKIPPED_DISABLED')),

    
    
    
    
    
    
    
    CONSTRAINT notification_log_provider_provenance
        CHECK (
            (status IN ('SENT', 'FAILED') AND provider_name IS NOT NULL)
            OR (status IN ('SKIPPED_NO_ADDRESS', 'SKIPPED_DISABLED') AND provider_name IS NULL)
        ),

    
    
    
    
    
    
    
    
    CONSTRAINT notification_log_no_recipient_secret
        CHECK (recipient IS NULL OR recipient NOT LIKE '%@%' OR recipient LIKE '%***%')
);
CREATE INDEX notification_log_session_idx
    ON notification.notification_log (client_id, session_id, created_at DESC);
CREATE INDEX notification_log_correlation_idx
    ON notification.notification_log (client_id, correlation_id);
ALTER TABLE notification.notification_log ENABLE ROW LEVEL SECURITY;
ALTER TABLE notification.notification_log FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON notification.notification_log
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
    WITH CHECK (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- ===== from ekyc-worker/ocr/V1__create_ocr_results.sql =====
CREATE TABLE ocr.ocr_results (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    
    client_id uuid NOT NULL,

    
    session_id uuid,

    
    document_id uuid,

    
    
    field_name text NOT NULL CHECK (length(trim(field_name)) > 0),

    
    
    
    ocr_value text,

    
    
    
    
    corrected_value text,

    
    
    confidence numeric(5,4)
        CHECK (confidence IS NULL OR (confidence >= 0 AND confidence <= 1)),

    
    
    
    criticality text NOT NULL CHECK (criticality IN ('CRITICAL', 'NON_CRITICAL')),

    
    
    
    corrected_at timestamptz,
    corrected_by uuid,

    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_ocr_results_client_session
    ON ocr.ocr_results (client_id, session_id);
CREATE INDEX idx_ocr_results_corrected
    ON ocr.ocr_results (client_id, session_id)
    WHERE corrected_value IS NOT NULL;
ALTER TABLE ocr.ocr_results ENABLE ROW LEVEL SECURITY;
ALTER TABLE ocr.ocr_results FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON ocr.ocr_results
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- ===== from ekyc-worker/ocr/V2__flag_high_risk_corrections.sql =====
CREATE TABLE ocr.ocr_risk_flags (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    
    client_id uuid NOT NULL,

    
    session_id uuid,

    
    
    ocr_result_id uuid NOT NULL,

    
    document_id uuid,

    
    field_name text NOT NULL CHECK (length(trim(field_name)) > 0),

    
    
    
    
    
    
    
    
    
    from_value text,
    to_value text,

    
    corrected_by uuid NOT NULL,

    
    corrected_at timestamptz NOT NULL DEFAULT now(),

    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_ocr_risk_flags_client_session
    ON ocr.ocr_risk_flags (client_id, session_id);
CREATE INDEX idx_ocr_risk_flags_session
    ON ocr.ocr_risk_flags (session_id)
    WHERE session_id IS NOT NULL;
CREATE INDEX idx_ocr_risk_flags_corrected_at
    ON ocr.ocr_risk_flags (client_id, corrected_at DESC);
ALTER TABLE ocr.ocr_risk_flags ENABLE ROW LEVEL SECURITY;
ALTER TABLE ocr.ocr_risk_flags FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON ocr.ocr_risk_flags
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- ===== from ekyc-worker/risk/V1__create_risk_tables.sql =====
CREATE TABLE risk.risk_factors (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    
    client_id uuid NOT NULL,

    
    
    
    factor_code text NOT NULL CHECK (length(trim(factor_code)) > 0),

    
    
    
    factor_type text NOT NULL CHECK (length(trim(factor_type)) > 0),

    
    
    description text,

    
    auto_calculated boolean NOT NULL DEFAULT TRUE,

    
    version integer NOT NULL DEFAULT 1 CHECK (version >= 1),

    
    
    active boolean NOT NULL DEFAULT TRUE,

    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_risk_factors_client_active
    ON risk.risk_factors (client_id, active);
CREATE UNIQUE INDEX uq_risk_factors_client_code_active
    ON risk.risk_factors (client_id, factor_code)
    WHERE active;
CREATE TABLE risk.risk_config_versions (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    
    client_id uuid NOT NULL,

    
    
    version integer NOT NULL CHECK (version >= 1),

    
    active boolean NOT NULL DEFAULT FALSE,

    
    
    engine_version text NOT NULL,

    created_at timestamptz NOT NULL DEFAULT now(),

    
    
    CONSTRAINT uq_risk_config_versions_client_version
        UNIQUE (client_id, version)
);
CREATE UNIQUE INDEX uq_risk_config_versions_one_active
    ON risk.risk_config_versions (client_id)
    WHERE active;
CREATE INDEX idx_risk_config_versions_client_active
    ON risk.risk_config_versions (client_id, active);
CREATE TABLE risk.risk_weights (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    
    client_id uuid NOT NULL,

    
    
    version integer NOT NULL CHECK (version >= 1),

    
    factor_code text NOT NULL CHECK (length(trim(factor_code)) > 0),

    
    
    
    
    
    
    weight numeric(6, 4) NOT NULL CHECK (weight >= 0 AND weight <= 1),

    created_at timestamptz NOT NULL DEFAULT now(),

    
    
    
    CONSTRAINT uq_risk_weights_client_version_code
        UNIQUE (client_id, version, factor_code)
);
CREATE INDEX idx_risk_weights_client_version
    ON risk.risk_weights (client_id, version);
CREATE TABLE risk.risk_thresholds (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    
    client_id uuid NOT NULL,

    
    version integer NOT NULL CHECK (version >= 1),

    
    band text NOT NULL CHECK (length(trim(band)) > 0),

    
    
    
    
    
    grade text NOT NULL CHECK (grade IN ('LOW', 'MEDIUM', 'HIGH')),

    
    
    
    
    minimum_score numeric(6, 2) NOT NULL CHECK (minimum_score >= 0 AND minimum_score <= 100),

    created_at timestamptz NOT NULL DEFAULT now(),

    
    
    CONSTRAINT uq_risk_thresholds_client_version_band
        UNIQUE (client_id, version, band)
);
CREATE INDEX idx_risk_thresholds_client_version
    ON risk.risk_thresholds (client_id, version, minimum_score);
CREATE TABLE risk.risk_results (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    
    client_id uuid NOT NULL,

    
    application_id uuid,

    
    
    
    
    
    
    
    
    
    
    
    
    
    
    
    session_id uuid,

    
    
    
    
    
    
    evaluation_type text NOT NULL CHECK (evaluation_type IN ('PROVISIONAL', 'FINAL')),

    
    score numeric(6, 2) NOT NULL CHECK (score >= 0 AND score <= 100),

    
    grade text NOT NULL CHECK (grade IN ('LOW', 'MEDIUM', 'HIGH')),

    
    
    
    
    
    factors_snapshot jsonb NOT NULL,

    
    
    engine_version text NOT NULL CHECK (length(trim(engine_version)) > 0),

    
    
    
    
    
    risk_config_version integer NOT NULL CHECK (risk_config_version >= 1),

    
    evaluated_at timestamptz NOT NULL DEFAULT now(),

    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_risk_results_client_application
    ON risk.risk_results (client_id, application_id, evaluated_at DESC);
CREATE INDEX idx_risk_results_client_type
    ON risk.risk_results (client_id, evaluation_type);
CREATE INDEX idx_risk_results_client_session
    ON risk.risk_results (client_id, session_id, evaluated_at DESC);
CREATE TABLE risk.risk_overrides (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    
    client_id uuid NOT NULL,

    
    
    result_id uuid NOT NULL,

    
    
    original_score numeric(6, 2) NOT NULL CHECK (original_score >= 0 AND original_score <= 100),

    
    original_grade text NOT NULL CHECK (original_grade IN ('LOW', 'MEDIUM', 'HIGH')),

    
    override_grade text NOT NULL CHECK (override_grade IN ('LOW', 'MEDIUM', 'HIGH')),

    
    
    
    
    
    reason text NOT NULL CHECK (length(trim(reason)) > 0),

    
    overridden_by uuid NOT NULL,

    
    overridden_at timestamptz NOT NULL DEFAULT now(),

    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_risk_overrides_client_result
    ON risk.risk_overrides (client_id, result_id, overridden_at);
ALTER TABLE risk.risk_factors ENABLE ROW LEVEL SECURITY;
ALTER TABLE risk.risk_factors FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON risk.risk_factors
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);
ALTER TABLE risk.risk_config_versions ENABLE ROW LEVEL SECURITY;
ALTER TABLE risk.risk_config_versions FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON risk.risk_config_versions
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);
ALTER TABLE risk.risk_weights ENABLE ROW LEVEL SECURITY;
ALTER TABLE risk.risk_weights FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON risk.risk_weights
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);
ALTER TABLE risk.risk_thresholds ENABLE ROW LEVEL SECURITY;
ALTER TABLE risk.risk_thresholds FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON risk.risk_thresholds
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);
ALTER TABLE risk.risk_results ENABLE ROW LEVEL SECURITY;
ALTER TABLE risk.risk_results FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON risk.risk_results
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);
ALTER TABLE risk.risk_overrides ENABLE ROW LEVEL SECURITY;
ALTER TABLE risk.risk_overrides FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON risk.risk_overrides
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- ===== from ekyc-worker/screening/V1__create_screening_tables.sql =====
CREATE TABLE screening.screening_requests (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    
    client_id uuid NOT NULL,

    
    session_id uuid NOT NULL,

    
    application_id uuid,

    
    
    
    
    
    full_name text NOT NULL,

    
    status text NOT NULL,

    
    
    
    
    
    
    
    provider_name text,

    
    model_version text,

    
    
    
    
    
    
    
    
    
    recommended_status text,

    
    
    
    
    
    skip_reason text,

    
    provider_result jsonb,

    
    created_at timestamptz NOT NULL DEFAULT now(),

    
    
    
    
    
    
    CONSTRAINT screening_status_valid
        CHECK (status IN ('SKIPPED', 'CLEAR', 'HIT', 'POTENTIAL_MATCH')),

    
    
    
    
    
    
    
    
    
    
    CONSTRAINT screening_never_rejects
        CHECK (recommended_status IS NULL OR recommended_status <> 'REJECTED'),

    
    
    
    
    
    
    CONSTRAINT screening_provider_provenance
        CHECK (
            (status = 'SKIPPED' AND provider_name IS NULL AND model_version IS NULL)
            OR (status <> 'SKIPPED' AND provider_name IS NOT NULL AND model_version IS NOT NULL)
        )
);
CREATE INDEX screening_requests_full_name_idx
    ON screening.screening_requests (full_name);
CREATE INDEX screening_requests_session_idx
    ON screening.screening_requests (client_id, session_id, created_at DESC);
CREATE TABLE screening.screening_matches (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    
    client_id uuid NOT NULL,

    
    request_id uuid NOT NULL REFERENCES screening.screening_requests (id) ON DELETE CASCADE,

    
    category text NOT NULL,

    
    matched_name text NOT NULL,

    
    details text,

    
    strength double precision,

    created_at timestamptz NOT NULL DEFAULT now(),

    
    CONSTRAINT screening_match_category_valid
        CHECK (category IN ('PEP', 'SANCTIONS', 'ADVERSE_MEDIA')),

    
    CONSTRAINT screening_match_strength_valid
        CHECK (strength IS NULL OR (strength >= 0 AND strength <= 1))
);
CREATE INDEX screening_matches_request_idx
    ON screening.screening_matches (client_id, request_id);
ALTER TABLE screening.screening_requests ENABLE ROW LEVEL SECURITY;
ALTER TABLE screening.screening_requests FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON screening.screening_requests
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
    WITH CHECK (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);
ALTER TABLE screening.screening_matches ENABLE ROW LEVEL SECURITY;
ALTER TABLE screening.screening_matches FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON screening.screening_matches
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
    WITH CHECK (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- ===== from ekyc-worker/webhook/V1__create_webhook_deliveries.sql =====
CREATE TABLE webhook.webhook_deliveries (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    
    client_id uuid NOT NULL,

    
    
    
    
    
    
    
    
    
    
    
    
    
    
    
    
    
    
    
    
    
    
    
    
    
    
    event_id uuid,

    
    
    
    
    
    event_type text NOT NULL,

    
    
    
    
    
    
    
    
    
    status text NOT NULL DEFAULT 'PENDING',

    
    
    
    
    
    attempt_count integer NOT NULL DEFAULT 0,

    
    
    next_attempt_at timestamptz,

    
    
    
    
    
    
    
    
    
    
    endpoint_url text,

    
    
    
    
    
    
    
    
    
    
    
    
    
    
    
    
    endpoint_id uuid,

    
    
    
    
    
    
    
    
    
    payload jsonb,

    
    error text,

    
    
    correlation_id text,

    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),

    
    
    
    
    
    
    
    
    
    
    
    
    
    
    

    
    CONSTRAINT webhook_deliveries_status_valid
        CHECK (status IN ('PENDING', 'DELIVERED', 'FAILED')),

    
    
    
    
    
    CONSTRAINT webhook_deliveries_delivered_has_attempt
        CHECK (status <> 'DELIVERED' OR attempt_count > 0),

    
    
    
    
    
    
    CONSTRAINT webhook_deliveries_failed_has_no_next_attempt
        CHECK (status <> 'FAILED' OR next_attempt_at IS NULL),

    
    
    
    
    
    CONSTRAINT webhook_deliveries_attempt_count_valid
        CHECK (attempt_count >= 0 AND attempt_count <= 5)
);
CREATE UNIQUE INDEX webhook_deliveries_event_unique
    ON webhook.webhook_deliveries (client_id, event_id)
    WHERE event_id IS NOT NULL;
CREATE INDEX webhook_deliveries_due_idx
    ON webhook.webhook_deliveries (next_attempt_at)
    WHERE status = 'PENDING' AND next_attempt_at IS NOT NULL;
CREATE INDEX webhook_deliveries_client_idx
    ON webhook.webhook_deliveries (client_id, created_at DESC);
CREATE TABLE webhook.delivery_attempts (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    
    client_id uuid NOT NULL,

    
    
    
    
    
    delivery_id uuid NOT NULL REFERENCES webhook.webhook_deliveries (id) ON DELETE CASCADE,

    
    attempt_number integer NOT NULL,

    
    
    
    
    status_code integer,

    
    
    
    
    
    
    response_snippet text,

    
    duration_ms integer,

    
    error text,

    created_at timestamptz NOT NULL DEFAULT now(),

    
    CONSTRAINT delivery_attempts_number_valid
        CHECK (attempt_number >= 1 AND attempt_number <= 5),

    
    
    
    
    
    
    
    CONSTRAINT delivery_attempts_outcome_present
        CHECK (status_code IS NOT NULL OR error IS NOT NULL)
);
CREATE INDEX delivery_attempts_delivery_idx
    ON webhook.delivery_attempts (client_id, delivery_id, attempt_number);
ALTER TABLE webhook.webhook_deliveries ENABLE ROW LEVEL SECURITY;
ALTER TABLE webhook.webhook_deliveries FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON webhook.webhook_deliveries
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
    WITH CHECK (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);
ALTER TABLE webhook.delivery_attempts ENABLE ROW LEVEL SECURITY;
ALTER TABLE webhook.delivery_attempts FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON webhook.delivery_attempts
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
    WITH CHECK (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- ===== from ekyc-worker/webhook/V2__fix_on_conflict_target.sql =====
DROP INDEX IF EXISTS webhook.webhook_deliveries_event_unique;
ALTER TABLE webhook.webhook_deliveries
    ADD CONSTRAINT webhook_deliveries_event_unique UNIQUE (client_id, event_id);
