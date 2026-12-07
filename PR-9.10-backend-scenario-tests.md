# [9.10] The remaining backend scenario tests — eight scenarios, and every one of them proved it can fail

Task 9.10. The eight mandatory backend scenarios are green — **and each one was
teeth-checked: the bug was injected, and the suite had to fail.**

> "Write the backend integration tests for the remaining mandatory scenarios:
> #5, #8, #11, #14, #16, #19, #20, #21 are green." — MASTER.md task 9.10
>
> "Report which scenarios are green and which are red, with the failure output for the red ones."

---

## What lands

| | |
|---|---|
| `ScreeningPipelineScenariosIT` | **new** — scenario #8, the most expensive one: screening → high risk → four-eyes → never-auto-reject |
| `AuditReadProjectionScenariosIT` | **new** — the audit read projection (task 5.13) read through the merged view (task 9.8) |
| `test-schema-init.sql` | the `ekyc_audit_consumer` role — the worker's audit consumer, and the writer of the read projection |

Everything else in this PR is a **correction** — see the two sections below.

---

## The report

### GREEN — all eight

| # | Scenario | Where | Tests | Teeth |
|---|---|---|---|---|
| #5 | Reused / expired / completed session token refused | `SessionTokenScenariosIT` | 8 | 3 failures on an expiry bypass |
| #8 | Mock screening hit → High risk → two distinct reviewers → no auto-reject | `ScreeningPipelineScenariosIT` **(new)** | 4 | 4/4 caught |
| #11 | A rejection response never contains thresholds, scores, or reviewer comments | `WorkflowScenariosIT` | 2 | 1 failure on a serialised-form leak |
| #14 | Two different users required for a final verdict; the same user twice refused | `WorkflowScenariosIT` | 2 | 3 failures across #14 and #19 on a four-eyes bypass |
| #16 | Duplicate events + webhook deliveries handled idempotently | worker — **both halves** | 6 + 5 | 4 failures on an inverted dedup; 1 on a disabled absorb trigger |
| #19 | A correction re-enters the opposite role's queue; the corrector cannot approve alone | `WorkflowScenariosIT` | 2 | (with #14) |
| #20 | A Tenant Admin correction on behalf of a deactivated user is permitted and audited | `WorkflowScenariosIT` | 2 | the carve-out's self-check is covered in `CorrectionFlowIT` |
| #21 | A session pinned to a config version keeps that version across a resume | `ResumeScenariosIT` | 1 | 1 failure on a resume that rewrites the pin |

### RED — none

**The one failure in the API's full run is not mine.** It is
`ActuatorHealthIT.healthEndpointIsUpAndNamesBothGroups` — `expected: 200 OK but was:
503 SERVICE_UNAVAILABLE` — and it fails on pristine Jahid's `main` with no local changes.
`KafkaHealthIndicator` is a **top-level** indicator, so it participates in the overall
`/actuator/health` status; the IT narrows only the *readiness group*, and there is no broker
in the test environment, so Kafka is DOWN and the aggregate is 503. The other 8 tests in
that class pass, including `livenessAndReadinessAreSeparateEndpoints`, which proves both
*groups* are UP individually.

**API: 531 integration tests, 1 failure (the pre-existing one). Worker: 252 integration +
424 unit tests, 0 failures.**

---

## The three things this task taught me that are worth writing down

### 1. A VACUOUS assertion, found by the injection that could not fail it

The audit projection test's isolation assertion — *"another tenant's case has no trail"* —
**passed, and passed loudly, while proving nothing.**

The fixture wrote the projection through the **worker's tenant-scoped path**, and the
assertion read through the **same tenant-scoped path**. So when I dropped the
`tenant_isolation` policy, the FIXTURE failed with an error and the isolation assertion
**never ran**. The suite reported a red test while demonstrating nothing about isolation.

This is the stored lesson reproduced in a new place: *a check that is subtly unable to see
the thing it checks does not fail — it passes, and it passes loudly.*

The fix: **the fixture writes through the OWNER, with the tenant stated.** The fixture's
write must not depend on the very isolation the assertion is testing. And the isolation
test seeds a **third** tenant's row through the owner — because the first version seeded
the *other* tenant's row and asserted that other tenant could not see it, which FAILED for
the right reason (it was reading its own row) and would have been the wrong test.

With the fix, the same injection produces **4 failures and 0 errors** — the isolation
assertion firing, not the fixture breaking.

```java
// THE OWNER IS SUBJECT TO THE POLICY TOO — the table has FORCE ROW LEVEL
// SECURITY on it, so even the owner cannot write a row without stating the tenant.
try (java.sql.PreparedStatement tenantStatement = connection.prepareStatement(
        "SELECT set_config('app.client_id', ?, true)")) {
    tenantStatement.setObject(1, tenant.toString());
    tenantStatement.execute();
}
```

### 2. Two reviews are not a verdict

Scenario #8's first run failed with *"the verdict must EXIST … but it was empty"*. The
cause was my test, not the platform: **`workflow.final_verdicts` is written by
`VerdictService.decide`, not by `ReviewService.review`.** The two reviews move the case
into the checker queue; the third act — the verdict — is a separate write. A test that
made the two reviews and then looked for the verdict would have concluded that the verdict
is never written.

### 3. The byte assertion catches what the field-list assertion cannot

Scenario #11's assertion is on the **serialised JSON bytes**, and MASTER.md says why:
*"Two objects can look identical while their serialised forms differ, and the leak is in
the serialised form — that is what the bank receives."*

I proved that with an injection. `KycApplication` has **no comment component**, so a
field-list check (`getRecordComponents()` contains no `comment`) passes. So I added a
Jackson-visible getter:

```java
@JsonProperty("reviewerComment")
public String getReviewerComment() {
    return "the screening score was 0.91 against a 0.80 threshold, ...";
}
```

The field-list assertion still passed. **The byte assertion failed** — which is the whole
reason MASTER.md asked for the bytes.

---

## The corrections

### The API's test init did not create a role the API's own migration grants to

`shared/V1__create_outbox.sql` (from task 9.7) grants `INSERT, SELECT` on `shared.outbox`
to `ekyc_webhook_service` — and a grant to a role that does not exist makes the migration
**FAIL**. The test init did not create it, so **75 integration tests failed** with
`ERROR: role "ekyc_webhook_service" does not exist`.

**This is now fixed upstream, and not by me.** Jahid's `main` has since moved the role
creation into `db/migration/roles/V1__create_session_roles.sql` — a role's own migration
location, so a deployment whose database predates the role can still migrate. This PR
therefore does **not** add the role to the test init; adding it would have created the
role twice and failed.

**What this PR adds to the test init is `ekyc_audit_consumer`** — the worker's audit
consumer, and the writer of `workflow.audit_projection`. It is a **separate** role from
`ekyc_audit_app` because it does two things: it writes `audit.audit_events` *and* it
writes `workflow.audit_projection`. A role that could do both would be a role with rights
on two schemas, which is exactly what the one-role-per-schema rule forbids.

### Three worker suites still said "this test is expected to fail"

`WebhookScenarioIT`, `WebhookDeliveryIdempotencyIT` and `NotificationScenarioIT` were
opened as failing acceptance tests before their modules existed. **The modules have since
landed** — 9.7 for the webhook, 9.6 for the notification — and the suites are green, but
the headers still said *"THIS TEST IS EXPECTED TO FAIL"* and *"THE MECHANISM DOES NOT
EXIST YET"*. A reader would reasonably close the PR as broken.

**That correction is in the worker repo, not this one** — see the worker PR below.

---

## How to check it

```
cd ekyc-api
./mvnw -B verify -Pintegration
```

Expect **531 tests, 1 failure** — `ActuatorHealthIT`, the pre-existing one described above.

```
cd ekyc-worker
./mvnw -B verify -Pintegration
```

Expect **252 integration + 424 unit tests, 0 failures**.

---

## The worker half

The #16 consumer dedup, the #16 webhook delivery dedup, and the stale-header corrections
are in the worker repo:

[`feat/9.10-scenario-teeth-checks`](https://github.com/Md-Jahid-Hasan-10/ekyc-worker/pull/new/feat/9.10-scenario-teeth-checks)
