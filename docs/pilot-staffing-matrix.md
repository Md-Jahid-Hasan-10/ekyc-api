# eKYC Pilot — Staffing Matrix

**For the pilot bank's operations lead, and for the platform team.**

This document is the staffing plan for the pilot: who reviews, in what order, and
under which rule. It is the companion to
[`pilot-operating-procedure.md`](pilot-operating-procedure.md) (what a reviewer does)
and [`pilot-integration-guide.md`](pilot-integration-guide.md) (what the engineers
build).

---

## 1. The rule this matrix exists to satisfy

### The four-eyes rule is about PEOPLE, not about roles.

**No one person may fill both seats on the same case.** A Maker may not also be the
Checker on the same case. A second person holding the *same* role is fine — two
Makers may both act; what is forbidden is one person making both decisions on one
case.

This is enforced by the platform, not by this document. A reviewer who tries it gets:

```json
{
  "data": null,
  "error": {
    "code":    "review.four_eyes_violation",
    "message": "The four-eyes rule requires a different person to make the second decision.",
    "details": { }
  }
}
```

**This document's job is to make sure that rule is not defeated by the staffing
plan itself.** A matrix that gives one person both roles has not satisfied the rule —
it has arranged for every case to hit a refusal.

### Why it cannot be disabled.

The platform does not read the four-eyes rule from a setting that can be turned off.
`four_eyes_required` is a **floor**, not a switch: PRD §3 and §21 say it is *not
configurable to false* and *may not be disabled*, and the compliance-policy service
refuses a policy that would weaken it. A review model that let one person decide a
case does not exist in the platform's model set at all — every model requires two
distinct people.

### The reviewer identity cannot be supplied by the caller.

The decision request has **no `reviewerId` field and no `role` field**. The platform
takes the reviewer from the staff token's `sub` claim. An identity the caller
supplies is an identity the caller chooses, and a segregation control that the
person being controlled can defeat is not a segregation control.

---

## 2. The roles

| Role | What it may do | What it may NOT do |
|---|---|---|
| **MAKER** | decide cases in the Maker queue — approve or reject | decide cases in the Checker queue |
| **CHECKER** | decide cases in the Checker queue — approve or reject | decide cases in the Maker queue |
| **TENANT_ADMIN** | everything a reviewer may do, **plus** invite staff and publish configuration | — |
| **PLATFORM_ADMIN** | the platform's own administration | — |

**A TENANT_ADMIN may act as a reviewer.** The platform treats the administrative
roles as the union of Maker and Checker for decision purposes. That is deliberate:
an administrator who could not act would need a second account to be useful, and
second accounts are how the four-eyes rule gets defeated in practice.

**One role per invitation.** The platform's `auth.user_roles` table has
`UNIQUE (user_id, role)`, so a person *may* hold more than one role — but an
invitation names exactly one. The matrix below is built so that nobody needs two.

### The two queues

| Queue | The case is here when | Who acts |
|---|---|---|
| `PENDING_MAKER` | the customer journey is complete and the case has been submitted | a MAKER (or an admin) |
| `PENDING_CHECKER` | a Maker has approved it | a CHECKER (or an admin), **and not the Maker who approved it** |

A Maker's **approval** moves the case to `PENDING_CHECKER` and produces **no
verdict** — there is no outcome until the Checker acts. A Maker's **rejection** ends
the case as `REJECTED` and also produces no verdict; the rejection *is* the outcome.

A case's status is visible to everyone who can see it. There is no separate
"verdict" to read before the Checker has acted.

---

## 3. The matrix

**The pilot bank is not yet confirmed, so the names below are placeholders.** The
*shape* of the plan — the number of people, the role split, the ratio — is what the
platform team needs agreed; the names are filled in when the bank is.

### The shape

A minimum pilot that satisfies the four-eyes rule with no single point of failure:

| # | Person | Role | Covers | Notes |
|---|---|---|---|---|
| 1 | `<pilot-admin>` | `TENANT_ADMIN` | All branches | Issues the API key, configures the webhook, **and acts as a reviewer**. Also the person the escalation path reaches. |
| 2 | `<maker-1>` | `MAKER` | Branch A | The primary Maker for Branch A. |
| 3 | `<maker-2>` | `MAKER` | Branch A | The **backup** Maker. Two Makers so that one person's absence does not stop Branch A. |
| 4 | `<checker-1>` | `CHECKER` | Branch A | The primary Checker for Branch A. |
| 5 | `<checker-2>` | `CHECKER` | Branch A | The **backup** Checker, and the second pair of eyes on a case where `<checker-1>` was the Maker. |
| 6 | `<maker-3>` | `MAKER` | Branch B | Branch B's Maker. |
| 7 | `<checker-3>` | `CHECKER` | Branch B | Branch B's Checker. |

**Two people per role per branch is the minimum, not the comfortable number.** One
Maker and one Checker works on paper and fails in practice: the day the one Checker
is on leave, the branch has no Checker, and every case stalls at `PENDING_CHECKER`.
It also means the one Checker has to review *every* case from *every* Maker, which
is exactly the concentration the four-eyes rule exists to prevent.

**`<pilot-admin>` holds the admin role and acts as a reviewer, but the admin role
does not make them exempt from the four-eyes rule.** If `<pilot-admin>` makes the
Maker decision on a case, a *different* person must make the Checker decision. The
platform applies the rule to the person, whatever roles they hold.

### The invariants — check these before you fill in the names

1. **No person appears in both a Maker row and a Checker row.**
2. **No person appears twice at all.** The platform would allow it (the `user_roles`
   table has `UNIQUE (user_id, role)`, not `UNIQUE (user_id)`), so it would not be
   caught for you — it would be caught at the moment somebody tries to decide a case.
3. **Every branch that will receive cases has at least one Maker and at least one
   Checker who is not that branch's Maker.**
4. **At least two people hold `TENANT_ADMIN`** at the end of the pilot. With one, the
   admin account is a single point of failure: lose it and nobody can invite a
   reviewer, rotate an API key, or publish configuration.

### Why `<pilot-admin>` is also a reviewer

The alternative is a fifth person who only reviews and never administers. For a
pilot that is real headcount for a role that mostly sits idle, and it splits
responsibility: the person who grants access is not the person who uses it, which
is a *good* property, but only worth having when there is enough volume to need
it. At pilot volumes, one admin who also reviews is the right size.

**The moment the pilot grows to a volume where the admin's reviewing is
contributing materially, split the role.** The platform supports it: two people,
one with `TENANT_ADMIN` and one with `MAKER`, and the four-eyes rule keeps them
apart on the same case.

---

## 4. Provisioning a person

**Staff are created through the invitation flow, and the invitation never carries a
password.** This is not a policy the platform enforces after the fact — there is
structurally no field for a password on the invitation request, and no column for
one in the `auth.user_invitations` table. The invitee sets their own password when
they accept.

### The steps

**1. The admin invites the person.**

```bash
curl -sS -X POST http://localhost:8080/dashboard/v1/auth/invitations \
  -H "Authorization: Bearer $ADMIN_JWT" \
  -H "Content-Type: application/json" \
  -d '{
        "email": "maker-1@bank.example",
        "role":  "MAKER"
      }'
```

```json
{
  "data": {
    "email":     "maker-1@bank.example",
    "role":      "MAKER",
    "token":     "the-plaintext-invitation-token",
    "expiresAt": "2026-12-14T15:00:00Z"
  },
  "error": null,
  "requestId": "7f8091a2-b3c4-4d5e-f6a7-b8c9d0e1f2a3"
}
```

**Only a `TENANT_ADMIN` or a `PLATFORM_ADMIN` may invite.** A reviewer who tries
gets `403 auth.forbidden_role` — an invitation creates somebody who will be able to
*review cases*, so the people who may issue one are the people who administer the
tenant, not the people who work in it. A Maker who could invite could create the
second pair of eyes on a case and defeat the four-eyes rule alone.

**The invitation is issued at the calling tenant.** The tenant comes from the
admin's token; a caller that could name its own tenant could invite staff into
another bank's tenant — and the invited staff would then be a reviewer there.

**The invitation expires.** The window is **seven days** (see `expiresAt` above). An
invitation that has expired is refused. Re-inviting the same address issues a fresh
token and resets the window — the platform treats one invitation per (tenant,
email) as current.

**2. The invitation token is delivered to the person.** See §6 — the platform has no
email provider yet, so the token is in the response above.

**3. The person accepts and sets their own password.**

```bash
curl -sS -X POST http://localhost:8080/api/v1/auth/accept-invite \
  -H "Content-Type: application/json" \
  -d '{
        "invitationToken": "the-plaintext-invitation-token",
        "password":        "OneTheyChoseThemselves-2026"
      }'
```

The password must satisfy the platform's policy: **at least 12 characters**, with a
mix of upper case, lower case and a digit. A password that fails is a `422`
`auth.weak_password`, and `error.details.violation` names the rule.

**The invitation is spent by this call.** A second acceptance of the same invitation
is refused — the invitation row carries an `accepted_at` and the update that sets it
carries an `accepted_at IS NULL` predicate, so two simultaneous acceptances cannot
both create a user.

**4. The person signs in.**

```bash
curl -sS -X POST http://localhost:8080/api/v1/auth/login \
  -H "Content-Type: application/json" \
  -d '{
        "clientId": "<the tenant id>",
        "email":    "maker-1@bank.example",
        "password": "OneTheyChoseThemselves-2026"
      }'
```

**5. The person's role is live immediately.** The invitation's role is applied at
acceptance — the user and the `auth.user_roles` row are created in the same
transaction. **There is no separate "grant role" step**, and a person does not need
to be re-invited to change role: re-invite with the new role and have them accept
again.

### Is the person forced to change their password?

**No — and this is deliberate.** A user created through the invitation flow sets
their *own* password, so the forced-change flow is not needed: the account is
usable the moment they accept.

The forced-change flow applies to users whose password was issued *by the
platform* — that is, users created outside the invitation flow. In the pilot, every
user comes through an invitation, so every user chooses their own password and
**nobody is forced to change it on first login**.

If your bank requires a password rotation for compliance reasons, that is a
different mechanism (an expiry policy in your own directory), and the platform's
`must_change_password` flag is not how you express it. Say so to the platform team
and it will be designed deliberately.

**The flag still exists and is still enforced** — it is just not set by the
invitation flow. A request from a user whose flag is set is refused with `403
auth.password_change_required`.

---

## 5. Verifying the provisioning

**Do this for every person, before they are counted as provisioned.** It is five
`curl`s and it catches every failure mode that matters.

```bash
# 1. they can log in
curl -sS -X POST http://localhost:8080/api/v1/auth/login \
  -H "Content-Type: application/json" \
  -d '{"clientId":"<tenant>","email":"maker-1@bank.example","password":"<theirs>"}'

# 2. the response carries an accessToken
#    -> jq -r '.data.accessToken'  and export it as STAFF_JWT

# 3. they hold the role they were invited with
#    -> the decision route answers 403 review.forbidden_role if not
curl -sS http://localhost:8080/dashboard/v1/reviews/reason-codes \
  -H "Authorization: Bearer $STAFF_JWT"

# 4. they can act — and the four-eyes rule holds
#    -> create a case, have them approve it, then have THEM try to approve it again
#    -> the second attempt must be 422 review.four_eyes_violation
#    -> if it succeeds, the rule is not working and the pilot does not start

# 5. a different person CAN make the second decision
#    -> the second attempt must be 200
```

**Step 4 and step 5 together are the check that matters.** Step 4 alone could pass
because *nothing* can decide; step 5 alone could pass because *everything* can.
Both together say the rule discriminates between the two people and nothing else.

**The record of who did what is the case's audit trail** — `GET
/api/v1/kyc-records/{id}` with the API key carries the reviews, the final verdict
and the case events. That is the evidence the pilot's audit asks for.

---

## 6. The invitation token, and why it is in the response

**The platform has no email provider wired up yet.** That is task 10.4, and it
belongs to another owner. Until it lands, the invitation token is returned in the
invite response and **the pilot operator hands it to the person personally**.

**The operating rule for the pilot:**

1. The token is a credential — it is the thing that lets somebody become a
   reviewer. Treat it as one.
2. Deliver it **in person**, or over a channel the bank's IT has already decided is
   trustworthy for credentials. Not by ordinary email, and not in a shared document.
3. It is valid for **seven days**. If it is not used in that window, re-invite.
4. It cannot be retrieved again — the platform stores only its hash. If it is lost,
   re-invite.
5. Note who you handed it to and when. That record is the pilot's evidence that the
   account was provisioned deliberately.

**This changes when the email provider lands.** The token will then go to the
person's address and will stop being in the response. Nothing else in this
document changes.

---

## 7. Branch separation — what is and is not enforced

**Read this section before assuming a reviewer sees only their branch's cases.**

### What is enforced

**The tenant boundary holds.** A reviewer at one bank cannot see another bank's
cases, cannot decide another bank's cases, and cannot read another bank's records.
The tenant comes from the staff token, the workflow tables are row-level-security
scoped to it, and a cross-tenant read is a `404` that is indistinguishable from
"no such case".

**The role boundary holds.** A MAKER's decision moves a case to the Checker queue
and a MAKER cannot act there. A reviewer's identity is taken from the token.

### What is NOT enforced

**Branch binding is not built.** There is no `branches` table, no binding table, no
branch column on the staff user, and no branch claim in the staff token. The
`branch_code` on a case is a *label on the case*, not a binding on the person.

**So a branch-scoped reviewer currently sees ALL of their tenant's cases, not just
their branch's.** Every Maker at Branch A sees Branch B's cases too, and every
Checker at Branch A can decide a Branch B case.

**This is a staffing and workload fact, not a security breach.** The tenant
boundary is intact — this is a separation of *work*, not of *data between banks*.
The pilot can run correctly with it, at pilot volumes, provided two things are
true:

1. **The staffing matrix is honoured** — Branch A's Maker does not decide Branch
   B's cases, even though the platform would allow it. §3's "covers" column is a
   work-allocation instruction, and it is the *only* thing currently enforcing
   branch separation.
2. **The pilot's volume is low enough** that a reviewer does not drown in another
   branch's queue. Use the `branchCode` filter on `GET /api/v1/kyc-records` to
   scope the list.

### The deferred work, named

Branch binding means: a `branches` table; a `staff_branches` binding table; a
branch claim in the staff token; a branch filter on every reviewer-facing query; a
branch-scoped review model (`MAKER_CHECKER_BRANCH` exists in the platform's model
set but is currently unreachable, because the review model is derived from the
branch-selection mode alone); and a **branch-selection-mode vocabulary
reconciliation** — the API's column allows `CUSTOMER_SELECT | AUTO_ASSIGN | FIXED`
while the shared contract's enum is `BANK_FIXED | CUSTOMER_SELECT |
CUSTOMER_SELECT_WITHIN_SHORTLIST`, and the two overlap on exactly one value.

That is a multi-day cross-repo change with a product-facing vocabulary decision in
it. It is **not** part of the pilot, and it is recorded here as named deferred work
rather than left implicit.

**Raise it with the platform team if pilot volume makes the branch filter
untenable.** That is the trigger, and the team should size it from real numbers
rather than from a guess.

---

## 8. A note on the platform's own staff

The platform's own team operates a `PLATFORM_ADMIN` account. **It is not part of
this matrix** — it is not the bank's staff and it is not provisioned through the
bank's tenant.

**A `PLATFORM_ADMIN` may act as a reviewer on any tenant's cases.** That is
deliberate: the platform team must be able to help when a case is stuck during the
pilot, and the reviewer's identity is recorded in the audit trail, so an
administrative decision is visible and attributable rather than invisible.

**If the pilot bank would rather no platform staff could decide its cases, say so
explicitly and it will be designed.** The current behaviour is the platform team's
choice to make, not an oversight, and it should be a decision the bank is informed
of rather than one it discovers.

---

## 9. Summary — what to agree before the pilot starts

| # | Item | Who | Status |
|---|---|---|---|
| 1 | The names in §3, and the `covers` column | bank ops + platform | ☐ |
| 2 | The four invariants in §3 | bank ops | ☐ |
| 3 | At least two `TENANT_ADMIN`s | bank ops | ☐ |
| 4 | The pilot's expected volume, and the branch-filter trigger in §7 | bank ops + platform | ☐ |
| 5 | The platform team's stance on `PLATFORM_ADMIN` reviewing (§8) | platform | ☐ |
| 6 | Every person in §3 provisioned and verified per §5 | platform | ☐ |
| 7 | The pilot operating procedure read and signed off | bank ops | ☐ |
