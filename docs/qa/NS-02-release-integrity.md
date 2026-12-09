# Nsure 02: product release integrity and catalogue versioning

This covers findings NS-02, NS-04, NS-05, NS-06, NS-07 and NS-08 from `Nsure_UI_Test_Report_2026-12-07` (tested BE
b708f9f / FE 054063a). It is sequence 02 of 10 and builds on Nsure 01 (NS-03, release sign-offs), so the backend
branch is stacked on `ns-01-release-signoffs`. Scope is demo/QA only, with no production changes. Every rule is
enforced on the server. The frontend shows what the server answers, and its checks only warn earlier.

Repositories: backend `sau-deep/nsure-be` (branch `ns-02-release-integrity`), frontend `TechBulls-Sais/Nsure-fe`
(branch `ns-02-release-integrity`).

## Contract for the next tickets (SCRUM-8 rate tables, SCRUM-9 commission)

- **Draft identity.** A configuration's identity is its `ref` (`CFG-…`). Its content version is `version`, which
  changes only when the content changes. A lifecycle step (submit, approve, activate, withdraw, promote) records its
  status against the same version.
- **Plan identity.** A plan is a `CoverTier` (product + plan name, stable id). Its saleable terms are explicit
  revisions in `prod_plan_revision` (`tier_id`, `revision_no`), each with its source (`CATALOGUE_BASELINE`,
  `RELEASE`, `SCHEDULED_RELEASE`, `PLAN_EDIT`), the configuration and version that released it, the manifest
  checksum and the impact review that allowed the change.
- **Cover basis.** A rate table version is priced for the main insured's cover in its published items. A
  configuration or plan edit that offers another cover at those rates is refused. A rate-table task that needs a
  different cover publishes a new rate version priced for it; nothing here blocks that work.
- **API.**
  - `GET /portfolio/product-rate-tables?product=&plan=` (READ_PRODUCT): the tables a configuration sold as product –
    plan may use, with their published version and `coverBasis`.
  - `POST /portfolio/product-configs/{ref}/impact-review {note}` (ACTIVATE_PRODUCT, not the maker, In review only).
  - `GET /portfolio/product-configs/{ref}/checklist` now also returns `stage`, `readyToApprove`, `readyToActivate`,
    `missing`, `permittedActions`, `blockedActions` and `planChange`.
  - `PUT /portfolio/product-configs/{ref}` accepts `expectedVersion`; a stale one is refused with 409.

Final broker and age-rated activation acceptance needs SCRUM-8 and SCRUM-9. This ticket does not wait for them.

## NS-02: releasing onto an existing plan silently changed its cover (Critical)

**Reproduced in code.** `ProductRelease.release` called `CoverTier.release(cover, premium, …)` on an existing plan
with whatever the configuration said. The checklist only said "updates the plan" and passed. Nothing compared the
cover with the rates of RT-00001, which are priced for BWP 25,000. A second path did the same thing with no
checklist at all: `PUT /portfolio/products/{p}/tiers/{t}` (`saveTier`). A Scheduled release also changed the live
plan's terms at once and took it off sale until the effective date.

**Change (backend)**

- **Cover basis at save and release.** If a rate table's published version is priced for a different main insured
  cover, then:
  - a save (create, update, rollback, import) is refused with 400 on field `cover`;
  - submit refuses older rows that already hold such a cover;
  - the checklist's `rates` item fails;
  - `saveTier` is refused with 422.
- **Plan comparison.** The checklist has a blocking item `plan` ("Change to the plan on sale"), and the frozen
  manifest has a `planChange` component. Both compare the plan on sale (its baseline revision) with what the release
  proposes: cover, premium, frequency, rate table and version. The checklist also returns `planChange`, which lists
  the changes and the number of issued policies on the plan.
- **Impact review.** A change to an existing plan needs a review of exactly that change (its hash) for the current
  content version, recorded in `prod_plan_impact_review`. The reviewer needs ACTIVATE_PRODUCT, must not be the maker
  and must write a note of at least 10 characters. Any content change voids the review, and so does a return to
  draft. Approval is refused until the review is recorded. `release()` checks again under the activation lock.
- **Versioned plan terms.** Every release records the plan's next revision with the review id. Migration 261
  records revision 1 of every plan as it was on sale, with its rate table and version. A Scheduled change to a plan
  on sale leaves the plan on sale as it is until `promoteDue` applies the change. Withdrawing a scheduled change
  that never took effect leaves the plan on sale.
- **Issued policies.** They keep the cover and premium they were sold with (`ins_policy.amount/premium`, life
  covers and the pinned terms version). Nothing in this change writes to them.

**Change (frontend)**

- The release drawer has a "Plan on sale vs this release" table (On sale now, revision N / This release, with the
  changed rows marked), a summary that includes the number of issued policies, and a "Record impact review" step
  with a required note.

**Acceptance**

- CFG-007 cannot change Bronze from 25,000 to 300,000 using the 25,000 rates:
  `ns02BronzeCannotBecome300kAtRatesPricedFor25k`. The save is refused on `cover`. A row forced to 300,000 in the
  database fails `rates` and `plan` and is refused at submit. Bronze stays at 25,000.
- `ns02AChangeToAPlanOnSaleNeedsAnImpactReviewAndBecomesARecordedRevision`. The test checks:
  - approval is refused without a review;
  - the maker gets 403, and a note that is too short gets 400;
  - an edit voids the review;
  - after review, approval, sign-offs and activation, the plan is at revision 2 with the review id;
  - issued Bronze policies are unchanged;
  - the active release still shows its baseline, and its manifest matches;
  - `saveTier` cannot move Bronze to 300,000.

## NS-04: the checklist said "passes" while sign-offs it did not list refused activation

**Change.** The checklist lists the functional sign-offs from the draft stage on, as "Needed after approval, before
activation: Finance (eligible: …)". Before approval this line is for information. From approval on it blocks.
`passed` is the verdict for the next step of the stage: approval in draft and review, activation once approved. It
is never true while something that step needs is missing, and `missing` lists those things.

**Acceptance.** `ns04And05TheChecklistListsEverythingActivationNeedsAndOnlyOffersWhatThisUserMayDo`: an approved
release with sign-offs outstanding returns `passed=false`, `missing` names "Functional sign-offs", Activate is not
permitted, and `blockedActions.activate` names Finance. After the three sign-offs it passes.

## NS-05: "Approve release" was never disabled

**Reproduced.** `ProductRelease.jsx` had `disabled={!c.passed && false}`, which is always false.

**Change.** The server returns `permittedActions` and `blockedActions` for the signed-in user. These account for the
stage, the permission, maker-checker, the checklist, the impact review, the sign-offs, and whether this user signed
off. The drawer enables Approve and Activate only when they are permitted. It shows the server's reason in the
button title and in a line under the buttons. If a server sends no `permittedActions`, the drawer falls back to
`passed`.

**Acceptance.** The backend test above checks that a maker and a failing checklist both block Approve, with reasons.
Frontend tests `tests/release.test.mjs` (NS-05) check that the always-false expression is gone and that a blocked
Approve is disabled with its reason.

## NS-06: the effective date defaulted to 2026-10-01

**Change.** The backend default is `BusinessTime.today()`, in both save and import. A new or changed effective date
must be a valid date and must not be before today (400 on `effective`). An unchanged older date on a saved row is
kept. The frontend starts a new configuration on `todayIso()` (the insurer's clock), sets `min` on the date input,
and checks the same rule.

**Acceptance.** `ns06TheEffectiveDateDefaultsToTodayAndCannotBeBackDated` and frontend NS-06 tests.

## NS-07: a rate table of another product was accepted on save

**Change.** Save refuses with 400 a configuration whose:

- rate table does not exist (field `rateTableRef`);
- rate table belongs to another product or plan (field `rateTableRef`; the message names the plan's own table);
- catalogue product does not exist (field `catalogueProduct`).

Submit, rollback and import check the same. The free-text field is now a picker that lists only the plan's own
tables, from `GET /portfolio/product-rate-tables`, with the cover each is priced for.

**Acceptance.** `ns07ARateTableOfAnotherProductIsRefusedWhenSaved` covers RT-00004 on Family Funeral Bronze, an
unknown table, an unknown product and an update. No row is created. The picker endpoint returns only RT-00001,
priced for 25,000.

## NS-08: the version number rose on every lifecycle step

**Change.**

- `version` is the content version. A save that changes no content, and every lifecycle step, keep it. The history
  records each status change against it.
- `ins_product_config.lock_version` (JPA `@Version`) protects edits. A save may name `expectedVersion`, and the
  frontend always does; a stale edit gets 409.
- Every lifecycle step locks the configuration row (`PESSIMISTIC_WRITE`), so a second, concurrent activation waits
  and then finds the release already Active. A lock timeout is answered with 409.

**Acceptance.**

- `ns08LifecycleStepsKeepOneContentVersionAndStaleEditsAreRefused`: Draft, In review, Approved and Active all at
  v1; list, checklist and history agree; a stale edit gets 409.
- `ns08TwoConcurrentActivationsReleaseOnce`: two parallel activations give one 200 and one 409 or 422, one
  ProductActivated event, one plan revision and one terms version.

## Migration and configuration

- `261-release-integrity.yaml` creates:
  - `prod_plan_revision`, backfilled with revision 1 of every plan, including its rate table and version;
  - `prod_plan_impact_review`;
  - `ins_product_config.lock_version`.
- No new properties. Sign-offs stay controlled by `nsure.product.release-signoffs` (Nsure 01).
- A configuration that was Approved before this migration has no `planChange` in its frozen manifest. Its
  activation reports that the manifest changed, so it must be returned to draft and approved again.

## Automated tests

- Backend: `ReleaseIntegrityApiTest` (7 tests, sign-offs on). The existing `ProductReleaseApiTest`,
  `ReleaseSignOffSegregationApiTest` and `ProductConfigReviewApiTest` still pass.
- Full backend suite: 977 tests, 0 failures, 0 errors, 1 skipped (`mvn test`, BUILD SUCCESS, 2026-12-09).
- Frontend: `tests/release.test.mjs` (15 tests, `npm test`).

## QA evidence

Browser walkthrough, 2026-12-09, local demo (frontend on :5192, backend on :8102, seeded demo data,
signed in as `configurator`):

| Finding | What was done | Result |
|---|---|---|
| NS-06 | Create product | Effective date prefilled with the business date 2026-12-09; the picker's minimum is 2026-12-09 |
| NS-07 | Pricing step, catalogue Family Funeral, plan Bronze | The rate table picker lists only `RT-00001 · Family Funeral – Bronze · priced for BWP 25,000` and "None · flat premium" |
| NS-02 | Benefit limit 300,000 with RT-00001, Continue | Refused: "RT-00001 is priced for cover of 25,000. Keep the cover at that amount, or ask an actuary for a rate version priced for 300,000." The API refuses the same save with 400 on field `cover` (`ns02` tests) |
| NS-04 | Release drawer, Family Funeral Plus (In review) | Checklist lists each missing rule by owner, golden cases, and "Functional sign-offs: needed after approval, before activation" with the roles and eligible users |
| NS-05 | Same drawer | "Approve release" is disabled (`disabled=true`), with the reason "Approve is not available: Refund and cancellation rules: …"; the drawer shows "Plan on sale vs this release" (new plan, nothing on sale changes) |
| NS-08 | Configuration list | Active, In review and Draft configurations all show v1 |

The release of a change to an existing plan (Bronze 25,000 → 300,000), the impact review and concurrent
activation are covered by `ReleaseIntegrityApiTest` rather than in the browser, since they need a
second approver and a priced rate version.
