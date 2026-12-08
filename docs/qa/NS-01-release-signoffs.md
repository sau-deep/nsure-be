# Nsure 01: product release sign-offs and configurable maker-checker controls

This covers finding NS-03 from `Nsure_UI_Test_Report_2026-12-07` (tested BE b708f9f / FE 054063a). It is sequence 01
of 10 and sets up the shared maker-checker policy, role identities and audit contract that later tickets build on.
The checklist and button-state integration it touches is finished with SCRUM-6 (NS-04). It is demo/QA scope only,
with no production changes. Every control is enforced on the server. The frontend only decides what it shows and
which buttons it offers, from the server's `allowedActions`.

## NS-03: one Super Admin approved the release and gave all three sign-offs

**Reproduced in code.** Migration 240 granted `SIGN_OFF_FINANCE`, `SIGN_OFF_LEGAL` and `SIGN_OFF_COMMERCIAL` only to
Super Admin. `ProductControls.signOff` refused only the maker (by username). It did not check the approver, and it
did not stop one person signing several functions. It deleted and re-inserted a function's row, so a sign-off could
be overwritten, and it was keyed by version number, not by an approval. Two more paths skipped the sign-offs:

- `PUT /portfolio/product-configs/{ref}` with `status: Active` (`activateFromSave`) never checked them.
- The scheduled `promoteDue` job made a Scheduled row Active without checking anything.

**Change (backend, `sau-deep/nsure-be`)**

- **Immutable revision.** Approving a release opens a `prod_release_revision`. It holds the frozen manifest
  checksum, the version, the maker and the approver (username and user id), the required functions and the
  policy it came from, its status (`OPEN`, `INVALIDATED` or `RELEASED`) and a `lock_version`.
- **Sign-off record.** Each sign-off in `prod_release_signoff` now has a `revision_id`, the signer's `signed_by_id`
  and a `decision` (`APPROVED` or `REJECTED`, plus a note, which a rejection must have). It keeps the function and
  the timestamp as before. The unique key `uk_prod_release_signoff_revision (revision_id, function_code)` means a
  function decides once per revision, and the decision is final.
- **Separation**, compared by user id (`ReleaseSignOffControl`):
  - The signer holds `SIGN_OFF_<FUNCTION>`.
  - The signer is not the maker, and not the approver.
  - The signer has not signed another function of the same revision.
  - The activator signed none of the functions, and is not the maker (existing rule).
  - None of these are settings.
- **Locking.** Each sign-off and the activation take a `SELECT … FOR UPDATE` lock on the revision and bump its
  `lock_version`. Activation then re-checks every rule inside its transaction before it marks the revision
  `RELEASED`.
- **Material change.** A content save, a return to draft or a new approval closes the open revision
  (`INVALIDATED`, audited as "Release sign-offs invalidated"). A manifest component that changed since approval,
  such as a new formula version, refuses both sign-off (409) and activation.
- **Bypasses closed.**
  - Saving a configuration as Active is refused (422) while sign-offs are on.
  - `promoteDue` releases only a Scheduled row with a `RELEASED` revision for its manifest. Otherwise it holds the
    row and records "Scheduled release held".
- **Roles.** Super Admin loses the three sign-off codes. New roles Finance Sign-off, Legal Sign-off and Commercial
  Sign-off each hold `READ_PRODUCT` plus their own code. Demo logins (demo context only, password `password`):
  `finance.signoff`, `legal.signoff` and `commercial.signoff`.
- **Configurable requirement, maker-checker.** `prod_signoff_policy` records which functions sign off. A requirement
  can be set by `PRODUCT` (catalogue product) or `DOMAIN` (risk class), and falls back to `DEFAULT`. The seeded
  default is Finance, Legal and Commercial.
  - A change is a versioned `PENDING` proposal, which needs `MANAGE_SIGNOFF_POLICY` (Super Admin) and a reason.
  - A different person approves or rejects it, with `APPROVE_SIGNOFF_POLICY` (Compliance & Auditor). A rejection
    needs a note.
  - At least one function is always required.
  - An open revision needs its own requirement and today's policy together. A tighter policy applies at once; a
    looser one applies only from the next approval.
  - With no policy at all, every function signs.
- **Structured status.** `GET /portfolio/product-configs/{ref}/signoff-status` returns, per user:
  - every function, with required/given/rejected status, who signed, and who could still sign (eligible users
    and roles);
  - why this user cannot sign;
  - `blockers` (`NOT_APPROVED`, `NO_REVISION`, `MANIFEST_CHANGED`, `MISSING_SIGNOFF`, `REJECTED`);
  - `allowedActions` (`SIGN_OFF_<FUNCTION>`, `ACTIVATE`).

  The release checklist embeds the same object as `signOffs`. An Approved release gets a blocking "Functional
  sign-offs" item, and its actions read `signoff` until the sign-offs are complete, then `activate`.
- **New endpoints** (with rules in `ApiAccessRules`):
  - `GET /portfolio/signoff-policies`
  - `POST /portfolio/signoff-policies`
  - `POST /portfolio/signoff-policies/{id}/decision`
  - `GET /portfolio/product-configs/{ref}/signoff-status`
- **Migration** `260-release-signoff-segregation`. Releases already in Approved get an open revision. Their earlier
  sign-offs, which have no revision, no longer count.

**Change (frontend, `TechBulls-Sais/Nsure-fe`)**

- The release drawer has a "Functional sign-offs" section. For each function it shows "Signed off", "Rejected",
  "Outstanding" or "Not required", with who signed or who still can. The sign-off and reject buttons appear only for
  the functions in `allowedActions`. A rejection asks for a reason.
- Activate shows only when the server allows `ACTIVATE` for this user.
- Controls & extensions › Product controls › Release sign-offs shows the same status. It offers only the allowed
  sign-offs, not all three to everyone.
- A new "Sign-off requirements" panel lists every version. It offers Propose (to `MANAGE_SIGNOFF_POLICY`), and
  Approve or Reject (only on rows the server marks `youCanDecide`).
- The logic is in `src/configuration/signoffs.js`.

**Evidence, backend** (`ReleaseSignOffSegregationApiTest`, sign-offs on)

- `oneAdministratorCannotApproveSignOffAndActivateAlone` replays the report's steps:
  - admin is refused 403, first for holding no code, then, after a test grant of all three codes, with "You
    approved". The maker is refused with "You made".
  - One person holding every code signs Finance and is refused Legal. A second Finance decision gets 409.
    Activation is refused while Legal and Commercial are missing, and refused to a signer.
  - Activation succeeds once three different user ids have signed. Five audit rows are recorded, and a direct
    duplicate insert breaks the unique key.
- `distinctAssignedSignatoriesCompleteTheRelease`: `finance.signoff`, `legal.signoff` and `commercial.signoff` sign;
  admin activates; the revision is `RELEASED`.
- `aMaterialChangeOrReturnToDraftVoidsTheSignOffs`:
  - Save-as-Active gets 422.
  - After a new formula version, sign-off gets 409 and the status shows `MANIFEST_CHANGED`.
  - After reject and re-approve, there is a new revision with all three outstanding, and one invalidation audit row.
- `aRejectedSignOffNeedsAReasonAndBlocksActivation`: a rejection without a note gets 400; activation is refused with
  "Legal rejected".
- `theSignOffRequirementChangesOnlyWithASecondPersonsApproval`:
  - A proposal without the permission gets 403. Empty or unknown functions get 400. A duplicate pending proposal
    gets 409.
  - The proposer cannot approve, even holding the permission.
  - Compliance approves. Loosening does not reach the open revision; after re-approval only Finance is needed.
    Legal gets "not required". Two audit rows are recorded.
- `theScheduledPromotionJobDoesNotReleaseWithoutVerifiedSignOffs`: a forced Scheduled row stays Scheduled, and the
  hold is audited.

**Evidence, frontend** (`tests/signoffs.test.mjs`, `npm test`)

- The approver is offered no sign-off and no Activate.
- A signatory is offered only their own function.
- Activate shows only with the server's `ACTIVATE`.
- Rejected, given and not-required functions are shown as such.
- A rejection needs a reason.
- A requirement proposal needs a scope, a function and a reason.

**QA steps on the updated build** (report steps for CFG-005)

1. admin: approve the configuration. The drawer lists three outstanding sign-offs, with eligible users, and offers
   admin no sign-off button and no Activate.
2. `finance.signoff`, `legal.signoff` and `commercial.signoff` each sign their own function in the drawer.
3. admin: Activate. The release goes Active.
4. Negative checks:
   - `POST …/signoffs` as admin gets 403 ("You approved", even with the codes granted).
   - A second function by the same person gets 403.
   - Save as Active gets 422.

**Known limits**

- Rows that were already Scheduled before migration 260 have no `RELEASED` revision. The promotion job holds them
  until they go through approval and sign-off again. None exist in the seeded data.
- `nsure.product.release-signoffs` stays a deployment property, so older tests can run without sign-offs. It is not
  an administrative toggle, and no role or API changes it.
