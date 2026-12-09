# Forge Repository Agent Rules

This repository is the public source and build workspace. Once the owner confirms cutover, its default branch is the only active source-code authority.

## Before changing code
1. Inspect this file, the current branch, the latest commit and current CI runs.
2. The owner may privately provide a separate engineering archive URL and its internal entry location. Use only the exact owner-provided details; do not guess them.
3. When the owner provides that archive, read its current status, handoff and version scope before changing product behavior. Product requirements and acceptance decisions live in the private archive; implementation lives here.
4. If no private archive details were provided in the current task, ask the owner for them before making a product-scope decision. Do not search for hidden paths or expose private archive details.

## Repository boundaries
- Commit Android, Kotlin, Compose, Gradle, tests and public CI changes here.
- Do not copy private handoffs, personal context, private screenshots, internal audit notes or hidden archive material into this repository.
- Never commit API keys, access tokens, signing material, keystores, passwords, local.properties or private build outputs.
- Keep stable signing material in GitHub Actions Secrets only. Never print secret values.
- Do not run untrusted fork code in workflows that can access signing or private-source secrets.
- Do not introduce automatic bidirectional synchronization with a private archive.
- Do not rename branches or rewrite history unless the owner explicitly asks.

## Engineering discipline
- Preserve applicationId `com.hostheges.asitdo`, stable signing identity, API-key ciphertext/Keystore compatibility and existing local conversation data.
- Keep version scope and acceptance criteria from the owner-provided private archive.
- Separate app/test source SHA from docs-only commits, workflow run IDs, artifacts and device acceptance.
- A workflow that never obtains a runner is neither a source-code failure nor a pass.
- Do not mark a release accepted until the required tests, signing checks, APK provenance and owner device acceptance are evidenced.
