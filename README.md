# Nsure-be

## Access control (RBAC)

One model, from `docs/IMPLEMENT_RBAC.md`: **users hold roles, roles hold permission codes** (`ACTION_ENTITY`, e.g.
`APPROVE_CLAIM`). The spec's seven roles and grant matrix (spec 04 §4, 11 §2.2, 12 §3.3) are data on top of it, and
each permission code records the spec capability it realises (`app_permission.capability`, e.g. `claim.approve`).
Plan and rationale: `SPEC_IMPLEMENTATION_PLAN.md` §1 in the Nsure workspace `docs/` folder (kept outside this repository).

How a request is decided:

1. **URL rule** — every endpoint has exactly one rule in
   [`ApiAccessRules.java`](src/main/java/com/nsure/security/config/ApiAccessRules.java): `publicAccess`,
   `authenticated`, `customer` (portal, ownership-checked in the service) or `anyOf(CODE…)`. A request no rule matches
   is denied. `EndpointCoverageTest` fails the build for an endpoint without a rule.
2. **Service check** — the service that does the work checks the same code (`validateHasPermissionTo`) before it
   writes, so batch jobs and internal calls are covered too.
3. **Deny by default** (Nsure Life NS-SH11-002): a code is held only through an enabled role that grants it, or an
   active emergency grant. There is no wildcard code and no role that passes by name — the administrator role holds
   explicit grants like any other. A **disabled role grants nothing**.
4. **Closed vocabulary** — every code is declared in
   [`PermissionCatalog`](src/main/java/com/nsure/security/domain/PermissionCatalog.java); asking for an unknown code
   throws (A-4). The table and the enum are asserted equal both ways (`RbacMatrixTest`). Codes are never created or
   deleted through the API — only relabelled.
5. **Staff vs customer** — a user is staff only if they hold an enabled role with **desk access**; everyone else is a
   portal customer, scoped to their own records by `customer_ref` (A-11 … A-14). 401 = not signed in, 403 = signed in
   without the permission or outside data scope.

### Roles (seeded)

| Role | Capabilities (spec 04 §4) | Demo login |
|---|---|---|
| Super Admin | every code as an explicit grant, except break-glass codes and reviewing emergency access | `admin`, `secadmin` |
| Product Configurator | product.read/write/activate/delete, tier.write, rate.read/write | `configurator` |
| Actuary | dashboard, claim/policy/payment read, product.read/write, rate.read/write/**publish**, controls.read | `actuary` |
| Onboarding Specialist | customer.read/write (KYC, EDD) | `onboarding`, `onboarding2` |
| Claims Assessor | dashboard, claim.read/create/assess/approve/reject, policy/payment read, controls.read | `assessor`, `assessor2` |
| Customer Support Representative | dashboard, claim.read/create, policy.read/create/write, payment.read, customer.read (+ service desk, communications) | `support` |
| Compliance & Auditor | read-only: dashboard, claims, policies, payments, customers, audit, rates, controls, reports, finance + finance.export | `compliance` |
| Underwriter | underwriting cases: evidence, decisions within the role's authority limit, risk-increase endorsements | `underwriter` |
| Credit Life Administrator | lenders, loans, disbursements, balances, credit claims and early settlements | `credit` |
| Policyholder / End User | **none** — protected role, access by ownership only | `customer` |

Demo passwords are `password`. These logins exist in demo installations only: migration 079 locks every account on
that published password, and gives them back only in the `demo` Liquibase context (and when no context is given, as
locally). A production migration (`!demo`) leaves no account that accepts `password`; its first administrator comes
from `NSURE_BOOTSTRAP_ADMIN_USERNAME` / `NSURE_BOOTSTRAP_ADMIN_PASSWORD` (12+ characters, used once while no enabled
Super Admin exists; pick a name other than a locked demo login such as `admin`). Break-glass codes — `UPDATE_CONTROL` (controls.write), `OVERRIDE_CLAIM_FOUR_EYES`
(claim.approve.override), `PUBLISH_OWN_RATE_TABLE` (rate.publish.self) — are granted to **no role**, the administrator
included; using one needs a written reason that is recorded.

### Sign-in and one-time codes (NS-SH11-001)

- `POST /auth/session` with HTTP Basic: a portal customer gets the session token at once. **Staff and partners** (any
  role with desk access) get a challenge instead and no token; `POST /auth/session/verify` with
  `{challenge, code}` issues the token once the code is right. Their password is refused (401) everywhere else, so no
  API client can skip the code (`SecondFactorRequiredFilter`).
- Customer sign-up (`POST /public/signup/otp`, then `POST /public/signup` with `challenge` and `otp`) uses the same
  codes, bound to the phone they were sent to.
- Codes (`OneTimeCodes`): one per request, valid `nsure.one-time-codes.ttl-minutes` (5) for
  `nsure.one-time-codes.max-attempts` (5) answers, accepted once, stored only as hashes. In the `dev` profile (the
  default when no profile is chosen) or `demo`, and never together with `prod`, the code is the fixed `123456` and is
  returned with the challenge. Everywhere else it is random and sent through a `OneTimeCodeSender` bean (the messaging
  provider); **without one, sign-up and staff/partner sign-in are refused**, never answered with the fixed code. No
  provider ships yet, and staff accounts hold no phone or e-mail, so a `prod` installation cannot sign staff in until
  both exist.
- NS-13: limits are **per account**, counted in the database (`sec_attempt_counter`) so every backend instance shares
  them: `nsure.one-time-codes.account-failures-per-15-minutes` (10) wrong codes across all of an account's challenges,
  and `account-requests-per-15-minutes` (20) codes requested. A new code cancels the account's earlier open one. Per
  client address there is only an abuse ceiling (`nsure.rate-limit.sign-in-per-address-per-15-minutes` and
  `sign-in-code-per-address-per-15-minutes`, 300 each), so colleagues behind one office address are not locked out.
  Over a limit the answer is 429 with `Retry-After`, worded the same whatever the account.

### Emergency access (NS-SH11-003)

`/admin/emergency-access` gives one break-glass code to one staff member for **1–8 hours** with a written reason
(`GRANT_EMERGENCY_ACCESS`, Super Admin). Nobody grants it to themselves. Every `READ_AUDIT` holder gets an alert when
it is granted or revoked. It lapses on its own or is revoked early, and once it has ended someone other than the
granter and the holder reviews it (`REVIEW_EMERGENCY_ACCESS`, Compliance & Auditor). While active it shows in the
holder's `/me` (`emergencyAccess`) and as a banner in the workspace.

### Access recertification (NS-SH11-007)

`/admin/access-reviews` (Access → Access review): a holder of `REVIEW_ACCESS` (Super Admin, Compliance & Auditor)
starts a review, which snapshots every enabled login holding access with its roles, then keeps or flags (with a reason)
each one; nobody decides their own. The review closes only when every login is decided, and each flagged login is
alerted to the `UPDATE_USER` holders, who remove the access through the four-eyes change. Every step is audit evidence.
Audit evidence can be filtered by record, type, actor and dates and downloaded as CSV (`/audits/evidence/export`).

**Security events** (`/admin/security-events`, Access → Security events): emergency access granted/revoked, a control
switched off, payment tampering, flagged access and a change applied without a second approver. Someone holding the
permission the event was raised for takes it and alone resolves it with a written outcome (both are audit evidence).
An event nobody takes within `nsure.security-events.escalate-after-hours` (4) is escalated once, as an alert to the
security administrators (`GRANT_EMERGENCY_ACCESS`).

### Guards on the grant table (spec 04 §8)

- A **protected role** (Policyholder / End User, Guest, All) never gets a permission, desk access or an approval limit,
  and cannot be renamed or deleted.
- A role **held by a user linked to a customer record** cannot be armed with permissions or desk access, and an armed
  role cannot be given to such a user (A-19).
- Nobody grants a code they do not hold; only a super admin changes the Super Admin role or a super admin account.
- `UPDATE_USER`, `UPDATE_ROLE` and `PERMISSIONS_ROLE` are maker-checker codes for **everyone**, the administrator
  included: a different person holding the matching `CHECKER_*` approves the change (Access → Approvals). Nobody
  approves their own change (NS-UX-004); the checker on these three cannot be switched off. A user editing their own
  profile skips it. Locally, `admin` makes and `secadmin` approves.
- **Creating or deleting a user who has access** (any role with desk access or a permission, or Super Admin) is
  maker-checker too (`CREATE_USER`/`DELETE_USER`, approved with `CHECKER_CREATE_USER`/`CHECKER_DELETE_USER`), so one
  administrator cannot mint a second identity to approve their own changes. A login with no access is applied at once.
  The stored request holds the new password's hash, never the password. While nobody but the maker could approve
  (the first administrator of a fresh installation), a creation is applied at once, recorded in the audit evidence and
  alerted to `READ_AUDIT` holders (`nsure.maker-checker.sole-checker-bootstrap`, default on).
- The Super Admin role keeps `PERMISSIONS_ROLE` and `CHECKER_PERMISSIONS_ROLE`, so a mistaken edit cannot lock every
  administrator out of role grants.
- **Claim approval limits** per role (`/admin/approval-authorities`): no row = unlimited, several roles = the highest
  (spec 04 §5.3). No role is exempt by name.
- There is no office/branch hierarchy: staff are scoped by permission, customers by ownership (`customer_ref`).

### Adding a protected action

1. Add the code to `PermissionCatalog` and seed it (Liquibase) with its `capability` if it realises one.
2. Grant it to the roles that need it in a changeset.
3. Add the URL rule to `ApiAccessRules` and the `validateHasPermissionTo` check in the service.
4. Add the page/action guard to `Nsure-fe/src/access.js` with the same code (spec 04 A-9).

## Nsure Life modules and the event bus

The deployment model is **one dedicated installation per insurer** (no multitenancy) — see
`NSURE_LIFE_IMPLEMENTATION_PLAN.md` in the Nsure workspace `docs/` folder (kept outside this repository).

Business changes publish events through the transactional outbox (`com.nsure.integration.Outbox`) in the same
transaction. `OutboxDispatcher` delivers them every 5 s (`nsure.integration.dispatch-delay-ms`) to each
`DomainEventHandler` — subledger posting, commission, reinsurance cession, customer messages — one delivery row per
handler, retried with backoff and replayable from the Integration monitor. Handlers are idempotent on the event id,
so a replay never posts, pays or messages twice. Only the roles in the Nsure roles spec are shipped (migration 044 removed the six Life-module roles), so the group, distribution,
reinsurance and integration modules are reached through the Super Admin role's explicit grants until their codes are granted to a spec role. Customer
Support Representative (`support`) and Compliance & Auditor (`compliance`) come from migration 045; demo password `password`.

Partner portal logins come from migration 077: `agent` (intermediary INT-00001), `employer` (scheme SCH-001) and `lender` (LND-0001), each with only `USE_PARTNER_PORTAL` and tied to that one partner through `portal_account`. The same migration adds the work queue (`/ops/queue`), workflow definitions and business calendar (`/ops/workflow`), the document register with retention and legal hold (`/ops/documents`) and the combined benefit payouts list (`/ops/payouts`).

### Work queue (SH10)

`/ops/queue` lists the open work across the modules that the signed-in user may act on: the codes the module's own
endpoint checks for that step (claims by stage — assessment, approval, payout including failed payouts — underwriting
referrals, endorsements, benefits, hospital cash, scheme events and quotes, partner requests, service requests and
complaints, manual journals, treaties, template versions and access changes awaiting a checker). A maker never gets
their own approval; read-only roles get an empty queue and cannot take work (403); an unknown key is 404. Each item
has its team, priority (the workflow's, or the case's own), age, working-hours due time, owner, linked contract and
next action. `ASSIGN_WORK` (Super Admin) sees everything and assigns work (`POST /ops/queue/assign?key=&to=`) to
someone who may act on it. Ownership binds: while someone owns an item, the module refuses anyone else's action on it
with 409 (`WorkOwnershipGuard`; service desk cases check their own owner). Events: `TaskAssigned` (take/assign),
`SlaBreached` (once per item, checked every 10 minutes, `nsure.workflow.sla-check-cron`), `CaseOpened`/`CaseClosed`
(service desk, alongside `ServiceCaseOpened`) and `ApprovalGranted` (maker-checker approvals).

### Integration workspace (SH12), management reporting (SH13) and governed assistants (section 15)

- **Interface catalogue** (`/integration/interfaces`, table `int_interface`): owner, authentication, contract, SLA,
  reconciliation, retention, runbook, connection (SIMULATED / MANUAL / NOT_CONNECTED / in process) and live health
  per interface. Register values marked "(demo default)" await decisions D10/D12/D14. With the provider simulator on,
  `PUT /integration/interfaces/{code}/availability {available, reason}` simulates an outage: deliveries to that
  interface fail as TRANSIENT, retry with backoff, are dead-lettered after `nsure.integration.max-attempts` with owner,
  reason and an alert, and resume automatically when it is restored. A backlog older than
  `nsure.integration.backlog-alert-minutes` (15) is alerted. Replay needs a reason and is logged
  (`/integration/operator-actions` and audit evidence). Also: `/dead-letters`, `/batches`, `/reconciliation`,
  `/compensations` (NS-TXN-004 legs) and simulated outbound feeds (`partner.webhooks`, `reinsurer.bordereau-feed`,
  signed, no outbound HTTP).
- **Payments**: signed provider callbacks at `POST /integration/callbacks/payments` (`X-Nsure-Signature` over
  `X-Nsure-Timestamp.body`, `nsure.integration.payment-callback-secret`, replay window
  `nsure.integration.callback-replay-window-seconds` 300); a status query that times out leaves the confirmation
  UNKNOWN and it is re-queried, never re-sent (`/integration/inbound/{id}/status-query`, sweep, and on restore).
- **KYC/AML screening** (`/integration/screening`): simulated provider (`nsure.integration.screening.watchlist`),
  evidence ref and expiry, PENDING during outages, referrals decided by `DISPOSE_SCREENING` (not the requester).
- **Census manifests** (`POST /integration/batches/census`): schema version, count, salary total and SHA-256 checked
  before staging; acknowledgement at `/integration/batch-receipts/{ref}/acknowledgement`.
- **Reports**: `/reports/management?from&to&product&intermediary&scheme`, drill-through `/reports/drill?key=`
  (module permission, masking without READ_CUSTOMER), logged exports `POST /reports/exports`, partner-scoped
  `/reports/partner-portfolio`, metric dictionary versions with approval (`MANAGE_METRIC`/`APPROVE_METRIC`).
- **Assistants**: no AI model is called. Register with permitted inputs, review permission, four eyes, threshold and
  approved version changes (`/platform/assistants/{code}/changes`), reviews accept/override/reject with reason, drafts
  from approved templates sent only after review, monitoring, and the section 17 registers
  (`/platform/ai-coverage`, `/platform/scope-exceptions`).

### Idempotency, background operations and event consumers (spec §10)

- **Idempotency-Key** (NS-API-002): on JSON commands under `nsure.idempotency.paths` (policy issue and premiums, claims,
  Care Cash, checkout/payments, collections, finance, reinsurance, distribution, group, credit, partner) a key is scoped
  to the caller, the method and path, and the key. The same request again returns the stored answer
  (`Idempotency-Replayed: true`); the same key with a different request is 409 `IDEMPOTENCY_CONFLICT`. Only successful
  answers are kept, for `nsure.idempotency.retention-hours` (72).
- **Mandatory command contracts** (§10-CLAIM-APPROVE, §10-ISSUE, NS-TXN-001): with
  `nsure.api.require-expected-version` on (the default; `NSURE_REQUIRE_EXPECTED_VERSION`), claim approval needs
  `If-Match` with the claim version read and a `reason`, and staff issue needs an `Idempotency-Key` and, from an
  application, `If-Match` with the application version. A request without them is 428 `PRECONDITION_REQUIRED` naming
  the header in `fieldErrors`. The approved amount is always checked against the server's own benefit calculation.
- **Document access** (§10-DOCUMENT-ACCESS): `GET /portfolio/documents/{policy|claim|identity|case}/{id}/access`
  checks the owning record's permission, health-evidence sensitivity and availability (current or, for staff,
  superseded; never disposed) and answers with a short-lived single-use link. No permission is the same 404 as no
  document.
- **State machines** (§09): applications (`ApplicationWorkflow`: reasoned Withdrawn, Expired after
  `nsure.new-business.application-validity-days` (90) without a status change, daily or with the policy sweep), member
  cover (`SchemeMember.LIFECYCLE`; partial acceptance only where the scheme permits partial cover), documents
  (`DocumentLifecycles`: upload Pending → Released/Rejected, document Current → Superseded → Disposed), accounting
  periods (`AccountingPeriod.LIFECYCLE`; authorising a reopen needs `REOPEN_PERIOD`) and the claim Evidence Pending
  stage (`request-evidence` / `evidence-received`, ASSESS_CLAIM). Every status write is checked against its table
  (409 `ILLEGAL_TRANSITION`).
- **Audit evidence context** (NS-DAT-004): each record also keeps the actor's roles, the channel (staff, portal,
  partner, integration, system), the state before and after and the approval it rests on; the hash covers them only
  when present, so earlier evidence still verifies.
- **Business dates** (NS-UX-003): "today" in every rule is the insurer's date (`nsure.business.time-zone`, by default
  `nsure.insurer.timezone`); recorded-at timestamps stay on the server clock (UTC in production).
- **Audit Administrator** (NS-SH11-003): its own role (demo login `auditadmin`): audit search, export, chain check,
  access and emergency-access reviews, nothing else. Audit retention is `nsure.audit.retention-years` (10),
  `GET /audits/evidence/retention`; the application never edits or deletes evidence.
- **Refund maker check** (AT-SH10-01): an individual credit-life refund records who raised it (settled the loan); that
  person cannot pay it.
- **Calculation tester** (SH03): `POST /portfolio/calculation-test` (READ_RATE_TABLE) prices any inputs with the quoting
  calculation, without a customer or a saved quote, with the canonical input hash.
- **Wording library** (NS-SH09A-001): wordings carry jurisdiction and language, an approved effective date (a later
  date is `SCHEDULED` and takes over on its day), the hash of the approved text and a reasoned rejection
  (`/platform/wordings/{ref}/versions/{v}/rejection`); `GET /platform/wordings/applicable?product&jurisdiction&language&date`.
- **Census results file** (NS-UX-002): `GET /group/census-batches/{ref}/results.csv`; employers use
  `/ops/portal/census-batches/{ref}/results.csv` for their own scheme's batches.
- **Record deep links** (NS-SH09B-003): `{{portalLink}}` in a customer message is `…/?open=REF` for the policy, claim,
  application or case it is about; the portal opens it after sign-in, only if it is the customer's.
- **Reinstatement from lapse** (§09-POLICY): `POST /servicing/policies/{ref}/reinstatement-request` {reason,
  healthDeclaration} within `nsure.servicing.reinstatement-window-months` (12); decided by someone else at
  `/servicing/policies/{ref}/reinstatement`.
- **Claim notifications** (§09-CLAIM): `POST /portfolio/claims/notifications` {…, source} records a Notified claim;
  `POST /portfolio/claims/{ref}/register` registers it (reserve, checks, straight-through).
- **Issue** (§10-ISSUE): optional `requestedInceptionDate` (up to `nsure.new-business.max-inception-days`, 90); the
  answer carries `Operation-Id` and `Location: /operations/{id}`.
- **Claim approval** (§10-CLAIM-APPROVE, NS-SH10-003): `payeeAccountRef` names the approved payee; over the approver's
  limit, `POST /portfolio/claims/{ref}/refer-up` {reason} records the authority needed.
- **Reconciliation cut-off** (NS-SH13-004): the management report's from/to dates apply to both sides of the
  subledger reconciliation and each line states its cut-off.
- **Operations**: a long-running command can run in the background and answer 202 with `Location: /operations/{id}`
  (accepted, processing, succeeded or failed, with the result and an actionable error), readable by the requester or a
  holder of the operation's read permission. `POST /collections/billing-run?async=true` uses it.
- **Consumers** (NS-API-004): a handler may declare `supportedSchemaVersion()` (a newer event fails with the reason) and
  `ignoreReason(event)` (the delivery is kept as IGNORED with the reason). A delivery held behind a failed earlier event
  raises an `EVENT_SEQUENCE_GAP` alert for integration staff.
- **Errors** (NS-API-001): a missing or malformed field (`InvalidFieldException`) is 400 `INVALID_REQUEST` with
  `fieldErrors`; a business rule refusal stays 422.

### Adding an endpoint

1. Add the controller method.
2. Add its rule to `ApiAccessRules`. `EndpointCoverageTest` fails the build if you forget, and also fails if a
   rule names a permission code that is not seeded in `app_permission`.
3. For a new code, seed it in a Liquibase changeset and grant it to the roles that need it.

## Group scheme lifecycle (Nsure Life GL01–GL06)

- **Suspension, closure, transfer** (`/group-life/schemes/{ref}/events`, decided by a second person): the impact preview
  (`/impact?eventType=&effectiveDate=&targetSchemeRef=&rateChangePercent=`) lists the affected members, unpaid invoices,
  premium already invoiced past the effective date, pending claims and income benefits in payment, and is stored with
  the request. Approval acts on member cover: suspension suspends it (not covered, billed or certified; reactivation
  restores each member's status), closure ceases every episode the day before the effective date, transfer moves
  members to another active scheme on its terms. Suspended or closed schemes take no census, underwriting or term
  changes. `DELETE /group/schemes/{ref}` works only before any contractual or financial activity.
- **Group claims** (`/group/schemes/{ref}/claims`, `/group/claims/{ref}/decision`): a register of claims on the member's
  cover episode (notify, four-eyes approve, decline, record payment, review or cease an income benefit) using the
  claim permission codes; only accepted cover is claimable. Assessment rules and payment execution stay outside.
- **Census template**: the eight mandatory columns may be followed by `activelyAtWork` (Y/N: N refers all cover, or
  the increase, to underwriting), `eligibleDate` (with a category's optional `lateEntryDays` window) and `rowKey`
  (applied at most once per scheme). A leave dated before an admitted claim's event is held for review.
  `/group/census-batches/{ref}/reconciliation` traces applied rows to member changes, certificates and invoices.
- **Plan approval**: a saved scheme benefit waits for a second person (`POST /group-life/schemes/{ref}/benefits/approval`);
  only that publishes `SchemePlanApproved`.
- **Queues and views**: `/group/underwriting-queue`, `/group/arrears`, `/group-life/schemes/{ref}/timeline`,
  `/resolved-rules`, `/bordereaux`, and the early-settlement preview `GET /group-life/credit-loans/{id}/settlement`.
- **Events** add `CategoryTermsChanged`, `MemberUnderwritingReferred`, `MemberCoverAuthorised`, `CensusBatchValidated`,
  `MemberCoverChanged`, `CensusBatchCompleted` and `UnearnedPremiumRefundApproved`; `SchemeActivated` is published for
  schemes set up directly as well as from quotes.
- **Effective-dated cover (GL04)**: census actions JOIN, LEAVE, SALARY and CATEGORY (category transfer). Every change
  records a member cover period (`/group/members/{id}/cover-history`); invoices price each day on that day's cover and
  category rate version. Rows behind an admitted claim, or reaching invoiced months more than
  `nsure.group.census.retro-review-days` (demo 90) back or into a closed accounting period, are HELD for an authorised
  review (`POST /group/census-batches/{ref}/rows/{line}/review`, not the submitter). `GET /group/census-template` is the
  published template (v2 adds `nationalId`, `relationship`, `correctsLine`); correction batches name `correctsBatchRef`.
  `/group/schemes/{ref}/census-terms` can require atomic batches and a second committer.
- **Supplementary billing and the sponsor account (GL05)**: backdated changes into invoiced months create debit/credit
  adjustments against the original lines (published as `SchemeInvoiceIssued` with `invoiceType` SUPPLEMENTARY; the
  issued invoice is never edited, excess credit is held for the sponsor). `/group/schemes/{ref}/sponsor-payments`
  allocates lump sums oldest first, to named invoices or by member; unallocated money is held (`UnmatchedReceipt`) and
  allocated later (`/group/sponsor-payments/{ref}/allocations`). Billing exceptions (`/group/billing-exceptions`) cover
  short payments, held money, disputes and escalated lapses. Arrears use a demo grace of
  `nsure.group.billing.grace-days` (30) after the invoice month; `/group/schemes/{ref}/lapse` escalates while disputes or
  held money exist, otherwise a second person decides (`/group/scheme-lapses/{ref}/decision`): cover ends at the
  paid-to date and later months are credited. Proration basis: `nsure.group.billing.proration-basis` (DAILY or MID_MONTH).
- **Renewal (GL05)**: `/group/schemes/{ref}/renewals` prepares a renewal from the year's census and claims experience
  (demo experience-rating rule, `nsure.group.renewal.*`), then versions, sponsor acceptance (overlap refused, gap needs
  a reason) and second-person approval, which opens next-year category versions and a scheme-year record and publishes
  `SchemeRenewed`. Income benefits in payment always continue. The lifecycle RENEWAL request applies its rate change the
  same way.
- **Group credit (GL06)**: `/group-life/schemes/{ref}/lender-agreement` (limits, loan classes, premium basis, refund
  formula, commission and ceded share; demo defaults `nsure.group.credit.*` until saved), bordereau interface 2.0 with
  control totals, `/credit-loans/{id}/underwriting` for referrals, `/credit-files` lender updates with retained
  exceptions, `/credit-remittances` premium statements, refunds approved by a second person then paid
  (`/credit-refunds/{ref}/decision|payment`), and claims (`/credit-loans/{id}/claims`, `/credit-claims/{ref}/decision`,
  posted as `GroupClaimPaid`). Demo lender scheme SCH-010 (changeset 154, context demo).

### Quotation, set-up, plans and member underwriting (GL01-GL03, demo-ready round)

- **Quotation pricing** (`/group-life/quotes`, `/census`, `/history`, `/rate-tables`): a quotation is rated on a census
  kept as numbered versions with every row's validation outcome; only a version rated on a fully valid census can be
  submitted (otherwise the price is indicative). The premium follows the stated basis (sum assured, salary, per member,
  loan balance) with age-banded rates from the approved version of a group rate table plus expense, commission and
  profit loadings and a negotiated adjustment, or a negotiated rate recorded as such. Rate tables are versioned and
  approved by a second person (`CREATE_RATE_TABLE` / `PUBLISH_RATE_TABLE`); the seeded `DEMO-*` tables are illustrative
  demo rates, not a tariff. Prospect sponsors: `/group-life/sponsors`.
- **Set-up and activation**: `POST /group/schemes` creates a scheme in `SETUP` (no census, underwriting or cover). It
  becomes `ACTIVE` only through activation from an accepted, underwriter-approved quotation
  (`POST /group-life/quotes/{ref}/activation` or `POST /group/schemes/{ref}/activation`) on an approved group wording
  version (`/group-life/wordings`, demo `WRD-G001`), with the inception conditions confirmed
  (`nsure.group.activation.inception-conditions`) and every category's free cover within the accepted terms; it records
  sponsor, payer, broker, billing method/due day, the actively-at-work rule (`REFER`/`DEFER`) and whether partial
  cover is allowed. `GET /group-life/quotes/{ref}/activation-check` previews the checks. Tests activate schemes with
  `testsupport/GroupSchemeSetup.activate`.
- **Plans** (`/group-life/product-rules`, `/benefit-terms`, `/plan-approval`, `/resolved-benefits`): benefit parameters
  for the section 08 packs have product defaults, bounds and an overridable flag (`grp_product_rule`, each labelled with
  its source). Scheme and category terms are versions validated against them, approved by a second person and resolved
  category > scheme > product from their effective date. Categories carry factors, exit age, waiting period, cap and
  eligibility rule with dated versions (`/group/schemes/{ref}/categories/{code}/versions`, `/impact`); joins and salary
  changes use the formula in force on their date; `/group/schemes/{ref}/cessations` ceases cover at the exit age.
- **Member underwriting** (`/group/members/{id}/underwriting-file`, `/evidence`, `/underwriting`, `/authority`,
  `/offer-response`, `/actively-at-work`, `/category-transfer`): referrals generate evidence requirements (medical ones
  restricted to underwriters); cover is accepted only with evidence received or waived; decisions per benefit with
  loading (billed through the member's rate), exclusions and effective date; above
  `nsure.group.underwriting.authority-limit` a second underwriter confirms; modified terms are an offer the member
  answers before it applies, lapsing after `nsure.group.underwriting.offer-days` (`MemberDecisionExpired`).
- **Documents and claims**: `/group-life/schemes/{ref}/schedule` and `/certificates/{memberKey}/document` are PDFs
  generated from the accepted version; certificates list only the category's benefits. Group claims apply the resolved
  terms on the event date (category benefits, waiting period, CI survival, related conditions, acceleration and
  reinstatement rule, disability assessment and partial benefit, family limits, income protection limit, deferred
  period and cessation).

## Party master (SH01)

- **Identity numbers** are checked by document type on Add customer and self sign-up: by default an Omang is 9 digits
  and a passport 6–20 letters and digits (spaces ignored). These defaults await the insurer's confirmation; set
  `nsure.identity.omang-pattern` / `nsure.identity.passport-pattern` (regular expressions) to change them.
- **Duplicates**: an identity number an active customer already holds is refused on sign-up. Staff get 409 naming
  the holder and may create the record only with `duplicateReason`; it is then referred for duplicate review (listed
  in Data & assistants → Duplicate parties). A merge moves the records as entities under their row versions.
- **Events**: PartyCreated, KycStatusChanged and PartyMerged go through the outbox (references only).
- **KYC evidence**: a customer awaiting verification uploads identity documents from the portal
  (`/portfolio/shop/identity-documents`); staff with `READ_CUSTOMER` open them on the customer record.
- Customers and applications carry a row version; KYC/EDD decisions, application commands and issue honour
  `If-Match` (409 `STALE_VERSION`).

## Individual Life modules (Nsure Life IL02–IL05)

| Module | Package | API | What it does |
|---|---|---|---|
| IL02 Underwriting | `com.nsure.underwriting` | `/underwriting/**` | A case per submitted application. Rules accept a case inside every limit; the rest are referred for evidence and a decision within authority. Changed terms are a numbered offer the applicant accepts before issue. |
| IL03/IL04 Policy servicing | `com.nsure.servicing` | `/servicing/**` | Previewed endorsements (payer, ownership, sum assured, frequency, lives), dated insured lives and age reviews, product-defined contractual benefits (cashback, return of premium, maturity, surrender, paid-up), reinstatement approval and reasoned termination. |
| IL05 Credit life | `com.nsure.credit` | `/credit/**` | Lenders and loans with their own credit life policy; cover on disbursement plus first premium; idempotent lender balances with exceptions; claim split between lender and estate; early settlement with one refund. |

Rules that drive these modules are data, editable in the workspace: underwriting rule sets and authority limits,
product benefit and servicing rules, and the credit product rule. The seeded values are starting points for the
insurer's approved figures.

Lives and credit cover follow the policy through the event bus: `servicing.insured-lives` announces the lives captured
at application (InsuredLifeAdded) on PolicyIssued and ceases the lives still covered (InsuredLifeCeased) on
PolicyTerminated; `credit.cover-ended` ends a loan's cover (CreditCoverTerminated) when its credit policy is cancelled,
lapses or is terminated. A credit claim terminates its policy, and a daily job (`nsure.credit.term-end-cron`, 01:45)
ends credit cover whose loan term has run out. Product configurations go Draft → In review → Active (a second person
activates); ProductVersionApproved, ProductActivated and ProductWithdrawn are published for product terms, product
configurations and configuration releases.

### Individual Life demo defaults (round 2)

Values below are demo defaults awaiting the insurer's decisions (D01–D07); each is configuration, not code.

- **New business** (`nsure.new-business.*`): every policy is issued from an application underwriting cleared
  (`direct-issue-enabled: false`; lender loans open their credit policy under the credit rule instead), and a portal
  purchase is an application with the product's disclosures (`portal-disclosures-required: true`), assessed by the
  rules; a referred one waits for an underwriter and the customer answers any offer in the portal. Quotes name the
  approved product terms and benefits; flat plans keep the rule set's entry ages; `nb_distribution_scope` limits
  channels (Individual Credit: lenders only). Applications capture occupation, proposer/payer as party references,
  eligible relationships (`extra-payer-relationships`), appointed intermediaries, beneficiaries and the policy term.
- **Underwriting**: authority by aggregate exposure, loading and decision type (demo Junior Underwriter
  `underwriter2`, BWP 250,000, no decline); rule changes wait for a second approver; decisions stand 90 days and the
  daily review (`nsure.underwriting.review-cron`) reopens expired decisions and ended postponements and reminds due
  evidence; a simulated sanctions/PEP list (`uw_watchlist`, fictional names) blocks acceptance and issue until
  compliance (`CLEAR_SCREENING`) clears or confirms the match.
- **Servicing**: product rules hold re-added life continuity, removal approval, review lead time, the period without
  cover before lapse, cooling-off and the terms sold (Term Life 10/12/15, cover ends at term or 70); a re-added
  person continues their first row's claim limits; claims run a life's waiting period from its own start; adjustments
  are billed on the next instalment; applied endorsements reissue the schedule; adult dependants record their own
  consent before the policyholder may open their medical claim documents (`nsure.privacy.adult-age`, 18).
- **Credit life**: benefit waiting periods, TD/CI loadings and amounts, valuation date and surplus payee are rule
  values; a claim's payee is verified by a second person before payment (`CreditClaimPaid`); a stale balance blocks
  settlement and raises an exception; lender settlement files close each loan once.

## Uploads, quarantine and the document register (SH09A)

Every uploaded file (claim evidence, from staff or the customer portal) is held in quarantine (`doc_quarantine`). It
is stored and hashed but is not a document of record: no normal download serves it and it never satisfies an evidence
checklist. No malware scanner ships, so the release is a person's decision: a holder of `RELEASE_DOCUMENT` (Super
Admin and Claims Assessor by default) who is not the uploader inspects the file (`GET
/portfolio/document-quarantine/{id}/file`, logged) and releases it with a note or rejects it with a reason the uploader
sees. A release is recorded as `RELEASED_UNSCANNED` and in the evidence chain; nothing is ever labelled clean unless a
scanner said so. An installation that connects a scanner registers one `UploadScanner` bean: a clean verdict then
releases the file at once, an infected one rejects it, and a scanner failure leaves it waiting for a person.


Policy schedules are rendered from a frozen snapshot (policy, customer, terms and the approved wording clauses for
the product), stored as JSON beside the PDF; the document row records the snapshot hash, the wording clause versions
and the policy's data version, so a later wording revision never changes an issued schedule. The register
(`/ops/documents`) shows policy documents to `READ_POLICY` holders and claim evidence to `READ_CLAIM` holders only,
filters by customer, record, class and date, searches the text of generated and released PDFs (no OCR), and logs every
search in the evidence chain.

## Communications (SH09B)

A message moves QUEUED → SUBMITTED (handed to the provider) → ACCEPTED (the provider's id; not delivery) → DELIVERED /
READ, which only a delivery report sets: a signed callback, or the simulated provider's report on its next dispatcher
run (`nsure.communications.simulated-delivery-reports`, on by default because no real provider ships). Every step,
staff action and raw provider report is kept in the message's trail (`GET /communications/messages/{id}`), with the
message's purpose and the basis on which its recipient was chosen. Approved `INTERMEDIARY` templates go to the active
agent servicing the policy and may use references only. An approved template is withdrawn by one user and confirmed by
another. A reply from an unverified sender is a verification task: it is linked to a customer only once someone records
how the sender was verified. The bus carries `CommunicationRequested`, `MessageDelivered`, `MessageFailed` and
`InboundMessageReceived`, with references only.

## Claims, Care Cash and finance controls (SH05, SH04, SH08)

- **Claims**: approving while mandatory evidence is not on file needs `evidenceOverrideReason`, kept on the claim and its
  decision (a warning, not a block). A payout below the cover is recorded as `PARTIALLY_APPROVED`. An approval not yet
  sent can be reopened (its limit reservation is released). A settled claim is closed (`/close`, SETTLE_CLAIM) once no
  reserve or limit reservation is left and no reinsurance recovery is still expected (or it is retained with a note).
  `GET /portfolio/claims/{ref}/financials` also returns the cover as at the event date and the claim's recoveries.
- **Care Cash payments** follow the claim payout: `/payment` sends a numbered instruction (PAYMENT_SENT), `/payment/confirm`
  settles it (PAID, ContractualBenefitPaid), `/payment/failed` records the provider's reason (PAYMENT_FAILED).
- **Payout instructions** (`payment/PayoutService`, NS-SH05-007, §09, NS-TXN-003): a claim approval (or Care Cash payment)
  creates and approves a `pay_instruction` (unique `PI-` reference, idempotency key, one live instruction per benefit) in
  the same transaction. `pay` submits it to the **simulated** bank rail (`SimulatedBankRail`, no provider; decision D12):
  Created → Approved → Submitted → Pending → Settled / Failed / Returned, or Unknown after
  `nsure.payouts.unknown-after-minutes` (60) without an answer; Unknown is reconciled by status enquiry
  (`/payments/payouts/{ref}/reconcile`) before any retry. Callbacks (`POST /payments/payouts/callback`, MANAGE_INTEGRATION)
  are kept by event id: a repeat is DUPLICATE with no effect, a contradicting one opens an exception without changing
  state. A returned settled claim payout reverses the limit consumption (corrective REVERSED entry), re-reserves it and
  raises ClaimPaymentReturned. Rejected, returned, unknown or contradicted instructions are listed at
  `GET /payments/payouts/exceptions`; a claim with an open payout exception cannot be closed. The demo console is
  `POST /payments/payouts/{ref}/simulator` {action: SETTLE, REJECT, RETURN, SETTLE_SILENTLY, TIMEOUT, REPEAT}.
- **Claim calculation** (NS-SH03-004, NS-SH05-002): a claim pays the sum assured in force on the event date; the
  financials show the calculation (deductions: premiums due on or before the event and unpaid — demo rule; limit cap;
  most payable). Approval defaults to the most payable, refuses more than the eligible amount, needs `reason` for a partial
  approval and `exclusionNote` when the policy has underwriting terms (which also stop STP). Decisions keep the
  calculation trace with an input hash. Claims record `source` (STAFF, PHONE, EMAIL, BRANCH, PORTAL, INTERMEDIARY,
  EMPLOYER, LENDER).
- **Care Cash rules** (section 07): every count, cap and waiting period is an effective-dated `cc_rule_set` version
  (`/care-cash/rules`, propose UPDATE_PRODUCT, approve ACTIVATE_PRODUCT by someone else); v1 holds demo defaults (D04).
  Events record the insured life, rule version, linked readmission, anniversary split, procedure, death evidence and
  waiver window; `/events/{ref}/reverse` and `/policies/{ref}/opening-days` exist.

## Product release and rating (SH02, SH03)

- A product configuration (`/portfolio/product-configs`) names its catalogue product and plan, typed rules
  (`GET /portfolio/product-rules`: type, unit, range, owner) and optionally a rate table. Lifecycle: Draft → In review →
  Approved → Scheduled/Active → Withdrawn (`/{ref}/submit|approve|reject|activate|withdraw|rollback`). The release
  checklist (`/{ref}/checklist`) needs the refund, termination and age-basis rules, rates, wording and an approved
  PolicyIssued template, posting rules (`nsure.product-release.required-postings`), a commission rule for broker sales,
  and approved golden cases that pass. Approval (not the maker) freezes the release manifest and checksum; activation
  publishes the plan, main-insured entry ages and a product terms version, so quoting sells it within those ages;
  withdrawal takes the plan off sale. Packages: `GET /{ref}/package` (signed, HMAC with
  `nsure.product-packages.signing-key`, a demo key by default) and `POST /portfolio/product-configs/import`.
- Golden cases (`/{ref}/golden-cases`, approval needs PUBLISH_RATE_TABLE and another person) also gate rate publication:
  a rate version that changes an approved result is refused until a revised baseline is approved.
- Quotes accept `effectiveDate`, `currency`, `rateTableVersion` and `productVersion` and refuse mismatches;
  `nsure.rating.manual-premium-allowed=false` refuses plan-less premiums for products sold through plans.
- **Controlled refunds** (`/finance/refunds`, AT-SH10-01): raised with a reason, approved and paid by someone else — never
  the maker, whatever roles they hold. `RefundControls.raise(...)` is the entry point for modules that owe a refund.
- **Spec-named events** added beside the older names: ClaimRegistered, ClaimAssessed, ClaimDeclined, ClaimPaymentSettled,
  ReceiptConfirmed, RefundSettled, CommissionReleased, ReinsuranceBordereauSubmitted, RecoveryReceived, JournalPosted,
  FinancialExceptionRaised, GlBatchAccepted and PeriodClosed.

## Money workflows on demo data (SH04, SH06, SH07, SH08)

Every value below marked *demo default* stands in for an insurer decision (D02, D07–D10, D12) and lives in
`application.yml` (`nsure.collections.*`, `nsure.distribution.*`, `nsure.reinsurance.*`, `nsure.finance.*`) or in
seeded, editable records. Simulated rails (debit orders, payouts, corporate GL) run only where the payment simulators
may run (not under `prod` unless `nsure.payments.demo=true`). Use `admin` as maker and `secadmin` as checker.

- **Collections (SH04)** — Finance › Billing: run billing, open a policy, add a debit-order or wallet mandate (copied
  automatically from the application's mandate when there is one). Finance › Debit orders: prepare a run, a second
  person approves it, send it to the simulated bank and read its response (per instruction: collected, unpaid or no
  answer; *demo default* account ending 99 = unpaid, 98 = pending). A confirmation settles the instalment (receipt,
  allocation, ReceiptConfirmed); unappliable money goes to suspense; a simulated bank return reverses the receipt and the
  transaction becomes REVERSED or RETURNED. Staff reversals (Billing › Receipts) and refunds need a second person;
  refunds verify the destination (the mandate on file, or a recorded check) and pay through a numbered payout
  instruction. A cooling-off cancellation raises its premium refund. Receipts may quote an instalment reference or be
  matched by the payer's account; overpayments pay whole premiums oldest-first and leave the rest in suspense.
  Debit-order premiums fall due on the debit day (next working day of the business calendar).
- **Commission (SH06)** — accrual on each premium (receipt, rule, agreement and trace), exception queue for premiums
  that earned nothing, statements issued by one person and approved by another, payment batches released by a third
  look, clawback of the reversed receipt's own commission, of all accruals on cancellation and of initial commission on
  a lapse within the agreement's clawback period (*demo default* 12 months), negative statements carried forward,
  versioned agreements, sales blocked for suspended/lapsed/expired intermediaries, transfers approved and effective
  from their date.
- **Reinsurance (SH07)** — exposure ceded at issue and on benefit change, per life, under the treaty in force on the
  event date; excess over treaty capacity (*demo default* TRT-00001 BWP 300,000 per life) goes to the facultative queue
  (offer, then a second person records the acceptance); premium and claims bordereaux with acknowledgement, correction
  and settlement; recoveries expected at claim approval with disputes and approved write-offs; treaty versions,
  participants (shares must total 100%) and an excess-of-loss model; a monthly reconciliation to the subledger.
- **Subledger (SH08)** — product-specific posting rules with cost centre and an approved failure mode (BLOCK refuses
  the business action), journal dimensions, NOT_POSTED recognition-basis rules, a simulated corporate GL keyed by batch
  id (accept, reject or a lost answer resolved by checking the batch id), a period close report by category, reopening
  authorised by a second person, soft-close blocking manual journals, and aged receivables/payables.

## Demo-round additions: party, documents, communications, service desk, security, partner portals (WP e)

Values marked as demo defaults are starting points for the insurer's decisions, changeable where shown.

- **Party master (SH01)**: `/portfolio/parties/*` duplicates (deterministic rules plus a Jaro-Winkler name match,
  `nsure.party.match.name-similarity` 0.9) and merges requested by one person and approved by a data steward
  (`APPROVE_PARTY_MERGE`, Super Admin and Compliance & Auditor) who is someone else; approval moves every
  `customer_ref` table and the merged reference resolves to the survivor. KYC verification first screens the customer
  with the **simulated** watchlist (`pty_watchlist`, demo rows): a hit needs an EDD review by someone other than the
  screener, a provider error is never clearance; source, reference and expiry (`nsure.kyc.review-years` 5) are kept and
  the periodic review is queued. NS-14: verifying needs a released Omang or passport on file (the document and
  its hash are recorded with the maker and verifier), and the verifier must be neither who added the customer
  (`ins_customer.onboarded_by`) nor who uploaded the evidence. Missing evidence is passed only with the break-glass
  `OVERRIDE_KYC_EVIDENCE` and a written reason; independence is never waived. `nsure.kyc.evidence-required` and
  `nsure.kyc.independent-verification` (both on) exist so older tests can switch them off.
  NS-15: staff never type a customer's portal password. Add customer with a username creates the login switched off
  and queues a single-use invitation (`sec_portal_invite`, token kept only as a SHA-256 hash, `nsure.portal.invite-ttl-hours`
  72) through the message queue; the customer chooses their password at `/#/activate?token=…`
  (`POST /public/portal-invite/check|accept`). `POST /portfolio/customers/{ref}/portal-invite` sends a new one and revokes
  the old; staff views hide the token, and a used, replaced or expired link is removed from the message log
  (`nsure.portal.invite-cleanup-cron`). Only dev/demo installations also show the link on screen.
  Email/phone changes need a one-time code on the new contact and a second person;
  addresses, alternative identifiers, dated relationships and delegations (an expired delegation gives no portal
  access). `/portfolio/customers/{ref}/view` is the permission-filtered customer view. Events add PartyUpdated and
  ContactVerified.
- **Documents (SH09A)**: identity and service-case evidence join the upload quarantine (reviewer also needs the owning
  record's permission); a simulated check rejects the EICAR test signature (`nsure.documents.simulated-scanner`).
  Single-use links (`/portfolio/document-links`, `nsure.documents.link-minutes` 10) bound to their requester;
  second-person disposal of documents past retention (`/ops/documents/disposals`); generation templates
  (`/portfolio/document-templates`) validated and published by a second person with the sample's hash.
- **Communications (SH09B)**: transient provider errors back off (`nsure.communications.retry-base-seconds` 30,
  `retry-max-seconds` 900, `max-attempts` 3), permanent ones go straight to the failed queue; purpose rules
  (`com_purpose_rule`) decide fallback to Email/SMS with consent and a verified contact, logged either way; the
  event-to-recipient matrix (`com_recipient_rule`) covers customer, intermediary and lender; SMS channel; WhatsApp
  templates also need the simulated provider's approval; purpose choices and marketing consent carry evidence.
- **Service desk (SH10)**: SLA in working hours of the business calendar under the workflow version the case opened
  with; pauses only for approved reasons (`svc_pause_reason`) with evidence and a resume date, some approved by a
  supervisor; coded resolutions and complaint outcomes; escalation levels (`svc_escalation_rule`) and unowned alerts
  (`nsure.service-desk.escalation-cron`, `unowned-alert-hours` 4); case evidence. Workflow definitions keep versions.
  Claim approval authority can be delegated for at most `nsure.approval.max-delegation-days` (30).
- **Security (SH11)**: partner portals close at once when the partner is suspended/lapsed/closed or the link's
  `valid_until` passes; health evidence needs `READ_HEALTH_EVIDENCE`; identity numbers are masked for staff without
  `KYC_CUSTOMER`; log messages are redacted (`logback-spring.xml`); customer password recovery
  (`/public/password-reset`); the messaging webhook secret has no default outside dev/demo.
- **Partner workspaces (spec 04)**: `/ops/portal/submissions` (agent application, employer census/joiner-leaver/
  renewal data, lender loan with borrower consent and the credit-life purpose, balance file, credit claim) are checked
  against the partner's scope and processed by staff through the owning module (`/ops/portal-requests/{ref}/process`);
  agents quote for clients in their own book (`/ops/portal/quote`).

## Operations, contracts and quality evidence (audit round 11)

| What | Where | Requirement |
|---|---|---|
| OpenAPI description of every endpoint | `GET /api/v3/api-docs` (READ_INTEGRATION) | NS-API-003, NS-NFR-008 |
| Request, JVM and database metrics | `GET /api/actuator/metrics` (READ_INTEGRATION); `/api/actuator/health` stays public | NS-NFR-001, NS-NFR-007 |
| Installation currency | `nsure.insurer.currency` (`InsurerCurrency`) used by journals, instalments, GL batches, payouts, reconciliation and money text | NS-SH08-001, NS-DAT-003 |
| Backup, restore and restore test | `ops/recovery/` scripts and `RECOVERY_RUNBOOK.md` (RPO 15 min / RTO 2 h targets) | NS-NFR-003 |
| Requirements trace matrix | `docs/TRACE_MATRIX.md`, regenerated by `node ops/trace-matrix.mjs` from `docs/requirements-baseline.json` | NS-QA-002 |
| Security scanning in CI | `.github/workflows/security.yml` (CodeQL, dependency review, SBOM) and `.github/dependabot.yml` | NS-SH11-007 |

## Audit round 12 additions

| What | Where | Requirement |
|---|---|---|
| Documents encrypted at rest (AES-256-GCM, key id per file, rotation by `POST /ops/documents/re-encrypt`) | `NSURE_DOCUMENT_KEYS`, `NSURE_DOCUMENT_ACTIVE_KEY`; `DocumentFiles` | NS-SH09A-006, NS-SH11-004 |
| Job-run registry: every scheduled run recorded with owner and outcome, one run per job at a time, audited manual restart | `GET /ops/jobs`, `/ops/jobs/runs`, `POST /ops/jobs/{job}/run`; Integration → Scheduled jobs | NS-OPS-001 |
| Commission and reinsurance extracts; schema versions, run parameters and correction lineage | `POST /platform/extracts` | NS-SH08-007, NS-SH13-006 |
| Controlled import of approved actuarial results (second person) | `/platform/actuarial-results` | NS-SH08-007 |
| Closing a period with open items needs a second CLOSE_PERIOD holder | `POST /finance/periods/{code}/close/approve` | AT-SH08-03 |
| General rate limiting per signed-in user or address (requests and writes per minute) | `nsure.rate-limit.requests-per-minute`, `writes-per-minute`; `RequestBudgetFilter` | NS-NFR-010 |
| Privacy (data-subject) requests and fraud referrals; an open referral holds claim approval | `/compliance/...`; Administration → Compliance | NS-SH11-006 |
| External identifier cross-reference and staged legacy customer loads | `/migration/...`; Administration → Migration | NS-DAT-001, NS-MIG-001 |
| Facultative acceptance before cover starts | `FacultativeGate` (`nsure.reinsurance.facultative-gates-activation`) | NS-SH07-002 |
| Category amendments approved by a second person | `/group/schemes/{ref}/category-amendments` (`nsure.group.category-amendment-approval`) | NS-GL02-002 |
