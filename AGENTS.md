# Public Runner Host Rules

This repository is a public GitHub Actions runner host and a separate fictional mythology landing page. It is not a product source repository.

## Repository boundaries
- Keep product source code, product documentation, specifications, engineering notes, private screenshots and handoffs in the owner's private repository.
- The Android source is checked out only inside a trusted workflow job at an exact commit SHA. Never commit it here, upload it as a source archive, or cache it as a source tree.
- Keep the bilingual landing pages mythology-only. Do not add product names, private repository URLs, user context, internal project details or product branding to the pages.
- Keep only generic workflow configuration, required public licenses/attribution and the existing landing-page content in the current tree.

## Workflow safety
- Allow only trusted `repository_dispatch` and owner `workflow_dispatch` triggers for private-source builds. Do not add `pull_request`, `pull_request_target`, untrusted push builds or fork execution.
- Use read-only public `GITHUB_TOKEN` permissions. Private-source checkout and signing material must use explicitly configured Actions secrets.
- Never print tokens, passwords, keystore values or private source contents. Do not place secrets or private documents in artifacts.
- Artifacts from this public repository are public deliverables. Upload only the necessary APK, build provenance and minimal test evidence; retain them for three days.
- Use only standard `ubuntu-latest` hosted runners. Do not use larger or GPU runners.
- Never claim an APK is update-compatible unless the existing fixed signing certificate is verified on both Debug and Release outputs.

## Delivery
- Pin every build to an exact source commit SHA and verify the checked-out SHA before Gradle runs.
- Preserve the exact Actions run URL, artifact name, source SHA, signing result and expiry in the private engineering record.
- A successful workflow is not product acceptance. Device validation and explicit owner acceptance remain separate.