# Nsure 08: policy renewal and endorsement lifecycle with effective-date jobs

This covers findings NS-27, NS-28, NS-29, NS-30 and NS-31 from `Nsure_UI_Test_Report_2026-12-07` (tested BE b708f9f /
FE 054063a). It is demo/QA scope only, with no production changes. Every control is enforced on the server. The
frontend only decides what it shows and which buttons it offers.

## Effective-date work (all findings)

`ServicingJobs.daily()` (`nsure.servicing.review-cron`, default 01:35) now runs `DueWorkRunner.run("system")`:

1. apply approved, consented individual renewals that are due;
2. propose renewals for term policies inside their product's lead time;
3. apply approved endorsements whose effective date has come (`SCHEDULED`);
4. apply approved group renewals on their anniversary.

The date is the insurer's business date (`BusinessTime.today()`, Africa/Gaborone).

- **One key per action:** `svc_due_work.action_key` is unique (for example `ENDORSEMENT_APPLY:END-…`, or `RENEWAL_PROPOSE:POL-…:<term end>`). Each
  item runs in its own transaction, which locks or inserts its key row and flushes it. A second runner, on another
  node or after a restart, finds the key and skips it, so nothing applies twice.
- **Locking:** the existing `JobRunRegistry` lock and run history still wrap the scheduled method. Renewals carry a
  `@Version`, and the policy and endorsement rows are re-read under the item's transaction.
- **Retry with backoff:** a technical failure is `FAILED`, retried after `nsure.servicing.due-work.backoff-minutes`
  (15) × attempts, up to `max-attempts` (3).
- **Exception queue:** a business refusal, or the last failed attempt, is `EXCEPTION`. People see it under Servicing →
  Effective-date work and can **Retry** or **Resolve** it, with a note.
- **No bypass:** the run applies only what a person already approved, and only while consent is valid. It never
  approves anything itself.

## NS-27: individual policies had no renewal

**Reproduced in code.** `ServicingService.endCoverAtTerm` only expired a term policy. There was no renewal record,
consent or approval.

**Change**

- New `pol_renewal` table and `PolicyRenewalService`. The lifecycle is PROPOSED → ACCEPTED (the policyholder's consent
  and its evidence, recorded by servicing) → APPROVED (by a different person with APPROVE_ENDORSEMENT) → APPLIED on
  the term end. A proposal can also end as DECLINED, NOT_RENEWABLE, CONSENT_EXPIRED or LAPSED.
- Renewal terms reprice the same plan at the ages on the renewal date, keep the underwriting loading, and record the
  basis.
- Consent is valid for `nsure.servicing.renewal.consent-valid-days` (90). If it has expired on the day the renewal is
  due, the renewal is not applied, and the item goes to the exception queue.
- At term end without an applied renewal, the policy ends as **MATURITY** where the product has a maturity benefit
  rule, otherwise as **EXPIRY**. Open proposals become LAPSED.
- `prod_servicing_rule.renewal_allowed` defaults to true for products with term options. `renewal_lead_days` defaults
  to 60.

**Evidence** (`RenewalEndorsementLifecycleTest`)

- `ns27_aTermPolicyIsProposedOnceRenewsOnItsDateWithConsentAndApprovalAndOtherwiseExpires`:
  - running the proposal twice creates one renewal;
  - the consent recorder cannot approve (403);
  - nothing applies before the date;
  - two concurrent runners on the date apply it exactly once; the cover end moves a full term;
  - running again changes nothing.
- `ns27_aRenewalWhoseConsentExpiredIsNotAppliedAndTheTermEnds`:
  - expired consent → CONSENT_EXPIRED, an EXCEPTION item, and the policy ends as EXPIRY;
  - Resolve closes the item.

## NS-28: a group renewal took effect today, mid-year, and a -60% change was accepted

**Reproduced in code.** `decideEvent(RENEWAL)` applied the renewal at once (`renewByRateChange`). Any rate change was
allowed.

**Change**

- `nsure.group.renewal.on-anniversary` (true): an approved renewal is **SCHEDULED** for the scheme anniversary, and
  the due-work run applies it on that day.
- A request with an `effectiveDate` other than the anniversary is refused with 422 ("takes effect on the scheme
  anniversary"). A request with no date is set to the anniversary.
- A change beyond ±`max-rate-change-percent` (90) is refused with 422.
- A change of ±`actuarial-threshold-percent` (25) or more goes to **AWAITING_ACTUARIAL** after approval. It needs
  `POST /group-life/events/{ref}/actuarial-decision` from a holder of PUBLISH_RATE_TABLE, who must be neither the
  requester nor the approver. A note is mandatory.
- Only one renewal per scheme may be open or scheduled.

**Evidence**: `ns28_aGroupRenewalIsScheduledForTheAnniversaryAndALargeCutNeedsAnActuary` uses SCH-001 at -60%:

- a mid-year date is refused (422), and so is a -95% change (beyond the 90% limit);
- after approval the renewal is AWAITING_ACTUARIAL, and the premium and policy year are unchanged;
- the requester cannot sign off (403);
- after the actuary signs off it is SCHEDULED, and still unchanged;
- on the simulated anniversary it is APPLIED once, and a second run is skipped.

## NS-29: changing the sum assured only switched plans, offered other products' plans and failed on single-plan products

**Reproduced in code.**

- The frontend offered a fixed list: Bronze, Silver and Gold.
- The backend looked plans up by name across all products.
- A policy with a plan could not take an amount.

**Change**

- `GET /servicing/policies/{ref}/endorsement-options` returns:
  - the product's own plans;
  - whether a custom amount is allowed, with its minimum and maximum;
  - the loading that is kept;
  - readable type labels.
- A SUM_ASSURED request takes a plan **or** an amount, never both:
  - a plan must belong to the policy's product (otherwise 422);
  - asking for the current plan is refused;
  - a custom amount is allowed where `prod_servicing_rule.custom_cover_allowed` is true, or by default on a
    single-plan product, within `custom_cover_min` and `custom_cover_max`. The defaults are 1000 and 10 × the plan
    cover;
  - a multi-plan product without the flag "offers fixed plans only" (422).
- A custom amount is priced on the policy's plan (rated per life on the product's rate table, or the flat plan
  premium), scaled in proportion to the amount.

**Evidence**: `ns29_aSinglePlanProductTakesACustomAmountWithinItsLimitsAndOtherProductsKeepTheirOwnPlans`:

- another product's plan → 422;
- an amount on a fixed-plan product → 422;
- a custom amount within limits on a single-plan product is priced;
- above the maximum → 422;
- a decrease routes to APPROVAL.

## NS-30 (POL-10843): Bronze→Gold lowered cover, dropped the 50% loading, applied at once and showed -2.50 commission

**Reproduced in code.**

- The Gold change set the policy amount, but left the life covers and the plan premium on the old basis.
- The loading from underwriting (`ACCEPT_WITH_TERMS`, 50%) was not used.
- The commission was a flat percentage of the premium change, even with no intermediary.

**Change**

- New premium = base premium on the new plan (rated per life on the rate table, or flat) × (1 + loading%) + active
  riders.
- The loading is the latest applied endorsement's, or else the issuing underwriting case's. It is stored on the
  endorsement.
- Applying the change updates every insured life's cover and premium, and the rate-table version. A correction
  restores them.
- A risk increase is measured against the lower of the policy's sum assured and the main life's cover. It goes to
  underwriting. With `nsure.servicing.endorsement.independent-approval` (true), underwriting's acceptance moves it to
  PENDING_APPROVAL, and a different person approves. The underwriter cannot approve it as well (403).
- The commission effect uses the policy's assigned, active intermediary and a matching commission rule. With none,
  it is 0.00 and the preview says why ("No commission effect: no intermediary is assigned…").
- The preview lists the approvals in order. Nothing changes until the last one.

**Evidence**:

- `ns30_aLoadedBronzeToGoldChangeKeepsTheLoadingIsUnderwrittenThenApprovedAndMovesNoPhantomCommission`:
  - POL-10843 is reproduced: a Bronze policy with a 50% underwriting loading and no intermediary;
  - the preview shows the Gold cover, a premium of the unloaded Gold premium × 1.5, loading 50 and commission 0.00;
  - it routes to UNDERWRITING → PENDING_APPROVAL; the underwriter cannot approve it as well;
  - a second person approves → APPLIED, with the life cover equal to the Gold cover.
- `ns30_anApprovedFutureDatedChangeWaitsForItsDateAndIsAppliedOnce`:
  - a future-dated change is SCHEDULED and does nothing before its date;
  - concurrent runners on the date apply it exactly once.

## NS-31: Confirm was possible after a failed preview; RIDER and BENEFICIARY showed raw

**Reproduced in code.**

- `POST /endorsements` re-planned without reference to any preview.
- The confirm button was always enabled.
- `TYPE_LABEL` had no RIDER or BENEFICIARY.

**Change**

- Each preview is stored as `pol_endorsement_preview`, with:
  - a reference (`EPV-…`);
  - the policy revision it priced;
  - a SHA-256 hash of the request;
  - an expiry of `nsure.servicing.endorsement.preview-minutes` (30).
- With `preview-required` (true), a confirmation must name that `previewRef`. The server refuses:
  - an unknown preview → 422;
  - a preview of another policy → 422;
  - a preview that was already used → 409;
  - an expired preview → 409;
  - a policy changed since the preview → 409;
  - a request different from the one previewed → 409;
  - a re-priced result at approval that differs from the preview → 409.
- An invalid date returns 422 "The effective date must be a valid date (yyyy-mm-dd)."
- In the frontend:
  - Confirm is disabled, with the reason shown, until a preview has passed for exactly what the form says, and while
    it is unexpired. Any edit to the form clears the preview.
  - Every type and status has a readable label, including "Add a rider", "Add a beneficiary" and "Approved, applies
    on its date".

**Evidence**:

- `ns31_aFailedStaleOrDifferentPreviewCannotBeConfirmed` covers a failed preview, a bad date, a different request, a
  stale revision, an expired preview, then a fresh preview that applies, which cannot be confirmed a second
  time (409).
- Frontend `tests/servicing.test.mjs` (16 tests) covers the labels, the confirm blocker, product-scoped choices,
  custom limits, the loading and commission display, renewal actions and the actuarial threshold.

## Retest steps (demo data)

1. Sign in as `ops1` (servicing). Open Servicing → Policies → a Bronze policy → Change of cover.
   - Only that product's plans are listed.
   - Confirm is disabled with "Preview the change first."
   - Preview Gold: the preview shows the Gold cover, the loading kept, "No commission effect…" and "After you
     confirm: underwriting…, then a second person approves."
   - Change the plan: Confirm is disabled again.
2. Confirm. The endorsement is "With underwriting". Sign in as an underwriter and accept it. It is "Awaiting
   approval". The same underwriter cannot decide it again. Sign in as `secadmin` and approve it: Applied.
3. Servicing → Renewals: record the policyholder's acceptance as `ops1`, then approve as another user. Servicing →
   Effective-date work → Run due work now applies it on its date. A failed item can be retried or resolved.
4. Group Life → Renewals: raise a -60% renewal.
   - No date field is offered; the anniversary is shown.
   - After approval the renewal is "Awaiting actuarial sign-off". An actuary with PUBLISH_RATE_TABLE signs it off.
   - It is "Scheduled for the anniversary", and the scheme premium is unchanged until then.

## Migration and config

`266-renewal-endorsement-lifecycle.yaml`:

- new columns on `pol_endorsement`, `prod_servicing_rule` and `grp_scheme_event`;
- new tables `pol_endorsement_preview`, `pol_renewal` and `svc_due_work`.

The test `application.yml` sets these flags to the old behaviour for older tests: `on-anniversary`,
`preview-required` and `independent-approval` are false. `RenewalEndorsementLifecycleTest` turns them back on.
