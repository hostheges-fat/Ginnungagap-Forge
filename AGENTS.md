# Forge Repository Agent Rules

This is the **only active source-code repository** for Asitdo. The active code branch is `main`. Do not make product-code edits in the private engineering archive or maintain a second active source tree there.

## Before every task
1. Inspect this file, the current branch, live `main` HEAD, recent commits and current Actions runs.
2. The owner maintains a separate private engineering archive containing product requirements, version scopes, handoffs, audits, historical decisions and acceptance records. The owner may privately provide its URL and internal entry details. Use only the exact details supplied by the owner; never guess or search for hidden paths.
3. Before product-behavior changes, read the owner's latest private status, handoff and version scope. If those private details are not available in the task, ask the owner to provide them before making scope decisions.
4. Treat public `main` as the source-of-truth for code even when an older private branch contains a familiar copy. Historical private code is reference material only.

## Repository boundaries
- Commit Android, Kotlin, Compose, Gradle, tests, public workflows and source-facing build fixes here.
- The private archive is for product specs, plans, handoffs, audits, engineering notes and acceptance evidence. Do not copy those documents into this public repository.
- Never commit API keys, access tokens, signing material, keystores, passwords, `local.properties`, private screenshots, personal context or private build outputs.
- Keep stable signing material in GitHub Actions Secrets only. Never print secret values and never ask the owner to paste them into chat.
- Do not run untrusted fork code in workflows that can access signing Secrets. This repository's current build workflow is limited to the trusted `main` push and manual dispatch.
- Do not introduce automatic bidirectional synchronization with the private archive.
- Do not rename branches, rewrite history, or alter repository visibility unless the owner explicitly asks.

## Engineering and release discipline
- Preserve `applicationId=com.hostheges.asitdo`, stable signing identity, API-key ciphertext/Keystore compatibility and existing local conversation data.
- Keep version scope and acceptance criteria from the owner-provided private archive.
- Separate source SHA, docs/workflow commits, workflow run IDs, test reports, APK artifacts, signing verification, device checks and owner acceptance.
- A runner-allocation success is not a build success. A build success is not a release acceptance.
- If signing Secrets are unavailable, artifacts are diagnostic-only and must not be described as update-compatible or used to overwrite an installed Asitdo app.
- Give the owner the exact successful Actions run URL, actual artifact name, source SHA, app version/versionCode, signing state and artifact expiry. Do not invent direct APK URLs.
- Do not create a GitHub Release until required automation, fixed-signature verification and owner device acceptance are complete.
