#!/usr/bin/env bash
# =====================================================================
#  scripts/verify-tenant-isolation.sh  —  tasks 3.7 and 3.8
#
#  THE RAW PROOF, INDEPENDENT OF THE JAVA TESTS.
#
#  TenantIsolationIT proves the isolation works from Java, through
#  Testcontainers, in a database that lives for the length of the test.
#  That is the right place for a regression test. It is NOT the right
#  place for a proof, because a proof that only runs in CI against a
#  throwaway database proves the TESTS work, not that the DEPLOYED
#  DATABASE is protected.
#
#  This script runs against a real database — the docker-compose stack,
#  a staging database, whatever is pointed at it — and uses raw psql.
#  No Spring, no JDBC, no Java. If the Java layer has a bug that hides
#  the tenant, this script still sees the truth, because it goes
#  straight at Postgres.
#
#  WHAT IT PROVES
#
#    CHECK 1  The app role does NOT bypass RLS.
#             A superuser bypasses RLS, and so does a table owner
#             without FORCE. If the role we connect as could bypass,
#             every other check here would pass for the wrong reason.
#
#    CHECK 2  Fail-closed: a raw session with NO app.client_id returns
#             ZERO rows. Not an error, and not every row. This is the
#             property the whole design rests on: a query that somehow
#             lost its tenant context returns nothing rather than
#             everything.
#
#    CHECK 3  The tenant setting does reach the database: with
#             app.client_id set, the role sees the tenant's rows. A
#             check that only ever saw zero rows would pass against a
#             database where nothing is readable at all.
#
#    CHECK 4  Cross-schema denial: reading a table in a schema this
#             role has no USAGE on fails with "permission denied for
#             schema" — NOT "relation does not exist". The distinction
#             matters. "relation does not exist" would mean the schema
#             is missing, not protected; the boundary would be absent
#             rather than enforced.
#
#  EXIT CODES
#
#    0  every check passed
#    1  a check failed
#    2  the script could not run (missing psql, no database, bad args)
#    3  a check was SKIPPED — nothing failed, but not every check ran
#
#  Exit code 3 exists because a skip is not a pass. A check that could
#  not run has proved nothing, and a script that reported "ALL CHECKS
#  PASSED" while the cross-schema denial went unverified would be
#  making a claim it had not earned.
#
#  CONFIGURATION
#
#    Environment variables, all with defaults that match the local
#    docker-compose stack:
#
#      PGHOST        default localhost
#      PGPORT        default 5432
#      PGDATABASE    default ekyc
#      APP_ROLE      default ekyc_client_app
#      APP_PASSWORD  default ekyc_local_dev
#      ADMIN_ROLE    default ek_admin
#      ADMIN_PASSWORD default ek_admin
#
#    The probe table is the one task 3.5 created:
#      client.isolation_probe
#    Override with PROBE_TABLE if a future migration renames it.
# =====================================================================

set -uo pipefail

# -------------------------------------------------------------------------
#  Configuration
# -------------------------------------------------------------------------

PGHOST="${PGHOST:-localhost}"
PGPORT="${PGPORT:-5432}"
PGDATABASE="${PGDATABASE:-ekyc}"

# Export them. psql reads PGPORT from the environment, but a shell
# variable that is not exported is invisible to the child process — and
# psql silently falls back to the unix socket, which does not exist on
# a machine where Postgres runs in a container. The connection then
# fails with a confusing message about /var/run/postgresql, and the
# obvious reading is "the database is down" rather than "the port was
# never passed".
export PGHOST PGPORT PGDATABASE

APP_ROLE="${APP_ROLE:-ekyc_shared_app}"
APP_PASSWORD="${APP_PASSWORD:-ekyc_local_dev}"

ADMIN_ROLE="${ADMIN_ROLE:-ek_admin}"
ADMIN_PASSWORD="${ADMIN_PASSWORD:-ek_admin}"

# The probe table and the schema it lives in.
#
# The default is the PRODUCTION table — shared.outbox — because a check
# against a real product table proves more than a check against a test
# fixture. It was verified green against a live database carrying the
# real outbox, with two tenant rows.
#
# Override PROBE_SCHEMA / PROBE_TABLE to check something else. Note that
# the tenant column is named client_id on shared.outbox and tenant_id on
# the isolation probe; the script tries both.
PROBE_SCHEMA="${PROBE_SCHEMA:-shared}"
PROBE_TABLE="${PROBE_TABLE:-outbox}"

# A schema this role has NO USAGE on. The worker's own schemas are the
# natural choice: they exist, they are populated by the worker's
# migrations, and the API must never read them.
CROSS_SCHEMA="${CROSS_SCHEMA:-document}"
CROSS_TABLE="${CROSS_TABLE:-isolation_probe}"

FAILURES=0
SKIPPED=0

# -------------------------------------------------------------------------
#  Output helpers
# -------------------------------------------------------------------------

if [ -t 1 ]; then
  GREEN=$'\033[32m'; RED=$'\033[31m'; YELLOW=$'\033[33m'; BOLD=$'\033[1m'; RESET=$'\033[0m'
else
  GREEN=""; RED=""; YELLOW=""; BOLD=""; RESET=""
fi

section() {
  printf '\n%s=== %s ===%s\n' "$BOLD" "$1" "$RESET"
}

pass() {
  printf '%s  PASS%s  %s\n' "$GREEN" "$RESET" "$1"
}

fail() {
  printf '%s  FAIL%s  %s\n' "$RED" "$RESET" "$1"
  FAILURES=$((FAILURES + 1))
}

info() {
  printf '        %s\n' "$1"
}

# A check that could not run is NOT a passing check. It is reported as a
# skip, and a skip makes the script exit non-zero — because "ALL CHECKS
# PASSED" must never be printed when one of the checks did not run. A
# script that quietly skips the cross-schema denial would print a
# reassuring summary while the module boundary went unverified, which
# is the failure this script exists to catch.
skip() {
  printf '%s  SKIP%s  %s\n' "$YELLOW" "$RESET" "$1"
  SKIPPED=$((SKIPPED + 1))
}

# -------------------------------------------------------------------------
#  Preflight
# -------------------------------------------------------------------------

if ! command -v psql >/dev/null 2>&1; then
  printf '%spsql is not installed. This script proves the behaviour with raw psql on purpose.%s\n' "$RED" "$RESET" >&2
  exit 2
fi

# psql must not stop at the first error — several checks EXPECT an error,
# and they need to inspect it.
export PGCONNECT_TIMEOUT="${PGCONNECT_TIMEOUT:-5}"

# The connection flags are passed EXPLICITLY rather than left to the
# environment. Two things go wrong otherwise, and both produce a
# confusing error rather than an obvious one:
#
#   - psql silently falls back to the unix socket when PGHOST is unset,
#     so on a machine where Postgres runs in a container the failure
#     message talks about /var/run/postgresql and reads like "the
#     database is down".
#   - psql falls back to the OS username when PGUSER is unset, so the
#     connection fails with "password authentication failed for user
#     bs01092" — again looking like a credentials problem when it is a
#     missing-flag problem.
#
# -h, -p, -U and -d are therefore always given.
ADMIN_PSQL=(psql -X -q -v ON_ERROR_STOP=1 -t -A -h "$PGHOST" -p "$PGPORT" -U "$ADMIN_ROLE" -d "$PGDATABASE")
APP_PSQL=(psql -X -q -v ON_ERROR_STOP=1 -t -A -h "$PGHOST" -p "$PGPORT" -U "$APP_ROLE" -d "$PGDATABASE")

admin_psql() {
  PGPASSWORD="$ADMIN_PASSWORD" "${ADMIN_PSQL[@]}" "$@"
}

app_psql() {
  PGPASSWORD="$APP_PASSWORD" "${APP_PSQL[@]}" "$@"
}

# Run as the app role, capturing stdout, stderr and the exit code.
# A check that expects a failure needs all three.
app_psql_capture() {
  APP_OUT=$(PGPASSWORD="$APP_PASSWORD" "${APP_PSQL[@]}" -c "$1" 2>&1)
  APP_RC=$?
  return 0
}

section "Preflight"

if ! admin_psql -c "SELECT 1" >/dev/null 2>&1; then
  printf '%scannot connect to %s:%s/%s as %s%s\n' "$RED" "$PGHOST" "$PGPORT" "$PGDATABASE" "$ADMIN_ROLE" "$RESET" >&2
  printf 'Is the database running? Is the admin role correct?\n' >&2
  exit 2
fi
info "connected to $PGHOST:$PGPORT/$PGDATABASE as $ADMIN_ROLE"

if ! app_psql -c "SELECT 1" >/dev/null 2>&1; then
  printf '%scannot connect to %s:%s/%s as %s%s\n' "$RED" "$PGHOST" "$PGPORT" "$PGDATABASE" "$APP_ROLE" "$RESET" >&2
  printf 'The app role must exist and be able to log in. The role is the whole point of the check.\n' >&2
  exit 2
fi
info "connected as $APP_ROLE"

# -------------------------------------------------------------------------
#  CHECK 1 — the app role must not bypass RLS
# -------------------------------------------------------------------------

section "CHECK 1 — the app role does NOT bypass RLS"

BYPASSRLS=$(admin_psql -c "SELECT rolbypassrls FROM pg_roles WHERE rolname = '$APP_ROLE'")
SUPERUSER=$(admin_psql -c "SELECT rolsuper FROM pg_roles WHERE rolname = '$APP_ROLE'")

info "rolbypassrls = ${BYPASSRLS:-<role not found>}"
info "rolsuper     = ${SUPERUSER:-<role not found>}"

if [ "$BYPASSRLS" = "f" ]; then
  pass "the role's BYPASSRLS is false — RLS applies to it"
else
  fail "the role's BYPASSRLS is '${BYPASSRLS:-<role not found>}', expected false"
  info "Every other check in this script would pass for the wrong reason."
  info "A bypass role sees every tenant's rows regardless of the policy."
fi

if [ "$SUPERUSER" = "t" ]; then
  fail "the role is a SUPERUSER — it bypasses RLS regardless of BYPASSRLS"
else
  pass "the role is not a superuser"
fi

# -------------------------------------------------------------------------
#  CHECK 2 — fail-closed: no tenant context returns ZERO rows
# -------------------------------------------------------------------------

section "CHECK 2 — no tenant context returns ZERO rows (fail-closed)"

# The probe table has to exist for this check to mean anything. If it
# does not, the check would "pass" against a database with no table at
# all — a false green, and the most dangerous kind.
TABLE_EXISTS=$(admin_psql -c "SELECT count(*) FROM pg_class c
    JOIN pg_namespace n ON n.oid = c.relnamespace
    WHERE n.nspname = '$PROBE_SCHEMA' AND c.relname = '$PROBE_TABLE' AND c.relkind = 'r'")

if [ "$TABLE_EXISTS" != "1" ]; then
  fail "$PROBE_SCHEMA.$PROBE_TABLE does not exist — this check would prove nothing"
  info "Run the Flyway migrations for the $PROBE_SCHEMA schema first."
else
  pass "the probe table $PROBE_SCHEMA.$PROBE_TABLE exists"

  RLS_ON=$(admin_psql -c "SELECT relrowsecurity FROM pg_class c
      JOIN pg_namespace n ON n.oid = c.relnamespace
      WHERE n.nspname = '$PROBE_SCHEMA' AND c.relname = '$PROBE_TABLE'")
  RLS_FORCED=$(admin_psql -c "SELECT relforcerowsecurity FROM pg_class c
      JOIN pg_namespace n ON n.oid = c.relnamespace
      WHERE n.nspname = '$PROBE_SCHEMA' AND c.relname = '$PROBE_TABLE'")

  if [ "$RLS_ON" = "t" ] && [ "$RLS_FORCED" = "t" ]; then
    pass "RLS is ENABLED and FORCED on $PROBE_SCHEMA.$PROBE_TABLE"
  else
    fail "RLS is enabled=$RLS_ON forced=$RLS_FORCED on $PROBE_SCHEMA.$PROBE_TABLE"
    info "FORCE matters: without it the table's OWNER bypasses its own policy,"
    info "and the owner is the role the application connects as."
  fi

  # The raw query. No set_config, no transaction, no tenant — just the
  # session as the app role connects it.
  app_psql_capture "SELECT count(*) FROM $PROBE_SCHEMA.$PROBE_TABLE;"
  COUNT=$(printf '%s' "$APP_OUT" | tr -d '[:space:]')

  if [ "$APP_RC" -ne 0 ]; then
    fail "the query failed instead of returning zero rows (exit $APP_RC)"
    info "$APP_OUT"
  elif [ "$COUNT" = "0" ]; then
    pass "no tenant context -> 0 rows, no error (fail-closed)"
  else
    fail "no tenant context -> $COUNT rows, expected 0"
    info "This is the leak the whole design exists to prevent."
  fi
fi

# -------------------------------------------------------------------------
#  CHECK 3 — the tenant setting DOES reach the database
# -------------------------------------------------------------------------

section "CHECK 3 — a tenant context DOES reach the database"

# A check that only ever saw zero rows would also pass against a
# database where nothing is readable at all. So prove the positive case
# too: with a tenant set, the role sees rows.
#
# The tenant is chosen to match whatever is in the table. If the table
# is empty the check is skipped rather than failed — an empty table is
# not a broken database.
#
# row_security = off is LOAD-BEARING here. The table has FORCE ROW
# LEVEL SECURITY, so the policy applies to the OWNER too — and
# `ek_admin` is only the owner of the non-shared schemas. Without this,
# the lookup finds no tenants at all (the table looks empty), and the
# check skips itself with a misleading "the probe table is empty" —
# while the table is in fact full of rows.
#
# The column is named client_id or tenant_id depending on the table.
# Both are tried so the script works against either.
ANY_TENANT=$(admin_psql -c "SET row_security = off; SELECT client_id::text FROM $PROBE_SCHEMA.$PROBE_TABLE WHERE client_id IS NOT NULL LIMIT 1" 2>/dev/null)
if [ -z "$ANY_TENANT" ]; then
  ANY_TENANT=$(admin_psql -c "SET row_security = off; SELECT tenant_id::text FROM $PROBE_SCHEMA.$PROBE_TABLE WHERE tenant_id IS NOT NULL LIMIT 1" 2>/dev/null)
fi

if [ -z "$ANY_TENANT" ]; then
  skip "the probe table is empty, so there is nothing to see"
  info "Seed a row for a known tenant to exercise this check."
else
  info "using tenant $ANY_TENANT"
  app_psql_capture "BEGIN;
    SELECT set_config('app.client_id', '$ANY_TENANT', true);
    SELECT count(*) FROM $PROBE_SCHEMA.$PROBE_TABLE;
  COMMIT;"
  COUNT=$(printf '%s' "$APP_OUT" | tr -d '[:space:]' | tail -c 20 | grep -oE '[0-9]+$' || echo "")

  if [ "$APP_RC" -ne 0 ]; then
    fail "the tenant-scoped query failed (exit $APP_RC)"
    info "$APP_OUT"
  elif [ -n "$COUNT" ] && [ "$COUNT" -gt 0 ]; then
    pass "a tenant context -> $COUNT rows visible (the policy really works)"
  else
    fail "a tenant context -> ${COUNT:-0} rows visible, expected more than 0"
    info "Zero rows WITH a tenant set means the policy is broken, not that the"
    info "database is empty. The check-2 result above would still have passed."
  fi
fi

# -------------------------------------------------------------------------
#  CHECK 4 — cross-schema denial (task 3.8)
# -------------------------------------------------------------------------

section "CHECK 4 — cross-schema read is DENIED by Postgres"

# Two things have to be true, and both matter:
#
#   a) the query FAILS
#   b) it fails with "permission denied for schema", NOT "relation does
#      not exist"
#
# (b) is the one that is easy to get wrong. If the schema simply were
# not there, the query would also fail — but the boundary would be
# absent rather than enforced, and a schema that later gets created
# would then be readable. "permission denied for schema" proves a
# grant is missing, which is a deliberate, reviewable denial.

# Does the cross-schema table exist at all? If it does not, we cannot
# distinguish "denied" from "missing" and the check is meaningless.
#
# If the named table is absent, ANY table in that schema will do — the
# point of the check is that the SCHEMA is denied, and the error says
# "permission denied for schema <name>" regardless of which relation
# inside it was named. So the table is auto-discovered rather than
# hardcoded, which means the check keeps working as the worker's
# schemas gain and rename their tables.
CROSS_TABLE_EXISTS=$(admin_psql -c "SELECT count(*) FROM pg_class c
    JOIN pg_namespace n ON n.oid = c.relnamespace
    WHERE n.nspname = '$CROSS_SCHEMA' AND c.relname = '$CROSS_TABLE' AND c.relkind = 'r'")

if [ "$CROSS_TABLE_EXISTS" != "1" ]; then
  # Fall back to any table in that schema.
  CROSS_TABLE=$(admin_psql -c "SELECT c.relname FROM pg_class c
      JOIN pg_namespace n ON n.oid = c.relnamespace
      WHERE n.nspname = '$CROSS_SCHEMA' AND c.relkind = 'r'
      ORDER BY c.relname LIMIT 1")
  if [ -n "$CROSS_TABLE" ]; then
    info "using $CROSS_SCHEMA.$CROSS_TABLE (discovered — $CROSS_TABLE was not found)"
  fi
fi

if [ -z "$CROSS_TABLE" ]; then
  skip "the $CROSS_SCHEMA schema has no tables — the denial is not PROVABLE"
  info "Migrate the worker-side schemas (or create one table) so the denial can be proven."
  info "A missing table cannot prove a denial — it only proves an absence."
  info "This is why the check distinguishes \"permission denied for schema\" from"
  info "\"relation does not exist\": only the first one shows a grant is missing."
else
  app_psql_capture "SELECT count(*) FROM $CROSS_SCHEMA.$CROSS_TABLE;"

  if [ "$APP_RC" -eq 0 ]; then
    fail "the cross-schema read SUCCEEDED — the module boundary is broken"
    info "$APP_ROLE must not be able to read $CROSS_SCHEMA.$CROSS_TABLE."
    info "Both deployables would now be able to read each other's data."
  else
    pass "the cross-schema read failed, as it must (exit $APP_RC)"

    if printf '%s' "$APP_OUT" | grep -qi "permission denied for schema"; then
      pass "the error is \"permission denied for schema $CROSS_SCHEMA\""
      printf '        %s\n' "$APP_OUT"
    elif printf '%s' "$APP_OUT" | grep -qi "relation .* does not exist"; then
      fail "the error is \"relation does not exist\", not \"permission denied for schema\""
      info "That means the schema is missing, not protected. The boundary is"
      info "absent rather than enforced, and a schema created later would be readable."
    else
      fail "the query failed, but not with the expected error"
      printf '        %s\n' "$APP_OUT"
    fi
  fi
fi

# -------------------------------------------------------------------------
#  Summary
# -------------------------------------------------------------------------

section "Summary"

if [ "$FAILURES" -eq 0 ] && [ "$SKIPPED" -eq 0 ]; then
  printf '%s%sALL CHECKS PASSED%s\n' "$BOLD" "$GREEN" "$RESET"
  printf 'Tenant isolation is enforced by Postgres itself, verified at the raw psql level.\n'
  exit 0
fi

if [ "$FAILURES" -gt 0 ]; then
  printf '%s%s%d CHECK(S) FAILED%s\n' "$BOLD" "$RED" "$FAILURES" "$RESET"
  printf 'Tenant isolation is NOT proven. See the failures above.\n'
  exit 1
fi

# Skips only. No check failed, but not every check ran, so the script
# does NOT claim that isolation is proven. It says what it could not
# verify and exits non-zero, because an exit code of 0 is a claim.
printf '%s%s%d CHECK(S) SKIPPED — none failed, but not all ran%s\n' "$BOLD" "$YELLOW" "$SKIPPED" "$RESET"
printf 'Tenant isolation is NOT fully proven. See the skips above.\n'
exit 3
