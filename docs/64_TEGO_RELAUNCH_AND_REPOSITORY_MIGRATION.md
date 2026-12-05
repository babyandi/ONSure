# Tego relaunch and repository migration

## Decision

The public product brand is **Tego**. Tego succeeds ONSure without breaking the existing assurance chain.

The following identifiers remain stable during the first Tego release:

- the `onsure` CLI, VS Code command IDs, and extension package ID;
- `ONSURE_*` environment variables and the `onsure.*` configuration namespace;
- Maven coordinates and the `kr.co.oruda.onsure` Java package;
- contract IDs, evidence digests, historical filenames, and immutable receipts.

Changing those identifiers would invalidate integrations or make historical evidence difficult to verify. New user-facing copy, repository metadata, release notes, and UI use Tego.

## Release sequence

1. Merge the Tego relaunch PR into protected `main` after independent approval.
2. Run the repository's static and modular validation gates on the merged commit.
3. Create an immutable pre-transfer tag such as `tego-v0.1.0-rc1`.
4. Confirm the destination GitHub owner and final repository name.
5. Transfer or rename the repository using GitHub's repository settings. Do not create an unrelated copy if issue, PR, release, and redirect continuity is required.
6. Update local remotes, deployment manifests, package metadata, and external allowlists to the redirected canonical URL.
7. Re-run source-bound validation against the post-transfer clone. Previous source-bound receipts remain historical and must not be promoted to the new commit or URL.
8. Publish the Tego release with a compatibility note for existing ONSure installations.

## Required destination values

Repository transfer cannot be executed until both values are explicit:

```text
TEGO_GITHUB_OWNER=<organization-or-user>
TEGO_REPOSITORY_NAME=<repository-name, recommended: Tego>
```

After the transfer, each clone should be updated with:

```bash
git remote set-url origin https://github.com/<owner>/<repository>.git
git remote -v
git fetch --all --prune
```

## Compatibility policy

- Existing automation may continue to use `onsure`, `ONSURE_*`, and current API paths.
- New documentation should introduce the product as “Tego (formerly ONSure)” for one compatibility cycle.
- Tego-specific aliases may be added later, but the old identifiers must not be removed without a deprecation release and migration tooling.
- Historical ONSure design and assurance documents are not rewritten. Their names are part of the evidence record.

## Transfer checks

Before transfer:

- no uncommitted source changes;
- all intended PRs merged or explicitly superseded;
- branch protection and reviewer requirements documented;
- releases, tags, issues, PRs, and repository visibility inventoried;
- external integrations and deploy keys inventoried;
- a rollback owner and transfer window identified.

After transfer:

- default branch remains `main`;
- required approving review remains enabled;
- old GitHub URL redirects to the new repository;
- clone, fetch, and push work using the new canonical URL;
- README, web UI, and VS Code extension display Tego;
- static and modular gates pass from a fresh clone;
- no result is promoted beyond `NONFINAL` without new independent evidence.

## Rollback

If transfer validation fails, stop the release, keep the pre-transfer tag immutable, restore the prior repository owner/name when possible, and record the failed attempt. Do not rewrite evidence or claim that a redirected URL proves source identity.
