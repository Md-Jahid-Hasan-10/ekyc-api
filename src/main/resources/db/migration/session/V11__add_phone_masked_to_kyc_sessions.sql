-- =====================================================================
--  db/migration/session/V11__add_phone_masked_to_kyc_sessions.sql
--
--  THE MASKED PHONE — task 8.3.
--
--  -------------------------------------------------------------------
--  WHY THIS COLUMN IS BEING ADDED NOW
--
--  The session row already carries `phone_hash` (for lookup and
--  uniqueness) and `phone_ciphertext` (so the platform can read the
--  number back and send to it). It has no MASKED form.
--
--  The email has one — `customer_email_masked` — because task 4.12's
--  auth module needed to show an address in a log without disclosing
--  it. The phone did not need one until task 8.3, because until now
--  no phone was ever bound to a session.
--
--  -------------------------------------------------------------------
--  WHY THE PHONE NEEDS A MASKED FORM AT ALL
--
--  Because the phone is PII and it ends up in places the customer
--  never sees:
--
--    * a notification log (task 9.6) records the recipient, masked.
--    * a support ticket shows a customer's contact so an agent can
--      recognise the call.
--    * a bank-facing read model (task 9.8) shows the contact, masked.
--
--  Each of those needs the number. None of them should DECRYPT it to
--  get it, because a read that decrypts is a read that can print.
--
--  The masked form is `***` plus the LAST FOUR DIGITS — `***4517`.
--  That is enough to tell two numbers apart and to match a number a
--  customer reads out over the phone. It is not enough to identify
--  anybody: four digits is a hundredth of a Bangladeshi mobile
--  number's entropy on its own.
--
--  -------------------------------------------------------------------
--  WHY THIS IS A SEPARATE MIGRATION AND NOT AN EDIT OF V2
--
--  V2 has already been applied. Flyway records a checksum for every
--  applied migration, and editing one makes the checksum mismatch —
--  the database refuses to start. The shape grows FORWARD.
--
--  -------------------------------------------------------------------
--  WHY THE COLUMN IS ADDED NULLABLE, BACKFILLED, AND ONLY THEN
--  CONSTRAINED
--
--  `ADD COLUMN ... NOT NULL` fails with SQL State 23502 on a table
--  that already has rows, because the existing rows have no value for
--  the new column. Every fresh Testcontainers volume is EMPTY, so CI
--  would pass while the live database refused to start.
--
--  So the column is added as nullable, the existing rows are
--  backfilled, and the constraint is added afterwards. The constraint
--  is what stops a future row arriving with no masked form.
-- =====================================================================

ALTER TABLE session.kyc_sessions
    ADD COLUMN phone_masked text;

-- THE BACKFILL.
--
-- Existing rows have no phone — the column was added after the fact,
-- and `phone_hash` is NULL on every session created before task 8.3
-- landed. So there is nothing to mask, and the backfill is a no-op
-- for those rows.
--
-- It is written as an UPDATE rather than left implicit so that the
-- migration's effect is the same on a fresh database and on a
-- populated one. A migration whose behaviour depends on whether the
-- table happened to be empty is a migration that behaves differently
-- in production than in CI.
UPDATE session.kyc_sessions
SET phone_masked = NULL
WHERE phone_masked IS NULL
  AND phone_hash IS NULL;

-- THE CONSTRAINT, added AFTER the backfill.
--
-- A row may have NO masked form only if it has no phone at all. A row
-- with a phone and no masked form would mean the phone was bound
-- without being masked — the exact state this migration exists to
-- prevent.
ALTER TABLE session.kyc_sessions
    ADD CONSTRAINT ck_kyc_sessions_phone_has_masked
    CHECK (phone_hash IS NULL OR phone_masked IS NOT NULL);
