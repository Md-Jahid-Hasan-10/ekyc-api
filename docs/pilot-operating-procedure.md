# eKYC Pilot — Operating Procedure

**For the pilot bank's reviewers, and for the bank's operations lead.**

This is the procedure a reviewer follows and the procedure the operations lead
follows. It is the companion to
[`pilot-staffing-matrix.md`](pilot-staffing-matrix.md) (who reviews) and
[`pilot-integration-guide.md`](pilot-integration-guide.md) (what the engineers
build).

---

## 1. What you are looking at

A **case** is one customer's KYC journey, once they have submitted it. A case moves
through two queues and ends in one of two states.

| Status | What it means | Who works it |
|---|---|---|
| `PENDING_MAKER` | Submitted. Waiting for the **first** review. | a Maker |
| `PENDING_CHECKER` | A Maker has approved it. Waiting for the **second** review. | a Checker |
| `ACCEPTED` | Approved by both. The customer is verified. | — |
| `REJECTED` | Turned down. The customer is told why. | — |

**Two people, always.** The same person may not make both decisions on one case.
This is enforced by the platform — see §3.

**A Maker's approval produces no outcome.** There is no verdict until the Checker
acts. That is not a missing value — it is the shape of the process.

---

## 2. The reviewer's day

### 2.1 Open the queue

The pilot reviewer page is `ekyc-web/public/pilot-review.html` — one HTML file, no
build step. Open it, set the API base URL, and sign in with your staff email and
password.

**The page holds the API key in memory only.** It is gone when you close the tab.
That is deliberate — a credential in the browser's storage outlives the session.

**Your first sign-in may ask you to change your password.** If you were provisioned
through the invitation flow you chose your own password and you will not be asked.
If the platform issued a password for you, you must change it before anything else
works, and the API refuses everything else with `auth.password_change_required`
until you do.

### 2.2 Pick a case

Read the case **before** you decide. The page shows the customer's submitted data,
the risk grade, the automated checks' results and any prior review.

**Filter by branch if you have one.** Use the `branchCode` filter on the case list.
The platform does not do this for you — see §7.

### 2.3 Decide

Press **Approve** or **Reject**.

- **Approve** — you are satisfied the case meets the bank's requirements.
- **Reject** — you need a **reason code**. The page will make you choose one, and
  the API refuses a rejection with no reason code (`review.rejection_requires_reason_code`).

**The reason code is not a formality.** It is what the customer's rejection notice is
built from, and it is what the bank's own reporting is built from. Choose the code
that describes *why you rejected it*, not a generic one. If none of the codes fit,
that is a signal the platform needs a new code — tell the operations lead, who
raises it with the platform team.

**Add a comment** when a decision needs context — the case looks unusual, a document
needed manual checking, a customer has queried something. The comment is stored on
the review and appears in the audit trail. It is not visible to the customer.

### 2.4 What you see next

| What you pressed | What the case does | What you see |
|---|---|---|
| Maker → **Approve** | moves to `PENDING_CHECKER` | `verdict: null` — there is no outcome yet |
| Maker → **Reject** | becomes `REJECTED` | `verdict: null` — the rejection *is* the outcome |
| Checker → **Approve** | becomes `ACCEPTED` | `verdict: "APPROVE"` |
| Checker → **Reject** | becomes `REJECTED` | `verdict: "REJECT"` |

**If your Maker decision was accepted but the page shows no verdict, that is
correct** — you have done the first of two reviews. Someone else must now check it.

### 2.5 If the page refuses you

The page shows the API's refusal verbatim. **It does not decide what you were
allowed to do** — the platform does, and the page shows the answer.

| The refusal | What it means | What to do |
|---|---|---|
| `review.four_eyes_violation` | You already made one of the decisions on this case. | Someone else must make the second one. Do not try again. |
| `review.stale_write` (409) | The case changed while you were reading it. | Reload the case, read it again, and decide on what you now see. |
| `review.illegal_transition` | The case is not in a queue — it is already `ACCEPTED` or `REJECTED`. | Nothing to do. It was decided. |
| `review.case_not_found` (404) | No such case, or it is not your bank's. | Check the case id. |
| `review.rejection_requires_reason_code` | You rejected without choosing a reason. | Choose one and reject again. |
| `review.forbidden_role` (403) | Your account holds no reviewer role. | Tell the operations lead — your account was provisioned wrong. |
| `auth.password_change_required` (403) | You have not changed the password the platform issued. | Change it, then carry on. |

**`review.stale_write` is the one to understand.** It means somebody else changed
the case while you were looking at it — usually another reviewer, or a correction.
Your decision was **not** recorded. Reload and decide again. This is the guard that
stops two reviewers both thinking they decided the same case.

---

## 3. The four-eyes rule — what it means at your desk

**The rule is about PEOPLE, not about roles.**

- You may not make both decisions on the same case.
- **Two people holding the same role is fine.** Two Makers may both act on
  different cases, and two Checkers may both act.
- The rule is enforced by the platform. Your account's role does not exempt you: an
  administrator who makes the Maker decision still cannot make the Checker decision
  on the same case.

**What it looks like in practice:** you approve a case as a Maker, and you cannot
then approve it as a Checker. The refusal is immediate and says so. If you are the
only reviewer on shift and the case is waiting for a Checker, it waits — that is the
control working, not the platform failing. **Escalate it** (§6).

**Why it exists:** a decision made by one person, however senior, is one person's
judgement with nobody checking it. The four-eyes rule is what makes the platform's
"every verdict requires two distinct people" claim true rather than aspirational.

---

## 4. The platform's rules, and what you are not deciding

**The server is the authority.** The review page does not implement the rules — it
renders what the API allows and shows the API's refusals verbatim.

**The rules the platform enforces, and you do not:**

- **Which actions are legal from this status.** The state machine decides. A case
  that is already `ACCEPTED` cannot be decided again.
- **The four-eyes rule.**
- **The stale-write guard.**
- **Who may review at all.**
- **That a rejection carries a reason code.**

**Do not work around a refusal in your own tooling.** If the page disables a button
and the API would have allowed it, do not re-enable it — a second implementation of a
control drifts from the first, and the drift is invisible until it matters.

---

## 5. Service levels

**The pilot's service levels are the bank's to set.** The numbers below are the
platform's **recommended starting point** for a pilot, and they are placeholders
until the bank confirms its own.

| Activity | Target | Measured how |
|---|---|---|
| **Maker review** | within **1 business day** of the case entering `PENDING_MAKER` | the case's status history |
| **Checker review** | within **1 business day** of the case entering `PENDING_CHECKER` | the case's status history |
| **Customer journey expiry** | the session expires after **24 hours** | `expiresAt` on the session |
| **Case ageing — amber** | the case has waited **1 business day** | the queue's ordering |
| **Case ageing — red** | the case has waited **2 business days** | escalate (§6) |
| **Webhook delivery** | within **1 minute** of the decision | the bank's own receiver logs |
| **API availability** | **99.5%** during pilot business hours | the platform's own metrics |

**On the case ageing thresholds.** They are not decoration — they are what the
operations lead watches, and they are what triggers an escalation. A case that has
waited two business days is not a case that is being worked; it is a case that has
stopped.

**On the webhook delivery target.** It is a *delivery* target, not a *processing*
target. The platform delivers; how quickly your systems turn it into a customer
decision is yours.

**The business-hours and timezone definitions are the bank's.** "One business day"
means one working day in the bank's own timezone, excluding the bank's own public
holidays. Set them before the pilot starts, not during.

---

## 6. When something is stuck

### The escalation path

| Level | Who | For what | Response |
|---|---|---|---|
| **L1** | the reviewer's team lead | a case that has aged past the red threshold; a refusal that looks wrong | same business day |
| **L2** | the bank's operations lead | a case that has waited **3 business days**; a systemic issue (the queue is not moving at all) | within 1 business day |
| **L3** | the platform team | anything the bank cannot resolve: a platform error, a webhook that never arrived, a case in a state nobody expected | via the bank's technical contact |

### Before you escalate — check these

1. **Is it a stale write?** `review.stale_write` — reload and decide again. This is
   the most common cause and it resolves in seconds.
2. **Is it the four-eyes rule?** `review.four_eyes_violation` — the second decision
   needs a **different person**. Not a different account of the same person.
3. **Is it a role problem?** `review.forbidden_role` — your account has no reviewer
   role. L1, immediately: your account was provisioned wrong.
4. **Is it a password problem?** `auth.password_change_required` — change your
   password.
5. **Is the case actually in a queue?** `review.illegal_transition` means it is
   already decided. Nothing to do.

### When you escalate, include these

- The **case id** (`applicationId`).
- The **`requestId`** from the response. The platform team can find the exact
  request with it.
- The **`error.code`** — `review.four_eyes_violation`, not "it said no".
- What you **expected** and what **happened**.
- Whether it **reproduces** on another case.

### The platform team's response

A request that carries the `requestId` is usually answerable in one round trip.
A request without it usually costs a round trip on its own. **Quote it.**

---

## 7. Branch separation — what you have to do that the platform does not

**Read this before you assume a reviewer sees only their branch's cases.**

**Branch binding is not built.** There is no branch on your account and no branch
claim in your token. The `branch_code` on a case is a **label on the case**, not a
binding on you.

**So a reviewer currently sees ALL of their bank's cases, not just their branch's.**
The platform will let a Branch A reviewer decide a Branch B case.

**What this means for you:**

1. **Work your branch.** The staffing matrix's "covers" column is a work-allocation
   instruction, and it is currently the only thing enforcing branch separation.
   The platform will not stop you from working another branch's case — the rule is
   yours to keep.
2. **Filter the list by branch** so the queue you see is your branch's. Use the
   `branchCode` filter on the case list.
3. **If the volume makes this untenable, say so.** That is the trigger for the
   platform team to build the binding. Give them real numbers — cases per reviewer
   per day — rather than an estimate.

**What this is not:** a data leak. The **tenant** boundary is intact — a reviewer at
one bank cannot see another bank's cases at all. This is a separation of *work* within
one bank, not a separation of *data between banks*.

---

## 8. Escalating a case without deciding it — REFER, REQUEST_INFO, ESCALATE

**A reviewer may act on a case without deciding it.** These three actions leave the
case where it is and record that a human has raised it:

| Action | What it means | Where the case goes |
|---|---|---|
| `REFER` | I am referring this to someone else — a specialist, another team. | stays in its queue |
| `REQUEST_INFO` | I need more information before I can decide. | stays in its queue |
| `ESCALATE` | I am raising this for a decision above my level. | stays in its queue |

**None of them produce a verdict**, and none of them end the case. The response
carries `verdict: null` and `decisionSource: null`, which is correct — there is no
outcome yet.

**A Checker who REFERs has not rejected the case.** A common and expensive
misreading is to treat a referral as a rejection and tell the customer. It is not
one: the case is still open, and it will still be decided.

> **The pilot review page does not currently offer these three actions.** The API
> supports them, and they are tested, but the page's buttons are Approve and Reject
> only. **Until the page is extended, a referral is done by escalating to the
> operations lead (L1) rather than by pressing a button.** The platform team can
> extend the page if the pilot needs it — raise it.

---

## 9. Corrections — a decision you want to revisit

**If you acted on a case and want that act revisited, that is a correction, and it
is a different act from a decision.** PRD §9.2: *"Only reviewers may correct their own
decisions."*

**The correction rules the platform holds:**

- A **Maker** who corrects goes to the **Checker** queue.
- A **Checker** who corrects goes to the **Maker** queue.
- A correction **never** sets a verdict on its own.
- The person who corrected **may not then act on that case again** — so the case
  cannot be decided by the person whose judgement was just overturned.

**The correction path is not exposed over HTTP yet.** `CorrectionService` is
implemented and tested at the service level, but there is no route for it, and the
review page has no button for it.

**So today, a correction is a conversation, not an action.** Raise it with the
operations lead (L1), who raises it with the platform team. **Do not work around it**
by asking the platform team to flip a case's status by hand — that produces a
decision trail that says something the human did not actually do, and the trail is
what the bank's audit asks for.

---

## 10. The audit trail — what the bank can show afterwards

Every decision is recorded, and the record is the bank's:

```bash
curl -sS http://localhost:8080/api/v1/kyc-records/<applicationId> \
  -H "X-API-Key: $API_KEY"
```

The record carries:

- **Every review** — who acted, in which queue, what they did, the reason code, the
  comment, and when.
- **The final verdict** — the verdict, **both** parties (the maker and the checker),
  and the decision source.
- **The case events** — the status history.

**What the trail proves:**

- **The two parties are different people.** The verdict names the maker and the
  checker, and the platform refuses the case if they are the same person.
- **Who acted, and when.** The actor is taken from the staff token — never from a
  request field — so it is the credential that acted, not something the caller
  chose.
- **Every configuration change.** `GET /dashboard/v1/client/audit-trail` records
  every change to the bank's configuration, with the actor and the time.

**What the trail does not prove:** branch separation. The trail records the person
and the queue, not the branch the person was assigned to — because that assignment
does not exist in the data model yet (§7).

---

## 11. The daily checklist

**For a reviewer:**

- ☐ Sign in; change your password if asked.
- ☐ Open the queue; filter to your branch.
- ☐ Work the cases that have aged furthest.
- ☐ Every rejection carries a reason code.
- ☐ Any case that looks stuck goes to L1 the same day.

**For the operations lead:**

- ☐ Check the case-ageing report against the amber and red thresholds.
- ☐ Check that no case has been waiting more than 2 business days.
- ☐ Escalate anything at 3 business days to L2.
- ☐ Review the reason codes being used — a code that keeps appearing is usually a
  step or a document type that needs attention, and that is a finding for the
  platform team, not a reviewer problem.
- ☐ Confirm the webhook receiver is still healthy (deliveries arriving, signature
  rejections near zero).

---

## 12. What is not covered by this procedure

Named, so that nothing here reads as a guarantee it is not:

| Not covered | Why | Where it is handled |
|---|---|---|
| **The customer's journey** | the customer-facing flow is the hosted flow's, and the bank's engineers own their own UI | the integration guide, §4 and §8 |
| **Branch binding** | not built | §7, and the staffing matrix §7 |
| **Corrections over HTTP** | the service exists; the route does not | §9 |
| **The platform administrator's re-open** | a re-open is an *intervention*, not a decision, and it has its own audit semantics and its own route | the platform team |
| **Comment threads** | a comment is part of a decision and is stored on the review row; `workflow.case_comments` exists but no route exposes threads | the platform team |
| **Email to the customer** | the platform has no email provider wired up yet | the platform team (task 10.4) |
| **A maker's REFER as a button** | the API supports it; the pilot page does not | §8 |
