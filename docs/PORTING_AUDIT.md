# DSH Go fork: first porting audit

Branch: `dev/full-implementation`  
Audit date: 2026-12-04

## Scope and execution boundary

The fork is a Flutter/Dart application with a Kotlin Android host and a separate Node-based DSH runtime. The older `qingjian0/Deepseek-Harness-Local-Android` project is a native Kotlin Android application. Their implementation layers are therefore not interchangeable: copy-pasting Activities, Android Services, or UI classes into DSH Go would not be a safe port.

The fork's app dependencies and structure are declared in `app/pubspec.yaml`; Android host code lives under `app/android/app/src/main/kotlin/io/github/ccch1mneyyy/dsh_app/`. The older project uses `app/src/main/java/app/dsh/mobile/`.

## Findings verified from source

### 1. Reusable engineering pattern: background download session

Older project source: `app/src/main/java/app/dsh/mobile/download/DownloadSession.kt`.

The class consolidates common long-running download lifecycle concerns:
- foreground-service startup before the Android deadline;
- a worker thread, cancellation signal and optional mutual-exclusion gate;
- bounded progress-notification frequency, with 100% completion forced through;
- bounded partial wakelock handling;
- a common result model and foreground-notification teardown.

Its own comments explicitly separate the shared lifecycle shell from task-specific download/extract/install logic. This is a useful design pattern, not a drop-in component for DSH Go. Before porting any part, map it to the existing Flutter method-channel and Android runtime lifecycle to avoid creating a second competing download manager.

**Port decision:** reuse the lifecycle contract and invariants only if an audit of DSH Go's existing download/runtime flows finds duplicated behavior. Do not transplant the Kotlin Service unchanged.

### 2. Reusable pure logic: accessibility-service entry handling

Older project source: `app/src/main/java/app/dsh/mobile/A11yEntry.kt`.

This is a small, Android-independent Kotlin utility that parses the colon-separated enabled-accessibility-services setting, recognizes both fully qualified and package-relative class names, avoids duplicate entries, and removes only the app's own service entry.

**Port decision:** the algorithm is suitable as a reference for a narrowly scoped Android host utility if DSH Go adds or changes accessibility-service registration. It is not evidence that DSH Go currently needs this feature. Preserve all unrelated services and add JVM tests for both class-name forms and malformed entries before integration.

### 3. Claimed legacy optimizations not yet verified

The requested labels `FastPicker`, accessibility IPC queue, and embedding cache were not located by the initial repository code searches. This is not proof that no such code exists: GitHub search may omit generated, renamed, or non-default-branch code. No implementation is approved for migration until exact source paths and tests are identified.

## DSH Go integration map

| Concern | DSH Go layer to inspect first | Porting rule |
|---|---|---|
| Flutter UI / picker | `app/lib/` and `app/test/` | Implement in Dart/Riverpod unless the behavior is inherently Android-only. |
| Android service / platform API | `app/android/app/src/main/kotlin/io/github/ccch1mneyyy/dsh_app/` | Keep the platform boundary behind the existing Flutter bridge; do not introduce a parallel service stack. |
| Runtime download / installation | `runtime/`, `tooling/`, and the existing Android bridge | Preserve the runtime's version locks, integrity checks, rollback and cancellation semantics. |
| Shared package behavior | `packages/dsh_client`, `packages/dsh_remote`, `packages/dsh_tavern` | Put cross-platform behavior in packages with Dart tests. |

## CI facts and current limitation

`.github/workflows/ci.yml` originally declared `pull_request` against `main`, `push` to `main`, and `workflow_dispatch`. The development branch now adds `dev/full-implementation` to the push trigger, so future pushes should request the same full CI workflow. Its Android job runs JVM unit tests; it does not build a release APK. The workflow also contains Flutter analyze/test, Dart package tests, runtime/bridge tests and other checks.

After the trigger change, GitHub reported zero workflow runs and zero check runs for the new commit. The workflow trigger is committed and read-back verified, but execution is not yet confirmed; repository Actions may need to be enabled for this fork. No CI pass or APK build is claimed by this audit.

## Next implementation sequence

1. Inspect the existing DSH Go download/runtime flows and tests; identify one concrete duplicated lifecycle or reliability defect.
2. Implement the smallest fix in the owning DSH Go layer (Dart package or Android host), not by copying the old native app wholesale.
3. Add focused regression tests first; keep Android-only code covered by JVM tests and Dart behavior by Flutter/Dart tests.
4. Trigger the repository CI through a supported workflow path, then build the arm64 Release APK and verify package metadata/signature.
5. Keep `main` untouched; all work remains on `dev/full-implementation`.

## Source references

- Legacy download lifecycle: `qingjian0/Deepseek-Harness-Local-Android/app/src/main/java/app/dsh/mobile/download/DownloadSession.kt`
- Legacy accessibility entry utility: `qingjian0/Deepseek-Harness-Local-Android/app/src/main/java/app/dsh/mobile/A11yEntry.kt`
- DSH Go Flutter dependencies and app structure: `qingjian0/dsh-Go/app/pubspec.yaml`
- DSH Go CI trigger and test jobs: `qingjian0/dsh-Go/.github/workflows/ci.yml`
