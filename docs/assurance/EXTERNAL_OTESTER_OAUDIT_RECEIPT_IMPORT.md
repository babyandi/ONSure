# External OTester/OAudit receipt import

ONSure verifies and stores independently issued receipts; it does not issue an independent
OTester/OAudit decision itself. Imported status is an overlay on the immutable self-validation
scorecard. It never changes the score, validation outcome, `final_claim_allowed=false`, or a
Production/Commercial decision.

## Trust boundary

- OTester and OAudit must run outside the ONSure process and use separately approved keys,
  principals, execution identities, and trust domains.
- Configure the trusted public-key registry with
  `ONSURE_EXTERNAL_ASSURANCE_TRUSTED_REGISTRY`. If omitted, the local default is
  `.onsure/external-assurance/trusted-authority-registry.json`.
- The registry must conform to
  `contracts/external-authority-key-registry.v1.schema.json`. Private keys must never be placed
  in the ONSure workspace or registry.
- ONSure rejects its own product identity as an external issuer. OAudit must bind the exact
  imported OTester receipt digest and must use a different key, principal, and trust domain.

## Run preparation

A registered Git target's managed UNIVERSAL run writes four import-only artifacts into the run
directory:

- `external-assurance-policy.json`
- `external-assurance-permit.json`
- `external-assurance-toolchain.json`
- `external-assurance-binding.json`

They bind the external receipt to the immutable commit, source tree, validation receipt, evidence
manifest, environment, toolchain, policy, permit, target, and run. These files are not an approval
and do not claim independent execution. A non-Git target receives no surrogate commit or binding;
its external-assurance state remains `NOT_CONFIGURED`.

## API flow

1. Read exact-run status with
   `GET /v1/validation-scorecards/assurance-receipts?project_id=...&target_id=...&run_id=...`.
2. An administrator submits the complete external receipt as `receipt` to
   `POST /v1/validation-scorecards/assurance-receipts`, together with `project_id`, `target_id`,
   and `run_id`.
3. Import OTester first. Import OAudit only after its parent OTester receipt was accepted.
4. Re-read the status. Expected verified states are `VERIFIED_EXTERNAL_PASS` or
   `VERIFIED_EXTERNAL_NON_PASS`; both remain nonfinal.

The import is fail-closed for malformed or duplicate JSON, unknown/revoked/expired keys, invalid
Ed25519 signatures, changed self-hashes, stale or cross-run bindings, replay, lane replacement,
missing parent receipts, and collapsed OTester/OAudit identities. Accepted receipt content and the
replay/status state are stored atomically under `.onsure/external-assurance/`. Import acceptance or
rejection is appended to the management audit ledger without logging receipt contents.

## Operational items still required

- Provision and approve the external authority registry and its key-rotation/revocation process.
- Run the independent products in separately administered execution environments.
- Back up and restore `.onsure/external-assurance/` together with the validation run evidence.
- Exercise real signed OTester then OAudit imports. Until that happens, the operational result is
  `NOT_RUN` even though the import capability and negative tests are implemented.
