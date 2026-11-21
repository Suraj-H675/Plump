# P4-E3H — Virtual-SD allocation-failure safety and production-readiness assessment

**Date:** 2026-11-21

**Starting main HEAD:** `06aa79086c6014c85263a70eef176e9071cb08de` (accepted E3G)

**Evidence status:** host-tested correction and bounded assessment; **mastermind review pending**.
**Production writable DS virtual SD:** remains **disabled**.

## Scope and preservation

The live checkout matched the handoff: canonical `$PROJECT_ROOT`, `main`, expected HEAD, one worktree, and `origin` at `https://github.com/Suraj-H675/Plump.git`. The previously modified `docs/P3_TECHNICAL_REPORT.md` and untracked `docs/P4_ENGINEERING_PLAN.md` were preserved and excluded from staging. The local private sources are ignored. OpenJDK 21.0.13, Android SDK platform 35, NDK 28.2.13676358, Gradle wrapper 8.13, and `adb` executable were present. The Android SDK required an explicit `ANDROID_HOME`/`ANDROID_SDK_ROOT` in this connected shell.

No phone operations, APK installation, data clearing, existing E3B–E3G history writes, personal ROM/save access, GitHub push, external core revision change, or production DLDI enablement occurred. Only disposable `TemporaryFolder` JVM tests and new ignored `app/build/p4-e3h-allocation/` host receipts were used. An additional pinned Linux native regression created *new*, uniquely named test roots in the existing ignored E3A regression area; it did not alter old test histories.

## Implementation and failure windows inspected

Inspected live `VirtualSdGenerationStore`, `StorageCapacity`, E3 diagnostic activity, FAT verification, transaction admission, writer lease, and E2 and E3A–E3G reports. Relevant source paths:

- `StorageCapacity.require`: independent filesystem/Android allocatable-space checks. They **do not reserve** space. Android E3 uses `StatFs.getAvailableBytes()` and `StorageManager.getAllocatableBytes(getUuidForPath(...))`.
- `initializeTransaction`: validates the seed and capacity, copies into a separately named bootstrap directory, forces/validates it, records exact transaction identity, then publishes a generation and HEAD.
- `openSession`: checks capacity again; creates a distinct working copy via 64-KiB channel writes, force, independent size/hash readback, and directory sync. An incomplete copy is quarantined; the old immutable generation and HEAD are not mutated.
- `commitTransaction`: requires a verified native close receipt, bounds/validates/forces/hashes the working image, writes a manifest and durable pending identity, atomically renames candidate generation, then atomically renames HEAD and synchronizes its directory.
- `reconcileStrict`/`reconcilePendingStrict`: distinguish exact old-parent authority from candidate HEAD, forbid automatic orphan promotion, retain the writer lease and pending metadata across unresolved publication, and require strict reconciliation before another write.

Android [StorageManager documentation](https://developer.android.com/reference/android/os/storage/StorageManager) explicitly calls `getAllocatableBytes` preflight-only; `allocateBytes(UUID,long)` is subject to races with other apps. Where supported, `allocateBytes(FileDescriptor,long)` guarantees space for **that open file** or throws. No attempt was made to add speculative allocation infrastructure, call `allocateBytes` against the owner's phone, or conclude that preflight prevents allocation races.

**One concrete defect was reproduced.** If the same injected `IOException` object was rethrown at both the pre-HEAD publication failure and a subsequent quarantine sync failure, `commitTransaction` invoked `failure.addSuppressed(cleanupFailure)` on the same object. Java throws `IllegalArgumentException: Self-suppression not permitted`, interrupting the transaction's classified return. The smallest corrective change checks object identity before adding a suppressed exception at both bootstrap and commit cleanup boundaries and in bootstrap quarantine. The primary I/O failure is preserved; failed cleanup still retains its lease and pending identity. There were no changes to the transaction format, commit sequencing, storage preflight, native core, or Android test packages.

## E3H deterministic regression matrix

Five new JUnit tests were added in `VirtualSdGenerationStoreTest.java`. Each uses a private 1-MiB synthetic test image and disposable directory; **none uses a real filesystem ENOSPC or Android `StorageManager.allocateBytes`.** A `FileSystemException` is injected through the existing transaction-control/fault-callback seams, not the kernel's write/force path.

| Boundary | Asserted behavior |
|---|---|
| After successful capacity preflight, partway through baseline copy | `NOT_COMMITTED`, exact original exception, partial bootstrap copy quarantined, no HEAD/pending/candidate generation; fresh store sees `NO_PENDING` and can initialize safely |
| After successful capacity preflight, partway through working-copy creation | Exact exception propagates, partial copy quarantined, immutable parent HEAD and SHA unchanged, no pending marker, lock released; fresh store reopens the verified parent |
| Five commit staging points: after image force, after manifest force, before/after candidate generation rename, and after temporary HEAD force | `NOT_COMMITTED`, `cleanupResolved=true`, no false publication or commit receipt, no HEAD rename, old HEAD bytes and image SHA unchanged; no pending transaction after cleanup |
| Immediately after HEAD rename, before directory sync confirmed | `RECOVERY_REQUIRED`, exact candidate/parent identity and pending marker retained, new writes blocked; strict owning-store reconciliation proves and synchronizes candidate; old immutable generation remains intact; fresh store finds no pending marker |
| Persistent second failure during unpublished candidate quarantine | Reproduced self-suppression bug before correction; after correction returns `NOT_COMMITTED` with **`cleanupResolved=false`**, primary I/O exception preserved, pending marker and writer lock retained, new writes blocked; after simulated capacity restoration strict reconciliation returns `NOT_COMMITTED`, removes pending marker, and safely reopens old generation |

The five tests distinguish publication outcome from cleanup completion. A candidate already renamed into HEAD must not be falsely called committed while its directory sync is uncertain, nor falsely rolled back; exact reconciliation is required. A proven rejected candidate with failed cleanup likewise must not be treated as ready for further writes until recovery resolves the marker and lease.

## Verification and interpretation

Host command (with `ANDROID_HOME` and `ANDROID_SDK_ROOT` set to the same local SDK directory):

```sh
./gradlew --offline --no-daemon \
  :app:testProductionDebugUnitTest :app:testE3testDebugUnitTest \
  :app:testE3interruptDebugUnitTest :app:testE3closeDebugUnitTest \
  :app:assembleProductionDebug :app:lintProductionDebug \
  :app:lintE3interruptDebug
```

The earlier pre-correction full suite passed 635/635 JVM tests across production, E3test, E3interrupt and E3close. That run **predated** the persistent-cleanup regression and the narrow fix; its results do not serve as final code verification. The focused suite subsequently reproduced the self-suppression failure and passed **29/29** after correction.

**Final post-correction combined offline run: `BUILD SUCCESSFUL in 43s`, 132 actionable Gradle tasks (35 executed, 97 up-to-date).** Independently summed JUnit XML: production **159/159**, E3test **159/159**, E3interrupt **162/162**, E3close **159/159** — **639/639** total, zero failures/errors/skips. Production ARM64 debug APK assembly passed. Production lint **0 errors, 20 warnings**; E3interrupt lint **0 errors, 29 warnings**. The SDK emitted an XML-version compatibility warning; the Gradle wrapper emitted its existing deprecation warning. These are warnings, not a claim of zero build warnings. Exact command output and receipts are in ignored `app/build/p4-e3h-allocation/final-regression.log` and the Gradle JUnit XML results.

Previously accepted pinned **Linux melonDS** native fault regression was rerun, without rebuilding/changing the core:

```sh
bash scripts/test-p4-e3a-e2-native-failures.sh
```

Exit **0**. Synthetic native DLDI write, flush and file-close faults each caused the genuine emulator-core probe to exit nonzero as expected, rejected a new generation, kept sequence-1 canonical HEAD and preserved the original 128-MiB FAT image digest `14788027f3601eafd227b15fd1ce50563f134d82ba47d3746b5f72d84539bd8e`. The script checked pinned core/ROM hashes first. These are actual Linux native-core execution paths under *injected native errors*, **not** actual kernel allocation failure, Android execution, or a new gameplay-compatibility test.

Initial development attempts that failed were not ignored: a first Gradle run lacked `ANDROID_HOME`; a test first called an invalid reconciliation overload; an in-process simulated cold recovery incorrectly attempted to acquire the intentionally retained writer lock; and the persistent-cleanup test exposed the production self-suppression bug. These were corrected without weakening production locking or passing criteria. `git diff --check` is part of the final hygiene check.

## Last-known-good assessment

**Host-tested:** failed pre-HEAD operations do not change the previous valid HEAD or its immutable payload; failed working copies are not exposed as generations; unsynchronized post-HEAD publication is reported as uncertain; repeated cleanup failure keeps the pending marker/lock and forbids ordinary writes; strict recovery is possible once the injected failure is removed. Native close receipts continue to reject the previously tested real-core injected failures. No evidence from these tests justifies enabling production writes.

**Not demonstrated:** actual kernel ENOSPC/EIO from `write`, `fallocate`, `force`, or `fsync`; concurrent Android allocators consuming free space after preflight; quota/low-storage behavior on Android 14; actual Android `allocateBytes(FileDescriptor,long)` support for the virtual-SD path; physical power interruption; successful Android recovery while critically low on space; normal gameplay error messaging and safe retry UX; sustained multi-game/branch saves and backup/export/restore; DSi NAND/3DS storage durability; or user-device acceptance. No claim of general production readiness or physical power-loss durability follows.

## Production-readiness assessment / next recommended milestone

Writable DS virtual SD in the normal gameplay app must stay disabled. Before owner-facing enablement, still needed: a safely bounded **device-authorized** experiment on a new disposable package/filesystem allocation path (including FD-specific allocation support or an explicitly safe fallback); error/cleanup/recovery behavior under genuinely constrained storage; deliberate app UI handling for `NOT_COMMITTED`, cleanup-unresolved and `RECOVERY_REQUIRED`; separate real-game cold-start, backup/restore and long-session evidence; and an explicit mastermind gate. Do not allocate or exhaust storage on the current phone as part of this report.

**Recommended next milestone:** P4-E3I — research and isolated prototype for Android open-file allocation guarantees and an owner-reviewed, capacity-bounded device validation plan; no installation, app data mutation, or release without renewed authorization.
