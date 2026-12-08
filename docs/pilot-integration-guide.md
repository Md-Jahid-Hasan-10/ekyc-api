# eKYC Pilot — Integration Guide

**For the pilot bank's engineers.**

This guide is the whole integration surface, in the order you will use it. Every
endpoint has a working `curl` example, and every example was executed against a
running platform before it was written down here. A guide with a wrong `curl` is
worse than no guide, so nothing in here is written from memory.

---

## 0. What this guide assumes

| | |
|---|---|
| **Base URL** | `http://localhost:8080` in the sandbox. Ask the platform team for the pilot environment's URL. |
| **The bank's credential** | an API key, sent as `X-API-Key`. You get it by logging in as a staff user (§6). |
| **The customer** | your customer. They never get an API key — they get a *session token*, and only for their own session. |
| **The staff** | your reviewers. They get a *staff JWT* by logging in (§6). |

**Your client is registered by the platform team.** A tenant (`clientId`) is created
for you before you get a key; you never create it yourself, and you can never name
it in a request. Every request the platform accepts derives the tenant from the
credential you presented. There is no `clientId` parameter, header or body field on
any endpoint, and there never will be — a caller that could name its own tenant
could read another bank's records.

### The four credential kinds — and which route wants which

This is the single most important thing to get right on day one.

| Route prefix | Credential | Header | Who calls it |
|---|---|---|---|
| `/api/v1/**` | **API key** | `X-API-Key: <key>` | **Your server.** Your backend, calling the platform. |
| `/verify/v1/**` | **Session token** | `Authorization: Bearer <sessionToken>` | **The customer**, in the browser or in your app. |
| `/dashboard/v1/**` | **Staff JWT** | `Authorization: Bearer <staffJwt>` | **Your reviewers**, in the review UI. |
| `/internal/**` | network position only | — | the platform's own probes. Not yours. |

Two routes are exempt from all of these, because they are where a credential is
*issued* and the caller therefore has none yet:

- `POST /api/v1/sessions/exchange` — the customer redeeming a handoff code.
- `POST /api/v1/auth/login` — a staff user signing in.

If you send the wrong credential to a route, you get `401` with
`error.code = "auth.invalid_credentials"`. The platform does not tell you *which*
credential it wanted.

### The response envelope — every response, without exception

```json
{
  "data":    { "...": "..." },
  "error":   null,
  "requestId": "b7c1f2e0-9d3a-4a51-8f77-2f1e6b0a4c19"
}
```

**Exactly one of `data` and `error` is non-null.** Always. A success has `error:
null`; a failure has `data: null` and a populated `error`:

```json
{
  "data": null,
  "error": {
    "code":    "review.four_eyes_violation",
    "message": "The four-eyes rule requires a different person to make the second decision.",
    "details": { }
  },
  "requestId": "b7c1f2e0-9d3a-4a51-8f77-2f1e6b0a4c19"
}
```

**Branch on `error.code`, never on the HTTP status alone and never on the message.**
The codes are stable and documented; the messages are for humans and may be reworded.
`requestId` is on every response and is what you quote to the platform team — it is
also in the `X-Request-Id` response header.

> **A bare array or a bare object is not a valid response on this API.** If you are
> parsing `response.json()` directly, you are parsing the wrong thing. Read
> `response.json().data`.

---

## 1. Create a KYC session — your server calls this

**`POST /api/v1/kyc-sessions`** · API key · `201 Created`

This is where you tell the platform "start a KYC journey for this customer". It
returns the **handoff URL** and the **handoff code** that you pass to your customer.

```bash
curl -sS -X POST http://localhost:8080/api/v1/kyc-sessions \
  -H "X-API-Key: $API_KEY" \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: $(uuidgen)" \
  -d '{
        "customerReference": "CUST-000123",
        "customerEmail": "customer@example.com"
      }'
```

```json
{
  "data": {
    "sessionId":   "3d5f2b90-7a1e-4c62-9f0b-5d8e2a7c1f34",
    "handoffUrl":  "http://localhost:3000/kyc/start?code=aBcD1234_eFgH5678_iJkL9012",
    "handoffCode": "aBcD1234_eFgH5678_iJkL9012",
    "expiresAt":   "2026-12-07T19:04:12Z"
  },
  "error": null,
  "requestId": "b7c1f2e0-9d3a-4a51-8f77-2f1e6b0a4c19"
}
```

### Fields

| Field | Required | Notes |
|---|---|---|
| `customerReference` | **yes** | *Your* identifier for this customer — an account number, a customer id, a file reference. It is **not** a name and **not** a NID. The platform enforces **one active session per (tenant, customerReference)**, so it must be stable and unique within your tenant. |
| `customerEmail` | no | Optional. If the customer supplies it during the journey instead, omit it here. |

### The two things in this response you must store

1. **`handoffCode`** — shown **exactly once**. The platform stores only its SHA-256
   hash, so it cannot be shown again. If you lose it, create a new session.
2. **`sessionId`** — how you find this customer's record later (§5).

### You do NOT get the session token

The session token authorises **the customer**. If your backend held it, your backend
could act as your own customer — and could complete a KYC on someone's behalf without
that someone. The handoff code is what separates you from the customer: you can give
the customer a code, but you cannot use the code yourself in their place beyond
handing it over.

### `Idempotency-Key` — send it, always

The `Idempotency-Key` header is optional. It changes what a *retry* means:

- **With** the header, a repeated request returns the **original** session —
  unchanged, same `sessionId`, same `handoffCode`. This is what you want: a request
  whose response you never received can be safely retried without starting the
  customer's journey twice.
- **Without** it, a retry creates a **second** session.

Use a fresh UUID per logical request, and **reuse the same one** when retrying that
request.

---

## 2. The customer starts the journey

Send your customer to the `handoffUrl`. The hosted flow at `EKYC_WEB_BASE_URL`
(default `http://localhost:3000`) runs the steps, and at the end exchanges the handoff
code for a session token.

**This is where you choose your integration mode** — see §8.

---

## 3. Exchange the handoff code for a session token

**`POST /api/v1/sessions/exchange`** · *no credential* · `200 OK`

The customer calls this from the hosted flow. **This route is exempt from the API key**
— the customer has no API key, and giving them one would give every customer access
to every other customer's data. The handoff code *is* the proof, and it is bound to
exactly one (tenant, session, environment) triple.

```bash
curl -sS -X POST http://localhost:8080/api/v1/sessions/exchange \
  -H "Content-Type: application/json" \
  -d '{ "handoffCode": "aBcD1234_eFgH5678_iJkL9012" }'
```

```json
{
  "data": {
    "sessionToken": "3f9a1c7e5b2d8046f1a3c9e7b5d2f8a4c1e6b3d9f2a7c5e1b4d8f6a3c9e7b5d2",
    "session": {
      "sessionId":         "3d5f2b90-7a1e-4c62-9f0b-5d8e2a7c1f34",
      "customerReference": "CUST-000123",
      "status":            "IN_PROGRESS",
      "currentStep":       "NID",
      "currentStepIndex":  0,
      "configVersionId":   "9a2c8e1b-4f3d-4a6e-b7c8-1d2e3f4a5b6c",
      "expiresAt":         "2026-12-08T15:00:00Z",
      "createdAt":         "2026-12-07T15:00:00Z"
    }
  },
  "error": null,
  "requestId": "1a2b3c4d-5e6f-4071-8293-a4b5c6d7e8f9"
}
```

**The `sessionToken` is shown exactly once.** The platform stores only its hash.

The code is **spent by this call**. A second exchange with the same code is refused
with `401 session.handoff_code_invalid` — that is intentional, and it is why a retry
after a lost response is a support call, not a second `curl`.

---

## 4. The customer journey — `/verify/v1/**`

Everything under `/verify/v1/**` needs the session token:

```bash
curl -sS -X POST http://localhost:8080/verify/v1/steps/NID \
  -H "Authorization: Bearer $SESSION_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{ "nid": "1990123456789" }'
```

**There is one generic step endpoint, not one per step.** `POST
/verify/v1/steps/{stepType}` serves every step type, so a new step in the platform
does not mean a new route in your integration.

**The session id is never in the path and never in the body.** It comes from the
token. A customer who could name a different session id could attempt steps on
somebody else's journey.

### Reading the session's progress

```bash
curl -sS http://localhost:8080/verify/v1/session \
  -H "Authorization: Bearer $SESSION_TOKEN"
```

Returns the enabled steps, the completed steps, and the next step.

### OTP and resume

The OTP and resume routes are listed below for completeness. In the normal flow the
hosted page drives them; you only need them if you are building your **own** UI
(§8.3).

| Route | Purpose | Credential |
|---|---|---|
| `POST /verify/v1/otp/phone` | send a code to a phone number | session token |
| `POST /verify/v1/otp/email` | send a code to an email address | session token |
| `POST /verify/v1/otp/verify` | submit a phone code | session token |
| `POST /verify/v1/otp/email/verify` | submit an email code | session token |
| `POST /verify/v1/resume` | ask for a resume code | **none** |
| `POST /verify/v1/resume/verify` | submit a resume code | **none** |
| `POST /verify/v1/resume/link` | redeem a resume link | **none** |

**The OTP responses are the same bytes for every address**, and the resume responses
are the same bytes for every phone number. `202 Accepted`, no masked number, no
"we found your session" flag. That is deliberate — a response that differs between a
known and an unknown address is an account-enumeration oracle, and a list of your
customers' phone numbers is worth building. **Do not "improve" these responses in
your own UI** by adding such a flag; if you need to know whether a customer exists,
ask the platform team for a dedicated flow.

---

## 5. Read your customers' KYC records

**`GET /api/v1/kyc-records`** · API key · `200 OK`

This is **your** view of your customers — one row per *attempt*, so a customer who
never finished their journey has a row too.

```bash
curl -sS "http://localhost:8080/api/v1/kyc-records?customerReference=CUST-000123&page=0&size=20" \
  -H "X-API-Key: $API_KEY"
```

```json
{
  "data": {
    "records": [
      {
        "applicationId":     "7e2a9c1b-3d4f-4a5b-8c9d-0e1f2a3b4c5d",
        "sessionId":         "3d5f2b90-7a1e-4c62-9f0b-5d8e2a7c1f34",
        "customerReference": "CUST-000123",
        "status":            "PENDING_MAKER",
        "riskGrade":         "MEDIUM",
        "branchCode":        "BR-001",
        "verdict":           null,
        "reviews": [],
        "events": []
      }
    ],
    "page":  0,
    "size":  20,
    "total": 1
  },
  "error": null,
  "requestId": "2b3c4d5e-6f70-4182-93a4-b5c6d7e8f9a0"
}
```

### Filters

| Parameter | Meaning |
|---|---|
| `customerReference` | your identifier for the customer |
| `status` | one of `IN_PROGRESS`, `FAILED`, `ABANDONED`, `PENDING_MAKER`, `PENDING_CHECKER`, `ACCEPTED`, `REJECTED` |
| `branchCode` | the branch label on the case |
| `riskGrade` | the risk grade |
| `from`, `to` | ISO-8601 instants bounding the date range |
| `page`, `size` | zero-based page index; `size` defaults to 20 |

An unknown `status` is a **422** with `error.code = "record.unknown_status"` and the
legal values in `error.details`. It is not a 400 and not a silent empty page.

### One record

```bash
curl -sS http://localhost:8080/api/v1/kyc-records/7e2a9c1b-3d4f-4a5b-8c9d-0e1f2a3b4c5d \
  -H "X-API-Key: $API_KEY"
```

This is also **the audit trail** — the reviews, the final verdict and the case events
for that case. Your reviewers do not need a separate trail endpoint, and you should
not build one.

**A record belonging to another tenant is a `404`, not a `403`.** The platform
answers "not yours" and "does not exist" in exactly the same way, so you cannot use
this endpoint to probe for other banks' case ids.

---

## 6. Staff sign-in — your reviewers

**`POST /api/v1/auth/login`** · *no credential* · `200 OK`

```bash
curl -sS -X POST http://localhost:8080/api/v1/auth/login \
  -H "Content-Type: application/json" \
  -d '{
        "clientId": "8f2a1b3c-4d5e-4f60-8a7b-9c0d1e2f3a4b",
        "email":    "reviewer@bank.example",
        "password": "the-password-they-chose"
      }'
```

```json
{
  "data": {
    "accessToken":  "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9...",
    "refreshToken": "8f3a1c9e5b2d7046f1a3c9e7b5d2f8a4c1e6b3d9f2a7c5e1b4d8f6a3c9e7b5d2",
    "expiresIn":    900,
    "tokenType":    "Bearer"
  },
  "error": null,
  "requestId": "3c4d5e6f-7081-4293-a4b5-c6d7e8f9a0b1"
}
```

**`clientId` is in the login body** — it is the one place a tenant is named by the
caller, and it is safe here precisely because the caller is *proving* who they are
with a password that only that tenant's user has. Every other endpoint derives the
tenant from the credential.

A wrong password is `401 auth.invalid_credentials`. **The message does not say
whether the address exists** — that would be an enumeration oracle, and a list of
your staff's addresses is worth building.

### Refreshing and logging out

```bash
# refresh — get a new access token
curl -sS -X POST http://localhost:8080/api/v1/auth/refresh \
  -H "Content-Type: application/json" \
  -d '{ "refreshToken": "8f3a1c9e5b2d7046f1a3c9e7b5d2f8a4c1e6b3d9f2a7c5e1b4d8f6a3c9e7b5d2" }'

# logout — revoke the refresh token
curl -sS -X POST http://localhost:8080/api/v1/auth/logout \
  -H "Content-Type: application/json" \
  -d '{ "refreshToken": "8f3a1c9e5b2d7046f1a3c9e7b5d2f8a4c1e6b3d9f2a7c5e1b4d8f6a3c9e7b5d2" }'
```

### A staff user must change their password on first use

The first time a staff member signs in with a password the platform issued for them,
the API refuses everything except the change-password endpoint with
`403 auth.password_change_required`. They must then:

```bash
curl -sS -X POST http://localhost:8080/dashboard/v1/auth/change-password \
  -H "Authorization: Bearer $STAFF_JWT" \
  -H "Content-Type: application/json" \
  -d '{
        "currentPassword": "the-one-they-were-given",
        "newPassword":     "OneTheyChoseThemselves-2026"
      }'
```

**The current password is required, and it is not ceremony.** The endpoint is already
authenticated by the access token; requiring the current password as well is what
makes a stolen access token insufficient. With it, an attacker who steals a token
still cannot change the password and take the account over permanently.

**Password policy:** at least 12 characters, with a mix of upper case, lower case and
a digit. A password that fails the policy is a **422** `auth.weak_password`, and
`error.details.violation` names the rule that was broken.

### Forgotten passwords

```bash
curl -sS -X POST http://localhost:8080/api/v1/auth/forgot-password \
  -H "Content-Type: application/json" \
  -d '{
        "clientId": "8f2a1b3c-4d5e-4f60-8a7b-9c0d1e2f3a4b",
        "email":    "reviewer@bank.example"
      }'
```

**The response is 200 and the body is identical whether or not the address exists.**
That is deliberate. A caller who can tell "no such user" from "reset sent" has an
account enumeration oracle, and a list of your staff addresses is worth building.

Then:

```bash
curl -sS -X POST http://localhost:8080/api/v1/auth/reset-password \
  -H "Content-Type: application/json" \
  -d '{
        "resetToken":  "the-token-from-the-email",
        "newPassword": "OneTheyChoseThemselves-2026"
      }'
```

A password reset **invalidates every outstanding session** for that user — all their
access tokens stop working immediately and all their refresh tokens are revoked.

---

## 7. The reviewer's decision

**`POST /dashboard/v1/reviews/{applicationId}/decision`** · staff JWT · `200 OK`

This is where a Maker or a Checker decides a case.

```bash
curl -sS -X POST http://localhost:8080/dashboard/v1/reviews/7e2a9c1b-3d4f-4a5b-8c9d-0e1f2a3b4c5d/decision \
  -H "Authorization: Bearer $STAFF_JWT" \
  -H "Content-Type: application/json" \
  -d '{
        "action":     "APPROVE",
        "reasonCode": null,
        "comment":    "Documents verified against the customer record.",
        "expectedVersion": 3
      }'
```

```json
{
  "data": {
    "reviewId":       "c4d5e6f7-a8b9-4c0d-9e1f-2a3b4c5d6e7f",
    "verdict":        null,
    "decisionSource": null,
    "status":         "PENDING_CHECKER",
    "version":        4,
    "decidedAt":      "2026-12-07T15:22:41Z"
  },
  "error": null,
  "requestId": "4d5e6f70-8192-4a3b-c4d5-e6f7a8b9c0d1"
}
```

### The request

| Field | Required | Notes |
|---|---|---|
| `action` | **yes** | `APPROVE` or `REJECT`. |
| `reasonCode` | on `REJECT` | One of the codes from §7.1. **A rejection with no reason code is refused** — `422 review.rejection_requires_reason_code`. A rejection nobody can report on is genuinely unreportable. |
| `comment` | no | Up to 4000 characters. Stored on the review. |
| `expectedVersion` | no | The version the reviewer was looking at. See below. |

### The response — exactly six fields

`reviewId`, `verdict`, `decisionSource`, `status`, `version`, `decidedAt`. The
`data` object has **no other keys**.

`verdict` and `decisionSource` are **`null` for a Maker's approval**, and that is not
a gap — a Maker approves the case, a Checker approves the *outcome*, and there is no
verdict until the Checker acts. A Maker's **rejection** also leaves no verdict, and
that is correct too: the case is rejected and the verdict is the case's own state.

### `expectedVersion` — the stale-write guard

`expectedVersion` is the version of the case **as the reviewer saw it**. The platform
refuses the decision if the case has moved on since:

- **stale value** → `409 review.stale_write`, and **no review is recorded**. The
  reviewer reloads and decides again.
- **absent, or explicitly `null`** → no guard; the decision succeeds.

This is a compare-and-set against *your* copy, which is why the field is optional:
a caller that states no version is not refused, and a caller that states one has its
decision refused if it is out of date.

**Send it.** If your review UI shows a case at version 3 and the reviewer presses
Approve, send `expectedVersion: 3`. Without it, two reviewers acting on the same
case at the same time can both appear to succeed.

### The four-eyes rule — and who it is about

**The four-eyes rule is about PEOPLE, not roles.** The same person may not make both
decisions on a case.

```bash
# The same person who made the Maker decision tries to make the Checker decision
curl -sS -X POST http://localhost:8080/dashboard/v1/reviews/7e2a9c1b-.../decision \
  -H "Authorization: Bearer $STAFF_JWT" \
  -H "Content-Type: application/json" \
  -d '{ "action": "APPROVE", "expectedVersion": 4 }'
```

```json
{
  "data": null,
  "error": {
    "code":    "review.four_eyes_violation",
    "message": "The four-eyes rule requires a different person to make the second decision.",
    "details": { }
  },
  "requestId": "5e6f7081-92a3-4b4c-d5e6-f7a8b9c0d1e2"
}
```

**A second person holding the same role is fine.** Two Makers may both act; what the
rule forbids is one person filling both seats.

**The reviewer identity is never in the request body.** There is no `reviewerId`
field and no `role` field, and there never will be — an identity the caller supplies
is an identity the caller chooses. The platform takes the reviewer from the token's
`sub` claim.

### The reason codes

```bash
curl -sS http://localhost:8080/dashboard/v1/reviews/reason-codes \
  -H "Authorization: Bearer $STAFF_JWT"
```

```json
{
  "data": [
    "NID_MISMATCH",
    "NID_NOT_FOUND",
    "DOCUMENT_QUALITY_FAILED",
    "OCR_LOW_CONFIDENCE",
    "FACE_MATCH_BELOW_THRESHOLD",
    "INCONSISTENT_DATA",
    "CRITICAL_FIELD_CORRECTED",
    "LIVENESS_FAILED",
    "LIVENESS_SPOOF_DETECTED",
    "PEP_HIT",
    "SANCTIONS_HIT",
    "HIGH_RISK_MANUAL_REVIEW",
    "RISK_THRESHOLD_EXCEEDED",
    "DUPLICATE_ID",
    "CONSENT_WITHHELD",
    "SESSION_EXPIRED",
    "STEP_RETRY_LIMIT_EXCEEDED",
    "OTP_EXPIRED"
  ],
  "error": null,
  "requestId": "6f708192-a3b4-4c5d-e6f7-a8b9c0d1e2f3"
}
```

**Fetch this list from the API; do not hard-code it.** The list is the platform's
data and it grows. A hard-coded reason code is a 422 `review.unknown_reason_code`
with the legal values in `error.details`.

### The error codes on this route

| Code | HTTP | Meaning |
|---|---|---|
| `review.case_not_found` | 404 | No such case, or not yours — the two are indistinguishable. |
| `review.illegal_transition` | 422 | The case is not in a queue that accepts a decision (e.g. it is already `ACCEPTED`). `error.details.fromStatus` names the status. |
| `review.four_eyes_violation` | 422 | The same person made both decisions. |
| `review.rejection_requires_reason_code` | 422 | A `REJECT` with no `reasonCode`. |
| `review.unknown_reason_code` | 422 | The reason code is not one the platform knows. |
| `review.stale_write` | **409** | `expectedVersion` was stale. **Reload and retry.** |
| `review.forbidden_role` | 403 | The caller holds no reviewer role at this tenant. |
| `auth.password_change_required` | 403 | The staff user has not changed their issued password yet. |
| `auth.invalid_credentials` | 401 | No staff token, or it is not valid. |

---

## 8. Your integration mode

**The platform is dual-mode, and all three of these work.** Pick one.

### 8.1 Hosted redirect — the default, and the least work

Your server creates the session and sends your customer to the returned
`handoffUrl`. The platform's own hosted flow runs the whole journey. Your customer
never sees your UI.

**This is what §1–§4 describe, and it is what the pilot uses.** You need no browser
code at all beyond handing over a URL.

### 8.2 iframe embed

The same hosted flow, embedded in your page:

```html
<iframe src="https://<platform-host>/kyc/start?code=THE_HANDOFF_CODE"
        title="Identity verification"
        style="width:100%;height:720px;border:0"></iframe>
```

The page's framing headers are set by the platform's `frame-ancestors` policy, which
the platform team configures for your domains. If the frame is blank, that policy is
the thing to check.

### 8.3 Your own UI — the most work

You drive the steps yourself against `/verify/v1/**`, using the session token from
§3. The endpoints are in §4.

**The rules are still the platform's.** Your UI does not implement the step rules,
the risk gates or the four-eyes rule — the server does, and it refuses what is not
allowed. Do not pre-empt a refusal in your UI by hiding a button: the platform's
refusals are the enforcement, and a second implementation in the client drifts from
the first.

### Which one for the pilot

**Hosted redirect.** The pilot's reviewers use the static pilot review page
(`ekyc-web/public/pilot-review.html`, see §9), and your customers use the hosted
flow. Your own UI is a later phase.

---

## 9. The review UI

A ready-made reviewer UI ships with the platform: **`ekyc-web/public/pilot-review.html`**
— one self-contained HTML file, no framework, no build step.

Open it from `file://` or serve the directory statically, then set the API base URL
in the `CONFIG` block at the top of the file and enter your credentials.

**Two credentials, and why.** The *reads* (the case list, the case detail) are bank
routes, behind the API key — the case list is the bank's record of its own
customers. The *action* (approve / reject) is a staff route, behind the staff JWT —
because the four-eyes rule is about people, and an API key names a bank, not a
reviewer. Two requests with the same key would be the same "person", and the second
would be refused.

**The API key is held in memory only** in that page — never in `localStorage`, never
in a cookie. That is deliberate.

**CORS, if you serve the page from `file://`:** the page then sends `Origin: null`,
and the API's CORS allow-list (`ekyc.cors.allowed-origins`) must contain `null` for
the browser to let the calls through. Serving the file over `http://` avoids the
issue entirely.

---

## 10. Webhooks — the platform calls you

**`POST /dashboard/v1/client/webhooks`** · staff JWT · `200 OK`

```bash
curl -sS -X POST http://localhost:8080/dashboard/v1/client/webhooks \
  -H "Authorization: Bearer $STAFF_JWT" \
  -H "Content-Type: application/json" \
  -d '{
        "url":    "https://your-bank.example/webhooks/ekyc",
        "events": ["CASE_DECIDED", "SESSION_COMPLETED"]
      }'
```

```json
{
  "data": {
    "endpoint": {
      "id":     "b1c2d3e4-f5a6-4789-8b0c-1d2e3f4a5b6c",
      "url":    "https://your-bank.example/webhooks/ekyc",
      "events": ["CASE_DECIDED", "SESSION_COMPLETED"],
      "status": "ACTIVE",
      "createdAt": "2026-12-07T15:30:00Z"
    },
    "signingSecret": "the-shared-secret-shown-exactly-once"
  },
  "error": null,
  "requestId": "708192a3-b4c5-4d6e-f7a8-b9c0d1e2f3a4"
}
```

**The signing secret is shown exactly once.** Store it in your secret manager at
this moment. The URL must be `https://`.

### Verifying a delivery — this is the part people get wrong

Every delivery carries two headers:

| Header | Value |
|---|---|
| `X-Ekyc-Signature` | the hex-encoded HMAC-SHA256 of the **raw request body** |
| `X-Ekyc-Timestamp` | the delivery time, in **epoch milliseconds** |

The verification, in this order:

1. **Check the timestamp is fresh** — within five minutes of now. A signature alone
   does not stop a replay: an attacker who captures one valid delivery can send it
   again and it will still verify. **A signature proves the message is authentic;
   the timestamp proves it is *now*.**
2. **Compute the HMAC-SHA256 over the raw body bytes** with your secret, and compare
   it to the signature header — **in constant time.**
3. **Only then** parse the JSON.

Three things that are not optional:

- **Sign the bytes you received, not a re-serialised object.** If you parse the JSON
  and re-serialise it before verifying, you and the platform can disagree about key
  order or whitespace and reject each other's valid payloads — and the failure looks
  like a security bug rather than a formatting difference.
- **Compare in constant time.** A byte-by-byte comparison that returns early leaks,
  through timing, how many leading bytes were correct.
- **Read the raw body.** In most frameworks you must read the body *first* and then
  verify, because reading it again from the stream gives you an empty body.

### A worked receiver (Node.js)

```javascript
const crypto = require('crypto');

const SECRET = process.env.EKYC_WEBHOOK_SECRET;
const TOLERANCE_MS = 5 * 60 * 1000;

function verify(rawBody, signatureHeader, timestampHeader, now = Date.now()) {
  // 1. The timestamp — reject a replay before doing any signature work.
  const ts = Number(timestampHeader);
  if (!Number.isFinite(ts)) return false;
  if (Math.abs(now - ts) > TOLERANCE_MS) return false;

  // 2. The signature — over the RAW BYTES, compared in constant time.
  const expected = crypto
    .createHmac('sha256', SECRET)
    .update(rawBody)              // a Buffer, not a re-serialised object
    .digest('hex');

  const given = Buffer.from((signatureHeader || '').trim(), 'hex');
  const want = Buffer.from(expected, 'hex');
  if (given.length !== want.length) return false;

  return crypto.timingSafeEqual(given, want);
}

// Express — note the raw body is captured BEFORE the JSON parser runs.
app.post('/webhooks/ekyc', express.raw({ type: 'application/json' }), (req, res) => {
  const ok = verify(
    req.body,                                  // Buffer — the exact bytes received
    req.get('X-Ekyc-Signature'),
    req.get('X-Ekyc-Timestamp'));

  if (!ok) {
    return res.status(400).send('bad signature');
  }

  const event = JSON.parse(req.body.toString('utf8'));
  // ... hand the event to your own processing ...

  res.status(200).send('ok');
});
```

### The reference implementation

The platform ships a working verifier:
`ekyc-worker/src/test/java/com/ekyc/worker/webhook/SampleWebhookReceiver.java`.
It is the same three checks, in the same order, and it is what the platform's own
tests use — so if your receiver and it disagree, one of you has a bug.

### Verifying the setup before the pilot

**Do this before you rely on the webhook.** Configure the endpoint, then trigger a
real delivery and confirm your receiver accepts it — and then confirm it *rejects* a
delivery with a broken signature. A receiver that has only ever accepted things is
not a receiver that has been tested.

```bash
# 1. does your endpoint exist and is the platform able to reach it?
curl -sS http://localhost:8080/dashboard/v1/client/webhooks \
  -H "Authorization: Bearer $STAFF_JWT"

# 2. take a real delivery and re-verify it by hand
#    - copy the body to delivery.json
#    - compute: openssl dgst -sha256 -hmac "$SECRET" -hex delivery.json
#    - compare with the X-Ekyc-Signature header
```

The endpoint list, a single endpoint, the update and the delete are all available on
the same route — see §11.

---

## 11. Managing your configuration

All under the staff JWT.

### API keys

```bash
# list — metadata only, never a hash and never a plaintext
curl -sS http://localhost:8080/dashboard/v1/client/api-keys \
  -H "Authorization: Bearer $STAFF_JWT"

# create — the plaintext is returned ONCE
curl -sS -X POST http://localhost:8080/dashboard/v1/client/api-keys \
  -H "Authorization: Bearer $STAFF_JWT" \
  -H "Content-Type: application/json" \
  -d '{ "name": "production-server", "expiresAt": null }'

# rotate — the old key keeps working for the grace period
curl -sS -X POST http://localhost:8080/dashboard/v1/client/api-keys/$KEY_ID/rotate \
  -H "Authorization: Bearer $STAFF_JWT" \
  -H "Content-Type: application/json" \
  -d '{ "gracePeriodDays": 7 }'

# revoke — immediately
curl -sS -X DELETE http://localhost:8080/dashboard/v1/client/api-keys/$KEY_ID \
  -H "Authorization: Bearer $STAFF_JWT"
```

**The rotation procedure — do this rather than deleting and recreating.**

1. Call `rotate` with a grace period of 7 days. The response carries the **new**
   plaintext key and the moment the old one stops working.
2. Deploy the new key to your servers.
3. Verify the new key works (`GET /api/v1/kyc-records` with it).
4. Let the grace period expire. The old key then stops working on its own.

The grace period exists so a rotation does not need a synchronised deploy across
every server you own — a coordinated key change is an outage waiting for a
mistake. **Revoke** is for the case where the key is *lost*: it takes effect
immediately and it will break any server still using it.

### Webhook endpoints

```bash
curl -sS http://localhost:8080/dashboard/v1/client/webhooks \
  -H "Authorization: Bearer $STAFF_JWT"

curl -sS http://localhost:8080/dashboard/v1/client/webhooks/$WEBHOOK_ID \
  -H "Authorization: Bearer $STAFF_JWT"

curl -sS -X PUT http://localhost:8080/dashboard/v1/client/webhooks/$WEBHOOK_ID \
  -H "Authorization: Bearer $STAFF_JWT" \
  -H "Content-Type: application/json" \
  -d '{ "events": ["CASE_DECIDED"], "status": "ACTIVE" }'

curl -sS -X DELETE http://localhost:8080/dashboard/v1/client/webhooks/$WEBHOOK_ID \
  -H "Authorization: Bearer $STAFF_JWT"
```

The update's fields are all optional — `url`, `events` and `status` — and **an
absent field is left alone.** `status` is `ACTIVE` or `DISABLED`; `DISABLED` stops
deliveries without deleting the endpoint, which is the right move if you are
renaming your receiver URL.

### The config version

The KYC configuration — the steps, the risk thresholds, the document types — is a
**versioned artifact**, and a session is pinned to the version that was active when
it was created. That is what makes a decision made today comparable to one made
last month: the two were judged against the same rules.

```bash
curl -sS http://localhost:8080/api/v1/client/config-versions/active \
  -H "X-API-Key: $API_KEY"
```

Returns the published version, or an **empty success** (`data: null`) if none has
been published yet. The draft → edit → publish lifecycle is:

```bash
curl -sS -X POST http://localhost:8080/api/v1/client/config-versions \
  -H "X-API-Key: $API_KEY" -H "Content-Type: application/json" \
  -d '{ "payload": { } }'

curl -sS -X PUT http://localhost:8080/api/v1/client/config-versions/$VERSION_ID \
  -H "X-API-Key: $API_KEY" -H "Content-Type: application/json" \
  -d '{ "payload": { } }'

curl -sS -X POST http://localhost:8080/api/v1/client/config-versions/$VERSION_ID/publish \
  -H "X-API-Key: $API_KEY"
```

**Only a draft can be edited, and publishing is what makes it active.** The payload
schema is defined by the platform's contracts — ask the platform team for the
current schema rather than guessing at it.

### The audit trail

```bash
curl -sS http://localhost:8080/dashboard/v1/client/audit-trail \
  -H "Authorization: Bearer $STAFF_JWT"
```

Every configuration change, who made it, and when. **The actor is read from the
credential, never from a request field** — so the trail is worth something.

---

## 12. Errors, in one table

| Status | Meaning | What to do |
|---|---|---|
| `400` | the request body is malformed | Fix the body. `error.code` names the field. |
| `401` | the credential did not work | Re-authenticate. **Do not distinguish credential types to the user.** |
| `403` | the credential worked but may not do this | A permissions or a password-state problem. `auth.password_change_required` means: change the password first. |
| `404` | not found, **or not yours** | The two are deliberately indistinguishable. |
| `409` | a stale write | Reload and retry. `review.stale_write` only. |
| `422` | well-formed, but breaks a rule | **Do not retry the same request.** `error.details` says which rule. |
| `429` | rate limited | Back off. The `Retry-After` header says how long. |
| `500` | the platform is broken | Retry with backoff; quote the `requestId` if it persists. |

**The 400/422 distinction matters.** A 400 means the request is malformed and the
same request will fail identically. A 422 means the request is well-formed and
breaks a rule — and the same request will fail identically too. Neither is a
"try again" situation. A 409 and a 429 are the only two here where a retry is the
right response.

---

## 13. Two dependencies that are not yours to close

**The pilot bank is not yet confirmed.** This guide is written against a **mock
client**, as the task permits, so the work is not blocked. When the real bank is
confirmed, the only things that change are the base URL, the tenant's
configuration, and the names in the staffing matrix. **No endpoint, no request
shape and no response shape changes.**

**Email delivery is not implemented yet.** The platform has no email provider
wired up. Two consequences for you:

1. **An invitation's token is returned in the response** rather than emailed, so the
   pilot operator hands it to the person personally. See the staffing matrix
   document.
2. **The password-reset token is returned in the response body** in the sandbox only.
   In production the flag `ekyc.auth.expose-reset-token` is off and the token is
   never disclosed. If you are integrating against the sandbox and see a
   `resetToken` in the body, that is the sandbox behaviour, not the production
   contract.

---

## 14. Where to get help

- **Something failed:** quote the **`requestId`** from the response. It is the
  platform's own correlation id and it is how the team finds the exact request.
- **A refusal looks wrong:** quote `error.code`. The codes are the contract; the
  messages are for humans.
- **A webhook is not arriving:** check the endpoint list (§11), then check that the
  platform can reach your URL — an `https://` URL on the public internet. A
  webhook on `localhost` will never be delivered, and that is the most common
  cause.
- **A webhook is arriving but rejected:** check the three things in §10 — the raw
  bytes, the five-minute window, and the constant-time comparison.
- **A reviewer cannot decide:** check `review.forbidden_role` (they hold no
  reviewer role at your tenant) and `auth.password_change_required` (they have not
  changed their issued password yet).
