# Public Runner Host Rules

This repository is a public GitHub Actions runner host and a separate fictional mythology landing page. It is not a product source repository.

## Repository boundaries
- Keep product source code, product documentation, specifications, engineering notes, private screenshots and handoffs in the owner's private repository.
- The Android source is checked out only inside a trusted workflow job at an exact commit SHA. Never commit it here, upload it as a source archive, or cache it as a source tree.
- Keep the bilingual landing pages mythology-only. Do not add product names, private repository URLs, user context, internal project details or product branding to the pages.
- Keep only generic workflow configuration, required public licenses/attribution and the existing landing-page content in the current tree.

## Workflow safety
- Actual trigger policy (keep this section aligned with the workflow files below):
  - `build-and-test.yml`: `push` to `main` only when `.build-revision` changes; `workflow_dispatch` requires an explicit 40-character `source_sha`.
  - `validate-api37.yml`: `push` to `main` when `.build-revision` or its API 37 instrumentation script changes; `workflow_dispatch` accepts an optional `source_sha` and otherwise uses `.build-revision`.
  - The Android 12L/API 32 experiment lane has been retired: its three workflows, three scripts and two pin files were removed from the active tree on 2026-12-22. Their Git history and completed run artifacts remain available for audit; they are not active product support.
  - `runner-probe.yml` is a separate runner diagnostic and does not check out private product source.
  - `ehviewer-ui-probe.yml`: `workflow_run` after a successful `Ehviewer Pro Max signed Release` run, or `workflow_dispatch` with an optional run id; it only downloads the public Release artifact and runs the emulator screenshot/layout audit with read-only `actions: read` and `contents: read`.
  - `ehviewer-release.yml`: `push` to `main` only when `.ehviewer-release-revision` changes; `workflow_dispatch` requires an explicit 40-character source SHA. It checks out the public Ehviewer source at that exact commit and uses only the already configured fixed-signing Secrets and expected certificate fingerprint. It does not alter the existing private-source build lane.
  - There is currently no `repository_dispatch` trigger. These are trusted-maintainer `main` pushes with path filters plus the manual workflows above. Keep `pull_request`, `pull_request_target`, fork execution and untrusted branch pushes out of private-source jobs.
- Keep `GITHUB_TOKEN` permissions read-only. Private-source checkout and signing material use explicitly configured Actions secrets. The pinned SHA is data, not an authorization boundary: only trusted writes to `main` or authorized manual dispatch should start these jobs.
- Never print tokens, passwords, keystore values or private source contents. Do not place secrets or private documents in artifacts.
- Artifacts from this public repository are public deliverables. Upload only the necessary APK, build provenance and minimal test evidence; retain them for three days.
- Use only standard `ubuntu-latest` hosted runners. Do not use larger or GPU runners.
- Never claim an APK is update-compatible unless the existing fixed signing certificate is verified on both Debug and Release outputs.

## Delivery
- Pin every build to an exact source commit SHA and verify the checked-out SHA before Gradle runs. A push trigger reads the relevant pin file from the runner commit; a manual dispatch reads its explicit SHA or the documented fallback pin.
- Preserve the exact Actions run URL, artifact name, source SHA, signing result and expiry in the private engineering record.
- A successful workflow is not product acceptance. Device validation and explicit owner acceptance remain separate.