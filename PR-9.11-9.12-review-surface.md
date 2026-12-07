# Give the workflow module an HTTP surface

Task 9.11 and 9.12 (the API half). Branch `feat/9.10-backend-scenario-tests`, base `main`.

## Why this PR exists at all

**The workflow module had no HTTP surface until now.** Task 9.1 built `ReviewService`,
`VerdictService` and `CorrectionService` as **services** — and MASTER.md never specified a
controller for them. So the four-eyes rule, the transition table and the correction path
existed, were tested, and **could not be invoked from outside the process**. Task 9.11's
pilot reviewer page had nothing to call.

> A rule that cannot be invoked is a rule that is never enforced.

`ReviewController` is that missing surface.

## Three design decisions worth a reviewer's attention

**The route is a STAFF route, because the reviewer is a person.** The four-eyes rule is
about *people*: one person who holds both the maker and the checker role is still one
person. A machine credential cannot be the second pair of eyes, and an API key names a
**bank**, not a reviewer — an action taken with an API key would put "the bank" into the
review row, and two requests with the same key would be the same "person", so the second
would be refused. So the action lives under `/dashboard/v1/`, behind the staff JWT, and the
reviewer comes from the token's `sub`.

**The reviewer is NEVER read from the body.** An identity the caller supplies is an
identity the caller chooses, and a reviewer who named somebody else would put a decision in
the trail that the named person never made.

**The queue comes from the case's state; the permission comes from the reviewer's stored
roles.** A request that named its own queue would be a caller choosing whether it is the
maker or the checker — which is precisely the choice the four-eyes rule is about. The new
`StaffRoleService` reads the reviewer's stored roles; the queue is resolved from the
application's own status, **before** the review is written.

## The product bug this PR found

**Asking `VerdictService` for a verdict after BOTH reviews was wrong.** `VerdictService`
correctly refuses the maker's approval with a four-eyes violation — the maker's approval is
not a verdict, and the checker has not acted yet. So:

- the review was written and the case **had** moved to the checker's queue,
- and the reviewer was told their successful act had **failed**,
- and the maker believed their approval had been rolled back.

The verdict is now requested **only when the queue was the checker's**. The queue — not the
action — is what distinguishes maker from checker: both press APPROVE or REJECT, and the
action must not be used to tell them apart.

**A refused verdict does not undo the review.** The review is written and the case has
moved, so the case file is honest either way; rolling the review back would leave the case
moved with no trail, which is worse.

## The refusals were a 500, and a 500 pages somebody

Every designed refusal — four-eyes, stale write, invalid transition — would have been an
`internal.error` 500. `WorkflowExceptionHandler` (new) maps them properly:

| Refusal | Status | Why |
|---|---|---|
| Four-eyes violation | **409** | The reviewer did nothing wrong. The remedy is to reload or to wait for a second reviewer. |
| Stale write | **409** | The case moved under them. The remedy is to reload. |
| Invalid transition | 422 | The action is not allowed in this state. |
| Unknown case | 404 | There is no such case. |

## The Tenant Admin carve-out is deliberately not here

PRD §9.2 rule 9 lets a Tenant Admin act on behalf of a **deactivated user**. This endpoint
does not offer that door, because the door requires *naming* the deactivated user whose
decision is being acted for — a different act, with a different audit shape.
`CorrectionService.correctForDeactivatedUser` is where that act lives.

## Only two of the five review actions are offered

The `case_reviews` table admits five actions. `REQUEST_INFO`, `REFER` and `ESCALATE` all
map a state to **itself** — they are acts, not transitions — and a pilot reviewer page with
an "escalate" button would need a whole second product around it. The pilot's two buttons
are the two that decide a case. The other three are refused with a 422 and an explicit
message rather than mapped to the closest action.

## A rejection must carry a reason code

The bank's rejection must be explainable by a stable code, and the code is what the
customer-facing notification template reads — a rejection with no code has nothing to
render. Refused with `review.reason_code_required`.

## Tests

`src/test/java/com/ekyc/api/workflow/ReviewEndpointIT.java` is new and exercises the
controller end to end through the real HTTP stack: the two queues, the four-eyes refusal,
the stale-write refusal, the role refusal, the reason-code requirement, and the case-not-in-
queue refusal.

**The API's full suite is 859 tests, 0 failures** — 316 unit and 543 integration, via
`./mvnw verify -Pintegration`, which is the CI gate.

### Two CI failures this PR also fixes

**`ActuatorHealthIT` had been failing on every run since 2026-12-03.** The test asked the
ROOT endpoint for 200 and got 503, because the root endpoint aggregates EVERY registered
contributor and the test environment has no Kafka and no Redis.

> The root group cannot be narrowed, and that is the part worth knowing.

The root path is served by the actuator's **primary** group, whose membership is hard-coded
to include every contributor — it is not the `default` named group, and no property narrows
it. Setting `management.endpoint.health.group.default.include` configures a named group the
root path never consults, so it changed nothing. The contributors have to be switched off at
the source instead, the way Boot's own contributors are: `management.health.<name>.enabled`.

The Redis indicator is Boot's and already had that switch. The Kafka indicator is the API's
own, and had none — so it now carries the same convention, which is what a custom indicator
owes the platform it joins. The switch **defaults to enabled**, so the running service is
unchanged: it still registers the indicator and still reports DOWN when it cannot reach the
broker. Only an environment that explicitly opts out is affected.

**The image build had never once succeeded.** It failed with:

```
ERROR: failed to calculate checksum of ref ...: "/.git": not found
```

The Dockerfile's `GIT_PATH` default is `../.git`, which assumes a context whose root is the
PARENT of the API repository. In CI the API is checked out into `ekyc-api/`, so its `.git` is
at `ekyc-api/.git`, and there is no `.git` at the context root at all. And `../.git`
normalises to `/.git` **inside** the context — Docker clamps the `..` rather than escaping —
which is why the error named a directory that plainly does not exist. CI now passes all
three paths explicitly.

Both fixes are verified against the real layout: the image build reproduces the exact CI
error with the old arguments and completes all 21 steps with the new ones; and removing
only the Kafka health switch makes the health test fail again with the original 503, so
both switches are load-bearing and the green is not vacuous.

## Not in this PR

The web half — the pilot page and the reviewer app — is in `ekyc-web`, in
`PR-9.11-9.12-reviewer-surfaces.md`. The real providers (10.3, 10.4), the acceptance run
(9.15), the performance tests (10.5) and the hardening buffer (10.9) are still open.

🤖 Generated with [puku-cli](https://puku.sh)

