# P4-E3I — File-specific Android allocation feasibility and production-readiness gate

**Date:** 2026-11-21

**Base commit:** `2d802f2baf2827ff996948aeb9ef41d83dc8d893` (mastermind-accepted P4-E3H)

**Status:** Host-tested platform seam and Android API research; **no Android allocation run**, no device acceptance, no production enablement. Submitted for mastermind review.

## 1. Workspace, policy, preservation

Verified `$PROJECT_ROOT` as Git root; branch `main`, HEAD at the accepted E3H SHA, one worktree and remote `origin` `https://github.com/Suraj-H675/Plump.git` (remote HEAD still `06aa79086c6014c85263a70eef176e9071cb08de`). The pre-existing modified `docs/P3_TECHNICAL_REPORT.md` and untracked `docs/P4_ENGINEERING_PLAN.md` remain untouched and outside the E3I commit. The local the private QA archive source pack is present, ignored and not Git tracked. No phone, ADB, existing E3 history, personal game/firmware/save data, external project, or core revision was altered. No APK was installed, no storage was intentionally exhausted, and no push was made.

Authoritative scope: SV-01/02/04/10 and SAV-04/06/09 (the last verified native save must remain available; errors must not be reported as committed), `09_ENGINEERING_STANDARD`, `11_GIT_AND_PUBLIC_BOUNDARY`, and P4 in `13_PHASE_GATES`.

## 2. Existing image creation and publication, precisely

| Phase | Live implementation | Where file-specific allocation could fit |
|---|---|---|
| Experimental seed | `E3TestActivity.createVerifiedSeed` creates the source FAT16 image before `VirtualSdGenerationStore.initializeTransaction` | **Not covered** by the prototype; this separate producer would require its own safe admission/creation contract if carried into production |
| Bootstrap | `initializeTransaction` validates source/bounds/capacity, creates `working/bootstrap-UUID/melonDS DS/dldi_sd_card.bin` through `copyAndForce`, checks full image and digest, writes and syncs manifest, records exact pending identity, renames to `generations/gen-UUID`, then publishes HEAD | Safe only on the **new empty destination**, before the first byte of copy |
| Working session | `openSession` locks store, verifies current committed HEAD, checks capacity, creates `working/session-UUID/melonDS DS/dldi_sd_card.bin` with `copyAndForce`, hashes it against immutable parent, syncs directories and passes it to the emulator | Same safe new-file window, before native DLDI mounts or modifies it |
| Native write and commit | Core modifies the working image, closes; `commitTransaction` requires valid close receipt, validates/forces/hashes the **already written image**, creates a manifest/pending record and renames image directory/HEAD | **Never allocate or truncate here**: file contains game progress and must not be resized or replaced |
| Recovery | Exact pending parent/candidate and two alternating HEAD slots determine `NOT_COMMITTED`, `COMMITTED`, or `RECOVERY_REQUIRED`; orphan candidate cannot become authority implicitly | Allocation is **not** part of authority determination, reconciliation, or HEAD publishing |

`copyAndForce` currently uses an exclusive `FileChannel.open(..., CREATE_NEW, WRITE)` destination, reads/writes in 64 KiB blocks, forces its file, checks source/destination sizes and SHA-256; the callers validate image format and synchronize directories. The source is immutable once published; no allocation adapter is permitted to mutate it. A failed bootstrap never creates a committed generation; a failed working copy never changes the parent HEAD. Any uncertain HEAD rename remains a strict recovery case.

## 3. Official Android API semantics and limits

Source: [Android `StorageManager` API](https://developer.android.com/reference/android/os/storage/StorageManager) and [Android `Os` API](https://developer.android.com/reference/android/system/Os).

| API | Availability | Meaning / hazard |
|---|---|---|
| `getAllocatableBytes(UUID)` | Android API 26+ | An *estimate*, not a reservation; may include reclaimable caches. Already used with independent `StatFs.getAvailableBytes()` in E3 |
| `allocateBytes(UUID,long)` | API 26+ | Requests space on a volume; Android expressly warns it may race with other applications. **Not a substitute** for file-specific allocation |
| `allocateBytes(FileDescriptor,long)` | API 26+ | Either allocates the desired **final file length** for that open file or throws `IOException`. Can reclaim cached files and take seconds: worker thread only. A shorter file is extended without changing existing bytes; a longer file is **truncated** |
| `isAllocationSupported(FileDescriptor)` | API **27+** | Checks whether the specific opened descriptor supports fast allocation. Not callable on Plump's minimum supported API 26 without a version gate |

Android describes fast allocation as typical of app-private and emulated shared storage, not universal. **The contract applies to the opened file**, not the volume's future free space, the destination directory, HEAD/pending metadata, unrelated backups, or necessarily future copy-on-write rewrites. It is not an fsync/power-loss durability guarantee. A successful support check may be followed by an `IOException` on allocation: do not quietly turn that into a claim of reserved space or a successful save. `getAllocatableBytes` is preflight only; repeated allocation calls can reclaim other apps' caches. File-specific allocation may take seconds and must never block Android's UI thread.

## 4. Minimal host-testable prototype and decision

**Decision: Keep a minimal platform-neutral seam; do not wire an Android platform implementation or production save path yet.**

Added `VirtualSdGenerationStore.ImageAllocation.allocateNewFile(Path,long) -> boolean` as an optional constructor dependency. Every existing constructor uses `NO_ALLOCATION`, preserving established behavior and all accepted E3 histories. The hook is called **only after a new image destination has been opened using `CREATE_NEW`, before copying**, in the bootstrap and working-copy paths. The hook must not replace/unlink/rename the destination or write contents. A future Android-specific adapter can reopen that app-private path with `Os.open` using `O_NOFOLLOW`, without `O_CREAT` or `O_TRUNC`, to obtain an allocation descriptor. The writer's channel remains open. The implementation must hold the canonical writer lease and avoid unrelated filesystem paths.

`true` means the full final length was allocated; the store requires `FileChannel.size() == sourceLength` after the callback. `false` means unsupported/no allocation, and the store requires the file still be empty. Invalid lengths fail closed with `IOException`. Platform `RuntimeException` becomes an `IOException` with its cause. The output position is reset to zero before copying; existing force, full-file digest, manifest, pending transaction and HEAD protocols remain unchanged. A *test backend* that merely extends the file length does not establish physical allocation; only the Android implementation's successful method return could supply that external guarantee.

No Android service is wired to the seam, no runtime allocation call occurs in production or the existing E3 packages, and no test history/data migration is required. An unsupported probe can elect the old safe copy, but is not allowed to report `allocated=true`; whether future production should permit that fallback versus explicitly disabling writable SD is a policy for the mastermind based on device evidence.

The Android integration candidate, **not implemented or device-tested in E3I**, is:

```text
if SDK < 27: return false (existing safe-copy fallback)
open only the newly created app-private destination with Os.open(O_RDWR | O_NOFOLLOW)
try:
    if !storageManager.isAllocationSupported(fd): return false
    storageManager.allocateBytes(fd, exactImageBytes)
    return true
finally: close(fd), propagating any close failure
```

Never request a length smaller than an existing image (Android would truncate it), never call this on a source or committed image, and never assume the support probe removes races. On the future device, validate that reopened descriptor refers to the expected regular file and that the writer's original destination remains the same file; if that cannot be guaranteed without creating a safe same-FD opening abstraction, reject wiring rather than bypass file ownership safeguards. Always validate post-allocation size and full contents after the subsequent copy. Use a background worker, support cancellation before and after the synchronous allocation call, and preserve the original error if cleanup also fails.

## 5. Host verification and limits

New, isolated `VirtualSdImageAllocationTest` uses only disposable 1 MiB synthetic files, never real Android allocation or kernel ENOSPC. It proves:

1. A length-extended newly created destination can be overwritten from byte zero, independently checked against SHA-256, and published without mutating the parent generation.
2. Unsupported allocation (`false` with zero length) follows the previous copy, force and verification path.
3. Allocation `IOException` blocks baseline publication and working-copy creation; no false HEAD or pending marker; last verified HEAD/image and writer-lock recovery stay safe.
4. Claimed success without correct size, and unsupported fallback after unexpected resize, fail before publication.
5. An Android-like unchecked service failure is converted to an ordinary `IOException` outcome without throwing through the transaction coordinator.

Focus commands (with Android SDK environment variables set explicitly):

```sh
./gradlew --offline --no-daemon :app:testProductionDebugUnitTest \
  --tests dev.plump.emulator.VirtualSdImageAllocationTest \
  --tests dev.plump.emulator.VirtualSdGenerationStoreTest
```

**Focused result:** `BUILD SUCCESSFUL`; allocation tests 5/5, preserved generation-store regressions 29/29. No E3H test code or expected results were modified.

**Final affected regressions:**

```sh
./gradlew --offline --no-daemon \
  :app:testProductionDebugUnitTest :app:testE3testDebugUnitTest \
  :app:testE3interruptDebugUnitTest :app:testE3closeDebugUnitTest \
  :app:assembleProductionDebug :app:lintProductionDebug \
  :app:lintE3testDebug :app:lintE3interruptDebug :app:lintE3closeDebug
```

`BUILD SUCCESSFUL in 43s`; 150 actionable tasks, 49 executed and 101 up-to-date. Independently parsed JUnit XML: production **164/164**, E3test **164/164**, E3interrupt **167/167**, E3close **164/164** — **659/659** JVM tests, zero failures/errors/skips. Production ARM64 debug APK assembly passed; no APK was installed. Android lint: production **0 errors, 20 warnings**, E3test **0 errors, 29 warnings**, E3interrupt **0 errors, 29 warnings**, E3close **0 errors, 30 warnings**. The SDK emitted a known XML-schema version warning and Gradle reported existing deprecation warnings; these are not silent test skips.

Ignored build receipts: `app/build/p4-e3i-allocation/gradle-final.log`, JUnit XML under `app/build/test-results/`, lint reports under `app/build/reports/`. No native core modifications or new genuine-core/device execution were performed during E3I; E2–E3H real-core/fault evidence remains unchanged.

## 6. Separately authorized Android feasibility experiment — strict bounds

Prerequisites, **not authorization to run now**:

1. Mastermind approves one new disposable package ID and exact test APK SHA, validated build-only after E3I; do **not** reuse or reset any E3B–E3G installed histories or their three-write limits. Never use the production application ID or personal save/ROM paths.
2. Add a package-allowlisted Android implementation only for that disposable variant, with runtime API check, `O_NOFOLLOW` and correct FD close/exception semantics. Preflight the app-owned root and verify the exact pinned core and CC0/synthetic fixture identities; maintain at least a **2 GiB host-visible device free-space floor** before and after each bounded step, with the separate 768 MiB safety-margin policy from E3E. Abort without cleanup of historic user files if either margin is inadequate.
3. On a worker thread and a **new private image path** only, inspect `isAllocationSupported` and either: one successful bounded 128 MiB file-specific allocation and complete hash-verified copy, or a truthful unsupported result and safe fallback/rejection. Do not attempt actual ENOSPC, concurrent volume exhaustion, `allocateBytes(UUID,long)` as a reservation, root access, power loss, cache clearing outside the platform's ordinary API, or device setting changes.
4. Verify exact pre-/post- HEAD, immutable image and source hashes, pending-marker state, directory sync, save receipt and unchanged package identities. Exercise only the normal allocation and unsupported/error classification that can be reached *without* consuming device storage dangerously. Any failure is not success. A second fresh process must independently read the preserved generation; no new game data is imported.
5. Capture actual API level/filesystem support, timing, bytes requested, image length/hash and post-run device free space; cap the experiment's newly created image count and total bytes *before* approval. Retain the disposable artifacts; do not delete unrelated files or old experimental histories to reclaim space. Stop immediately on divergence.

An actual kernel ENOSPC, power cut, or durable future in-game rewrite under exhausted storage remains **out of scope even for that safe device experiment**; it requires a separate risk-accepted environment and cannot be inferred from ordinary file-specific allocation success.

## 7. Consolidated production-readiness gaps (avoid further isolated fault micro-milestones)

| Workstream | Current evidence / unproven requirement |
|---|---|
| New-image allocation | E3I host seam and official Android contract only; physical iQOO support and safe FD identity/reopen untested; initial seed producer not covered |
| Immutable-store durability | E2–E3G establish a tested transaction model, controlled native and Android fault/cold recovery; genuine kernel ENOSPC and power-cut durability are unverified. E3I makes no new claim here |
| Production DS storage integration | Writable DLDI intentionally **disabled** in regular gameplay. Need per-ROM/branch ownership, actual core mount/unmount and verified native close/flush coordination in ordinary session lifecycle, not just the E3 diagnostic host |
| Recovery and user-facing outcome | Production UI must correctly block game switching, retry and false “saved” receipts on unresolved HEAD or cleanup; offer verified cold recovery/native-save fallback and preserve gameplay navigation |
| Space, retention, backups | Budget at least the seed, immutable parent, new working image, bounded previous generations/quarantine, checkpoint and metadata. Add safe retention and local export/restore; never free the last good generation to make an allocation appear successful |
| Real device acceptance | Multiple genuine permitted DS fixture/game sessions, direct touch/audio, save/readback, cold restart, lifecycle/rotation, per-game isolation, restore and sustained performance on the iQOO; verify error messages on the actual app |
| Wider product scope | GBA/GB/GBC, DS/DSi and 3DS/New3DS remain separately gated; optional DSi/N3DS functionality and full offline/product UX are not established by E3I |

**Consolidated next engineering milestone recommendation (subject to mastermind approval):** After one narrowly scoped Android FD-allocation capability check, move to a **P4 production DS writable-storage integration-and-acceptance slice** with one real permitted gameplay fixture, save/restore/lifecycle error UX, backup/rollback safety, and an evidence-based enable/disable decision. Do not keep creating E3 allocation/fault submilestones as a substitute for a usable gameplay path. Any device operation requires a separate explicit owner authorization.
