-- =====================================================================
--  db/migration/shared/V11__outbox_event_id_per_topic.sql
--
--  THE OUTBOX'S UNIQUENESS BECOMES PER-TOPIC.
--
--  -------------------------------------------------------------------
--  WHY THIS MIGRATION EXISTS AT ALL
--
--  V1 created `shared.outbox` with:
--
--      event_id uuid NOT NULL UNIQUE,        -- the idempotency key (D16)
--
--  One event, one row. That was correct as long as one event went to one
--  topic — and it WAS correct: the only event the API produced was
--  `verdict.corrected`, written once, on `workflow.verdict_final`.
--
--  The session module broke the assumption. It writes one event on TWO
--  topics: the event's own topic, and `audit.event`. That is not
--  duplication — it is two consumers with two disjoint subscriptions:
--
--    * the AUDIT consumer reads `audit.event` and NOTHING else;
--    * the WEBHOOK consumer reads `session.submitted` and
--      `workflow.verdict_final` and NOTHING else.
--
--  So an event written only on its own topic never enters the audit
--  trail, and an event written only on `audit.event` never reaches the
--  bank. Publishing to the wrong topic looks exactly like "the consumer
--  is broken" when it is only misrouted.
--
--  And with the global UNIQUE in place, the second insert fails:
--
--      ERROR: duplicate key value violates unique constraint
--             "outbox_event_id_key"
--
--  That failure is not cosmetic. It happens INSIDE the customer's
--  submission transaction, so the transaction rolls back — the case is
--  never created, the session never moves to PENDING_MAKER, and the
--  customer gets a failure on the button they pressed after completing
--  every step the bank asked for.
--
--  -------------------------------------------------------------------
--  WHY THE FIX IS (event_id, topic) AND NOT A PER-TOPIC EVENT ID
--
--  The obvious alternative is to mint a DIFFERENT event id for each
--  topic. It is wrong, and the reason is `shared.consumer_dedup`:
--
--      PRIMARY KEY (consumer_name, event_id)
--
--  The audit consumer dedups on the event id it receives. If the same
--  logical event arrived on `audit.event` under a DIFFERENT id than the
--  one that arrived on `session.submitted`, then the two rows would be
--  two facts — and the audit trail would record a submission that the
--  webhook path never saw, and the dedup could not recognise either of
--  them as the same event. The event id IS the idempotency key for the
--  whole platform, and it must be the SAME id on every topic the event
--  is published to.
--
--  So the uniqueness becomes (event_id, topic): the same event id on the
--  same topic is still rejected — which is the guarantee D16 asked for
--  and which makes a retried submission impossible rather than merely
--  unlikely — while the same event id on a DIFFERENT topic is a
--  different publication of the same fact, and is allowed.
--
--  -------------------------------------------------------------------
--  WHY THIS IS A NEW MIGRATION AND NOT AN EDIT TO V1
--
--  Flyway checksums applied migrations. Editing V1 changes its checksum,
--  and every database that has already applied V1 then fails Flyway's
--  validation on the next deploy — the whole application refuses to
--  start. Migrations are forward-only here, so the constraint is changed
--  by a later migration that DROPs it and re-CREATEs it.
--
--  This is also the third migration in the `shared` schema to supersede a
--  predecessor's assertion (after V2's index and V20's "exactly one
--  function" guard), and the same forward-only rule applies: the
--  predecessor's assertion is not edited, it is superseded.
--
--  -------------------------------------------------------------------
--  WHY THE CONSTRAINT IS NAMED RATHER THAN LEFT TO POSTGRES
--
--  Postgres would name the new constraint `shared_outbox_event_id_topic_key`.
--  It is named here so that the constraint is IDENTIFIABLE in a failure
--  message, in an incident report and in a test. An unnamed constraint
--  is an assertion nothing can cite, and the failure this migration
--  exists to remove was invisible precisely because the constraint's
--  name was the only clue it gave.
--
--  -------------------------------------------------------------------
--  WHY THE OLD CONSTRAINT IS DROPPED BY NAME
--
--  `DROP CONSTRAINT IF EXISTS outbox_event_id_key` states the intent:
--  the global uniqueness on event_id is GONE, deliberately. A migration
--  that added the new constraint and left the old one in place would
--  still reject the second insert — the new constraint would be
--  decorative.
-- =====================================================================

-- The global uniqueness goes first. It is the thing that rejects the
-- second publication of the same event.
ALTER TABLE shared.outbox
    DROP CONSTRAINT IF EXISTS outbox_event_id_key;

-- And the per-topic uniqueness replaces it.
--
-- `event_id, topic` — because a row is identified by (which event, which
-- topic it is published on). The same event id on the same topic is
-- still rejected; the same event id on a different topic is a different
-- publication of the same fact, and is allowed.
ALTER TABLE shared.outbox
    ADD CONSTRAINT outbox_event_id_topic_key UNIQUE (event_id, topic);

-- ---------------------------------------------------------------------
--  THE GUARD.
--
--  This migration exists because of a real failure — the submission
--  transaction died on `outbox_event_id_key`. A migration that only
--  fixes the symptom and asserts nothing about the fix is a migration
--  that can be undone by accident, so the shape of the constraint is
--  asserted here, in the database, on every environment that applies it.
--
--  The assertion is about the CONSTRAINTS and not about the rows: a
--  database with no events in it has nothing to assert about, and the
--  constraint is the thing that was wrong.
-- ---------------------------------------------------------------------

DO $$
DECLARE
    global_constraint text;
    per_topic_constraint text;
BEGIN
    -- The global uniqueness on event_id must be GONE. If it is still
    -- there, the fan-out fails and every submission transaction dies
    -- with a duplicate-key error.
    SELECT c.conname
      INTO global_constraint
      FROM pg_constraint c
      JOIN pg_class t ON t.oid = c.conrelid
      JOIN pg_namespace n ON n.oid = t.relnamespace
     WHERE n.nspname = 'shared'
       AND t.relname = 'outbox'
       AND c.contype = 'u'
       AND c.conkey = ARRAY[
               (SELECT attnum FROM pg_attribute
                 WHERE attrelid = t.oid AND attname = 'event_id')]::smallint[];

    IF global_constraint IS NOT NULL THEN
        RAISE EXCEPTION
            'shared.outbox still carries a UNIQUE constraint on event_id alone (%). '
            'One event is published on TWO topics — its own and audit.event — and a '
            'global uniqueness on event_id rejects the second publication, so every '
            'submission transaction fails with a duplicate-key error.',
            global_constraint;
    END IF;

    -- And the per-topic uniqueness must be THERE. Without it, a retried
    -- submission would insert a second row for the same event on the
    -- same topic, and the event would be published twice.
    SELECT c.conname
      INTO per_topic_constraint
      FROM pg_constraint c
      JOIN pg_class t ON t.oid = c.conrelid
      JOIN pg_namespace n ON n.oid = t.relnamespace
     WHERE n.nspname = 'shared'
       AND t.relname = 'outbox'
       AND c.contype = 'u'
       AND c.conname = 'outbox_event_id_topic_key';

    IF per_topic_constraint IS NULL THEN
        RAISE EXCEPTION
            'shared.outbox is missing the UNIQUE constraint outbox_event_id_topic_key '
            'on (event_id, topic). Without it, the outbox loses the idempotency that '
            'decision D16 asked for: a retried submission would publish the event twice.';
    END IF;
END
$$;
