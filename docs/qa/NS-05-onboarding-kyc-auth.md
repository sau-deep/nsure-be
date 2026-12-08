# Nsure 05: customer onboarding, KYC and portal authentication

This covers findings NS-13, NS-14 and NS-15 from `Nsure_UI_Test_Report_2026-12-07` (tested BE b708f9f / FE 054063a).
It is demo/QA scope only, with no production changes. Every control is enforced on the server. The frontend only
decides what it shows and which buttons it offers.

## NS-13: the sign-in code check was limited per IP for all users together

**Reproduced in code.** `RateLimitFilter` keyed `POST /auth/session/verify` on the client address only, with 30 per
15 minutes. An office of colleagues behind one address shared those 30 attempts.

**Change**

- `OneTimeCodes` now limits each account (username, or sign-up phone), trimmed and lower-cased:
  - 10 wrong codes across all of the account's challenges (`nsure.one-time-codes.account-failures-per-15-minutes`).
  - 20 code requests (`account-requests-per-15-minutes`).

  The counters live in a new table, `sec_attempt_counter`, and are changed under a row lock. That makes the count
  atomic and shared by every backend instance.
- A new code cancels the account's earlier open code for the same purpose. Used and expired codes stay unusable.
- `RateLimitFilter` keeps only a per-address abuse ceiling: 300 per 15 minutes, for both sign-in and the code check.
- Over a limit, the answer is 429 with `Retry-After`, worded the same as the address limit. An unknown challenge
  gets the same generic 422. Account recovery past its limit answers exactly as it does for an unknown username, so
  a 429 never confirms that an account exists.

**Evidence** (`OnboardingKycAuthApiTest`)

- `colleaguesBehindOneAddressCanEachSignInBeyondTheOldPerAddressLimit`: 33 sign-ins by 11 users from one address all
  succeed.
- `wrongCodesAreCappedPerAccountAcrossChallengesWithoutLockingOutColleagues`: after 10 wrong codes over two
  challenges, even the right code gets 429. A colleague at the same address still signs in. The counter row holds 10.
- `aNewCodeCancelsTheEarlierOneAndAnUnknownChallengeSaysNothingAboutAccounts`
- `accountRecoveryNeverRevealsAnAccountThroughItsLimit`

## NS-14: the same user created a customer and marked KYC verified at once, with no document

**Reproduced in code.** `POST /portfolio/customers/{ref}/kyc {decision: VERIFIED}` checked only screening. It
recorded `verified_by`, but not who added the customer. A missing document only left the reference empty.

**Change**

- `ins_customer.onboarded_by` records who added the customer: the staff member, or the customer's own login for
  self sign-up.
- Verification needs a released, current Omang or passport. Any released document counts for an organisation.
  `evidenceDocumentId` can name one, and proof of address is refused.
- The verifier must be neither the maker nor whoever uploaded that evidence. Otherwise the answer is 409.
- `pty_kyc` records the maker, `evidence_document_id`, `evidence_sha256` and any exception.
- The controlled exception for missing evidence needs the new break-glass permission `OVERRIDE_KYC_EVIDENCE`. No role
  holds it: it comes only as a time-limited emergency grant from someone else, and needs a 20 to 500 character
  reason, which is audited. Independence is never waived.
- The work queue's KYC review items carry the maker, so the maker cannot act on them.
- `GET /portfolio/customers/{ref}/kyc-record` adds `onboardedBy`, `identityEvidenceOnFile` and `waitingFor`
  (`EVIDENCE` or `INDEPENDENT_REVIEW`).
- A second demo Onboarding Specialist, `onboarding2`, is added in the demo context only.
- Material identity changes: no API changes a customer's name, ID number or date of birth after creation (checked
  across the code), so there is no path to invalidate yet. Contact changes keep their own verified, second-person
  flow.

**Evidence**

- `theUserWhoAddedACustomerCannotAlsoVerifyTheirKyc`
- `kycWithoutIdentityEvidenceIsRefusedAndProofOfAddressIsNotIdentity`
- `whoeverUploadedTheEvidenceCannotVerifyIt`
- `verifyingWithoutEvidenceNeedsBreakGlassAndAReasonButNeverWaivesIndependence`

## NS-15: staff chose the customer's portal password, and the customer was not made to change it

**Reproduced in code.** `createCustomerLogin(username, password)` stored the password staff typed and enabled the
login at once.

**Change**

- Staff Add customer refuses a `password` with 422. A username creates the login switched off, with a random
  password nobody knows.
- `sec_portal_invite` holds a single-use invitation:
  - The token is 32 random bytes, stored only as its SHA-256 hash, along with purpose, expiry (72 h), maker and
    message reference.
  - It is delivered through the existing message queue (`com_message` plus the dispatcher's retries), by email, or
    by SMS when there is no usable email address.
  - Every staff view of a message body shows `token=[hidden]`. The token is never logged.
- The customer chooses a password at `/#/activate?token=…`. Using an invitation takes a row lock, marks it used,
  revokes every other open invitation for the login, switches the login on, and removes the link from the message
  log.
- `POST /portfolio/customers/{ref}/portal-invite` sends a new invitation and revokes the old one. It is refused once
  the customer has chosen a password; from then on they use Forgot password.
- A scheduled cleanup (`nsure.portal.invite-cleanup-cron`) closes expired invitations, removes their links, and
  deletes closed ones after `nsure.portal.invite-retention-days`.
- Self sign-up is unchanged: the customer chooses their own password.
- Only dev/demo installations also show the link on screen, because no message leaves the system there. This works
  like the published demo code.
- Legacy accounts whose password staff typed are left as they are. A forced change for them is optional in the ticket
  and is not part of this change.

**Evidence**

- `staffCannotChooseACustomersPortalPassword`
- `theCustomerSetsTheirOwnPasswordWithASingleUseInvitation`: before acceptance the login gives 401. Only the hash is
  stored, the message log hides the token, the second use is refused, and the log shows `token=[removed: used]`.
- `resendingRevokesTheEarlierLinkAndExpiredLinksAreCleanedUp`

## Config and migration

Migration `259-onboarding-kyc-auth.yaml` adds:

- the tables `sec_attempt_counter` and `sec_portal_invite`
- the columns `ins_customer.onboarded_by` and `portal_access`, with existing logins backfilled as `ACTIVE`
- the KYC evidence columns on `pty_kyc`
- the permission `OVERRIDE_KYC_EVIDENCE`, held by no role
- the demo-only user `onboarding2`

New settings, with their defaults:

- `nsure.one-time-codes.account-failures-per-15-minutes`: 10
- `nsure.one-time-codes.account-requests-per-15-minutes`: 20
- `nsure.rate-limit.sign-in-per-address-per-15-minutes`: 300
- `nsure.rate-limit.sign-in-code-per-address-per-15-minutes`: 300. This replaces
  `nsure.rate-limit.sign-in-code-per-15-minutes`.
- `nsure.kyc.evidence-required`: true
- `nsure.kyc.independent-verification`: true
- `nsure.portal.staff-set-passwords`: false
- `nsure.portal.invite-ttl-hours`: 72
- `nsure.portal.invite-retention-days`: 30
- `nsure.portal.invite-cleanup-cron`: every 30 minutes
- `nsure.portal.show-demo-invite-link`: true, and it only takes effect in dev/demo

The shared test configuration switches the KYC and password controls back to the old behaviour for older tests, as
it already does for other controls. `OnboardingKycAuthApiTest` switches them on.

## QA retest on the updated builds

1. **NS-13:** About 30 sign-ins by different staff from one machine within 15 minutes. All succeed. One user typing
   wrong codes is stopped after 10, and others are not affected.
2. **NS-14:** As `onboarding`, add CUS-xxxx. Mark KYC successful is not offered ("You added this customer…"). The
   API answers 409.
3. **NS-14:** As `onboarding2` with no document, the answer is "KYC needs identity evidence on file". Upload an Omang
   and have it released, then verify.
4. **NS-15:** Add customer: the form has no password field. The "Portal invitation sent" dialog shows where it went
   (and the link, in demo only). Signing in before setting a password fails. Open the link, choose a password, then
   sign in. Opening the same link again says it no longer works. Send again from the customer record, and the earlier
   link stops working.
