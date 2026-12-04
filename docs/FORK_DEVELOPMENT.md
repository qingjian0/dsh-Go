# DSH Go fork development

## Repository and branch

- Fork: https://github.com/qingjian0/dsh-Go
- Upstream: https://github.com/ccch1mneyyy/dsh-Go
- Upstream base: `main`
- Development branch: `dev/full-implementation`
- Product label requested for private development builds: `DSH Go`
- Scope: full application and runtime, not a rewrite.

## Development rules

1. Keep upstream history and attribution. Sync from upstream deliberately; do not force-push over upstream-derived history.
2. Preserve the root AGPL-3.0 license, copyright notices, and modification notices. Keep `sdk/` and `examples/` under their existing MIT terms and retain all third-party notices and licenses.
3. Do not treat brand assets as AGPL-licensed. `ASSETS.md` explicitly excludes the DSH Go name/logo and mascot artwork from the code license. The existing label may be used for private local testing of this fork; before distributing a modified build, obtain the relevant permission or replace the product name, logo, mascots, and other excluded assets with independently licensed material.
4. The upstream contribution guide currently says external pull requests are not accepted. Maintain this fork independently and do not assume an upstream PR will be merged.
5. Never commit signing keys, API credentials, companion packs, private tokens, user data, or generated build artifacts.

## Implementation approach

- Preserve the existing Flutter/Dart application, Android Kotlin integration, DSH runtime, remote protocol, plugin SDK, and services.
- Make focused, reviewable changes; prefer upstream-compatible patches over broad rewrites.
- Reuse existing project abstractions and tests. Any transplanted third-party code must retain its provenance, license, and required notices.
- Keep Android arm64 as the primary device target; validate x86_64 only where the change affects shared build logic.

## Verification gates

Run only checks relevant to each change, and report skipped checks explicitly:

- Flutter: `cd app && flutter pub get --enforce-lockfile && flutter analyze && flutter test`
- Client packages: `cd packages/dsh_client && dart analyze && dart test`; repeat for `packages/dsh_remote` when affected.
- Plugin SDK: `cd sdk/plugin-kit && npm ci && npm test` when affected.
- Generated content: `python3 app/tool/l10n_merge.py --check`, `python3 app/tool/guide_sync.py --check`, and `node sdk/plugin-kit/scripts/sync-skill.mjs --check` when their inputs change.
- Android release: build on Linux x86_64 with the pinned JDK/Flutter/Android toolchain and runtime bundle using `tooling/build-apk.sh -f arm64`. Verify APK ABI, package metadata, signing, and installation on a real arm64 device.
- Do not claim a real-device test unless the APK was actually installed and exercised on that device.

## Current baseline

The fork is based on upstream `main`. The first implementation pass should map existing features and test coverage before changing runtime, permissions, authentication, phone-control, or update behavior.
