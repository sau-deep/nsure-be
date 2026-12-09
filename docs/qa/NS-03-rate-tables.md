# Nsure 03: rate table creation, approval and notice scheduling

This covers findings NS-09, NS-10 and NS-11 from `Nsure_UI_Test_Report_2026-12-07` (tested BE b708f9f / FE 054063a).
It is sequence 03 of 10. It uses the plan identity and cover-basis contract from Nsure 02: a plan is a `CoverTier`,
and a rate version is priced for the main insured's cover. Scope is demo/QA only, with no production changes. Every
rule is enforced on the server. The frontend shows what the server answers, and its own checks only warn earlier.

Repositories: backend `sau-deep/nsure-be` (branch `ns-03-rate-tables`), frontend `TechBulls-Sais/Nsure-fe` (branch
`ns-03-rate-tables`).

## NS-09: a new product could not get a rate table (High)

**Reproduced in code.** `RateTableController` had no root POST. Tables existed only from seed data, so a product
released through Product studio was priced at its flat premium and could never be age-rated.

**Change (backend)**

- `POST /admin/rate-tables` (CREATE_RATE_TABLE) returns 201 and a `Location` header. The body is
  `{product, plan, currency, coverBasis, rows | csv}`.
  - The product and plan must exist. Otherwise the request is refused with 400 on that field.
  - A plan has at most one table. The tier is locked, and the unique constraint `uk_ins_rate_table_tier` backs this
    up. A second table for the same plan is refused with 409.
  - `currency` must be the installation's (`nsure.insurer.currency`, default BWP).
  - `coverBasis` must be greater than 0, with at most 2 decimals. Every Main Insured cover must equal it.
  - Rows go through the same validation as every draft: life type, age bands with no overlaps or gaps per life type,
    and amounts with at most 2 decimals within the column maxima.
  - A CSV import is the alternative to rows (not both). A CSV row for another product or plan is refused.
  - The ref is the next `RT-%05d`. The table is created with draft v1 (source MANUAL or IMPORT) and the evidence
    entry "Created rate table". If the request is refused, nothing is created.
- The summary and detail views now show `currency`, `coverBasis`, `createdBy` and `latestStatus`.

**Change (frontend)**: "New rate table" is shown to users with `rate.create`. The plan list offers only plans
without a table. The cover basis is prefilled from the plan. There is a grid or CSV mode. Create stays disabled
while a band, decimal or cover problem remains. The list labels a table that has only a draft as "Draft only".

## NS-10: the notice date was typed at approval and could be back-dated (High)

**Reproduced in code.** The approval body carried `noticeIssuedAt`, and the only check was "effective ≥ that date +
90". An approver could type any past date, so a re-rate could go live the same day. Nothing tied the notice to the
rates.

**Change (backend)**

- **Notice evidence is recorded on the version and cannot be changed.**
  `POST /admin/rate-tables/{ref}/versions/{v}/notice {evidenceRef, channel, issuedOn}` (UPDATE_RATE_TABLE) writes
  `ins_rate_notice`. The record carries the SHA-256 hash of the version's rates, the recorder and the server
  time.
  - `issuedOn` must not be after today's business date.
  - `issuedOn` must not be before the day the rates were last written (`content_at`).
  - `issuedOn` must not be older than `rate.notice_record_days` (default 5, range 0–30).
  - The channel is LETTER, EMAIL, SMS or PORTAL. The evidence ref is 3–60 characters.
  - An evidence ref already used for any re-rate is refused with 409, case-insensitive. So is a second notice for
    the same rates.
  - Editing the rates changes the hash, so an old notice no longer counts.
- **Approval does not accept a typed notice date.** A body `noticeIssuedAt` gets 400 on that field.
  - A re-rate needs a recorded notice for the current hash and an effective date ≥ `issuedOn + rate.notice_days`
    (default 90). Otherwise the request is refused with 409: "A re-rate needs N days' written notice: …".
  - A first version needs no notice.
- **An exception needs a separate approval.**
  - `POST …/notice-exception {reason}` requests one: the version must be Pending approval, and the reason at least
    10 characters.
  - `POST …/notice-exception/decision {approve, note}` decides it. This needs the new segregated permission
    `APPROVE_RATE_NOTICE_EXCEPTION`, held by Compliance & Auditor and not by Super Admin. The decider must not be
    the requester, the author or the submitter, and the approver must not be the decider.
  - Each step goes into the audit trail (EvidenceChain), and the exception is tied to the hash.
- **Scheduled publication is per table and idempotent.**
  - `publishDue` runs on the Africa/Gaborone business date (`BusinessTime.today()`). A null date is refused.
  - Each due version runs in its own `REQUIRES_NEW` transaction. The table row is locked (`PESSIMISTIC_WRITE`) and
    the version re-read. A version that is no longer Scheduled or not yet due is skipped.
  - Eligibility is checked again: the approval, no self-approval without break-glass, no gaps, and the notice or
    exception still matching the hash and the notice period.
  - Publishing closes the live version and writes `published_event_key = rate-version-published:{label}`, which is
    unique. It emits `RateVersionPublished` to the outbox once, with the same key.
  - A failed row rolls back alone, stays Scheduled for the next run, and the run reports it.
  - The job never approves anything and never publishes a draft or a pending version.
  - Publication does not reprice issued policies.

**Change (frontend)**

- The Approve dialog has no notice date field. Its earliest date is the server's `earliestEffectiveFrom`.
- A re-rate shows a "Written notice to policyholders" panel and a Record notice dialog. The dialog's issue date is
  limited to the content date through today, and the record is shown as read-only once made.
- Request exception and Decide exception are offered only when the server permits them.

## NS-11: the author was offered Approve (Low)

**Reproduced in code.** The Approve button showed whenever the user had `rate.publish`. The server refused the
author with 403 only after the dialog was filled in.

**Change**

- Each version returns `permittedActions` and `blockedActions`, with the reason. Four-eyes treats the creator and
  the submitter as authors.
- `versionButtons` builds the workflow bar from those lists. The author sees Approve disabled with "You authored or
  submitted this rate version, so a second approver must action it."
- Against an older server without those lists, the frontend still blocks the author's own approval. Break-glass
  (`PUBLISH_OWN_RATE_TABLE` plus a reason) is unchanged and is the only way an author approves.

## Migration and config

- `262-rate-table-creation-notice.yaml`:
  - `ins_rate_table`: adds currency (default BWP), cover_basis, created_by and created_at, plus the unique
    `uk_ins_rate_table_tier`.
  - `ins_rate_table_version`: adds created_at, content_at, notice_id, notice_days, notice_exception_id and
    published_event_key (unique). Existing rows are backfilled: timestamps from updated or submitted, and event
    keys for published and superseded versions.
  - New tables `ins_rate_notice` and `ins_rate_notice_exception`.
  - Control `rate.notice_record_days` (DURATION, 5, range 0–30).
  - Permission `APPROVE_RATE_NOTICE_EXCEPTION` granted to Compliance & Auditor.
- Unchanged defaults: `rate.notice_days` 90, `nsure.insurer.currency` BWP, and `nsure.insurer.timezone`
  Africa/Gaborone in production.

## Automated tests

Backend, `RateTableCreationNoticeApiTest` (new):

| Test | Finding |
| --- | --- |
| `aNewProductGetsItsOwnAgeBandedRateTable` | NS-09 |
| `creationValidatesThePlanCurrencyBandsAndAmountsAndCreatesNothingWhenRefused` | NS-09 negative |
| `aBackdatedOrTypedNoticeIsRefusedAndAFutureVersionIsNotLiveEarly`: back-dated, future and stale notices refused; evidence reuse refused; not live before the date; a rerun publishes once with one event; policies unchanged | NS-10 negative |
| `aNoticeExceptionNeedsASeparateComplianceApproval` | NS-10 |
| `theAuthorIsNotOfferedApprovalAndCannotApprove` | NS-11 |
| `concurrentRunsPublishOnceAndAFailedRowStaysScheduledForRetry` | NS-10 scheduler |
| `aRunWithoutABusinessDateIsRefused` | NS-10 scheduler |
| `rateWrittenJustAfterGaboroneMidnightIsDatedThatBusinessDay` | NS-10 business date |

`RateTableApiTest` is updated: the typed notice is refused, the notice is recorded first, and the scheduled version
publishes on its date through `publishDue`. `ProductReleaseApiTest` now records the notice before approving the golden-case re-rate, and drops the overrideReason, which is only valid with break-glass. `FoundationApiTest` expects 11 seeded controls.

Full backend suite: 985 tests. The two failures in the first run were the tests above; both now pass.

Frontend, `tests/rateTables.test.mjs` (12 tests): NS-11 buttons for the author, another approver, an older server and
unknown actions; NS-10 approval body, earliest date and notice date bounds; NS-09 creatable plans, form problems,
payload and create endpoint.

## QA evidence (local build, 09 Dec 2026)

The run used the backend on H2 (port 8104) and the frontend dev server (port 5194), with demo users signed in with
the seed password and OTP.

1. **NS-09.** As `configurator`, New rate table → Term Life – Gold. The plan list showed only plans without a table,
   and the cover basis was prefilled with 1,000,000. A premium of 720.255 kept Create disabled. Corrected to 720.25,
   the result was "RT-00105 is created with draft v1 … It is not live: submit it for approval."
2. **NS-11.**
   - The configurator submitted v1; they have no `rate.publish`, so Approve showed "Needs rate.publish."
   - The `actuary` saw Approve and Reject enabled. They approved v1 effective today with "This is the table's first
     version: no notice is needed.", and v1 became live.
   - The actuary scaled the rates by 1.05 to make v2 and submitted it. Their Approve was disabled with "You authored
     or submitted this rate version, so a second approver must action it."
3. **NS-10.**
   - On v2 the notice panel showed "Not recorded yet. A re-rate needs 90 days' written notice …".
   - The Record notice dialog limited the issue date to 09 Dec 2026 (the rates' date) through today. Notice
     LTR-RT105-0001 (letter, issued 09 Dec 2026) was recorded: "It can take effect from 09 Mar 2027."
   - As `admin`, calling the API directly:
     - effective 2027-03-08 → **409** "A re-rate needs 90 days' written notice: effective from 2027-03-08 is before
       2027-03-09 …";
     - a body `noticeIssuedAt` → **400** "A notice date typed at approval is not accepted. …".
   - Approve and schedule at 09 Mar 2027 → "Scheduled for 09 Mar 2027 · not live yet". v1 stays the live price.
