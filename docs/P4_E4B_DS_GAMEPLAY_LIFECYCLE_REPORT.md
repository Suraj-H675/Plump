# P4-E4B — DS gameplay, terminal save, cold recovery and phone cleanup

**Execution date:** 2026-11-21 (Asia/Kolkata). **Acceptance status:** submitted to mastermind, not yet accepted. **Accepted starting commit:** `0e8b40a5a6cb811acfc5706bd31ae8f8fecb49fb`. No GitHub push or production writable-SD enablement.

## Scope, authority, isolation

Read the live canonical project-source pack and checked `main`, Git status, remote and ignored private directories. Existing unrelated owner changes to `docs/P3_TECHNICAL_REPORT.md` (modified) and `docs/P4_ENGINEERING_PLAN.md` (untracked) are preserved unchanged. Verified the mastermind's private E4A cleanup archives against their complete SHA-256 manifest before work, and again following device cleanup. Preflight Android package inspection found **only** production `dev.plump.emulator`. E4B never imported, reinstalled or accessed earlier E3/E4A experiments, personal ROMs, saves or any production-app data.

Added a single new explicitly allowlisted Android test identity, `dev.plump.emulator.e4journey`. This is **not** a general writable-storage activation and **not** an upgrade of `e4slice`. Only its package can run the E4B virtual-SD path. Normal `production` still has experimental JNI DLDI disabled and is not installed or modified by this milestone.

## Changes by file

| Path | Change |
|---|---|
| `app/build.gradle` | New `e4journey` flavor with distinct package, pinned verified E3F ELF, E4A CC0 source assets, explicit `E4B_JOURNEY` and exact expected-package gates |
| `app/src/e4journey/AndroidManifest.xml` | Disposable launcher opens the ordinary portrait dual-screen `DsActivity`, keeping its real SurfaceViews, touch, controls and AudioTrack |
| `app/src/main/java/dev/plump/emulator/EmulatorSessionOwner.java` | Small generic `Host.finalizeStorageBeforeUnload()` boundary; executes under existing transition lock after frame/audio quiescence and **before** native unload/ROM switch; per-owned-game result caching prevents repeated native close/commit |
| `app/src/main/java/dev/plump/emulator/DsActivity.java` | Actual native-close/transaction commit moved from `unloadGame()` into that terminal hook; unload refuses unfinalized working disks; compact Games/Pause/Save/Close actions and separate readable status row; non-committing pause/background, safe game switch, explicit cold recovery choice, stale-status callback suppression, touch/PCM/frame diagnostic receipts |
| `app/src/main/java/dev/plump/emulator/E4SdBridge.java` | Exact E4A/E4B allowlisted package and native SHA enforcement; retains existing Android descriptor/allocation/geometry/hash proofs, per-ROM canonical ownership and 10-image budget; one native-close consumption per Prepared; E4B permits more than E4A's three-write diagnostic limit without deleting older data |
| `app/src/main/java/dev/plump/emulator/E4JourneyStatus.java` | Explicit `NO_GAME`, `UNSAVED`, `PAUSED_UNSAVED`, `SAVING`, `COMMITTED`, `NOT_COMMITTED`, `CLEANUP_UNRESOLVED`, `RECOVERY_REQUIRED`, `COLD_RECOVERED` states; **only** complete, cleanup-resolved `COMMITTED` may claim a saved generation |
| `app/src/main/java/dev/plump/emulator/E4JourneyEvidence.java` | Disposable-package-only bounded 64 KiB app-private event journal for observable device evidence because this device's ADB logcat returned no Plump tags; journal is non-authoritative and cannot establish or modify save outcomes |
| `app/src/test/java/dev/plump/emulator/EmulatorSessionOwnerTest.java` | Tests terminal commit ordering, no publication on pause/resume, failure blocking switch/unload/resume, no duplicate terminal callback, cleanup-unresolved refusal |
| `app/src/test/java/dev/plump/emulator/E4JourneyStatusTest.java` | Tests saved/unsaved distinction for all storage outcomes, cold recovery and cleanup uncertainty |
| `app/src/test/java/dev/plump/emulator/E4SdImageBudgetTest.java` | Adds exact new/old experimental package/production exclusion tests |

There is deliberately **no automatic image retention/pruning**. The existing strict store preserves every verified generation and its historical parents, retains quarantines, refuses unsafe or incompatible authority, and blocks more images after the ten-image admission cap (10 × 128 MiB, including the seed). The last verified committed generation is never garbage-collected to make headroom. A correct automatic retention scheme must first prove parent/HEAD/branch, active lease and pending marker dependencies across Android interruption; E4B does not make that unproven policy writable.

## Exact Android binary/device facts

| Attribute | Verified value |
|---|---|
| Device | iQOO I2202, stock Android 14, API 34 |
| Newly installed test package | `dev.plump.emulator.e4journey`, version code 8, suffix `-e4b-cc0-disposable` |
| Exact tested APK SHA-256 | `4d4b8126a6c62cf5c28e5f5314c64667ccdda3c70da1db68640122c099d033ac` |
| Installed and embedded arm64 melonDS SHA-256 | `abedb9ee7c1fcdc91a6b4451d3fba7fc9679f922e8b665c745e07a589eab27ad` |
| Embedded pinned licensed CC0 Alpha / Beta ROM SHA-256 | `1dbbf7e6dea0068a4495b5d3fff5d20f61b099ba48bf9fc0dc0512b136c40588` / `e01a1934e49732c6266bef6b51e64ae74ae5d0d5a426d802cf311f29854823e5` |
| Verified 1 MiB Android allocation probe | API 34 `supported=true`, `allocated=true`, `copyHash=verified`; image-specific existing descriptor checks retained |

Only E4B was installed/reinstalled (without clearing its own data), backgrounded, force-stopped and uninstalled. No device-wide setting, unrelated application or personal storage was changed.

## Actual real-core gameplay and storage journey

The new, genuine native melonDS Libretro core ran the real ARM9/BlocksDS CC0 DLDI homebrew with the normal two portrait displays and input/audio loops. After the user approved “Open verified save” on the cold-recovery dialog, the app journal recorded `REAL_DS_FRAMES frames=180 posted=180 rejected=0`, lower-screen `TOUCH_DOWN inside=true dsX=128 dsY=43` and `TOUCH_UP`, on-screen virtual control `BUTTON_MASK=16` then `0`, `AUDIO_TRACK_STARTED rate=32728 stereoPCM16` and `AUDIO_PCM_BUFFER samples=2048`. Actual PCM retrieval and AudioTrack operation are verified; subjective audible output quality was **not** independently measured. The normal pause/resume and Android Home/return produced no virtual-SD saved claim.

| Device event | Real Android receipt; generation 0/1 is the seed |
|---|---|
| Alpha in-game write, explicit Save → native close → immutable HEAD → restarted game | **`COMMITTED Alpha seq=2 counter=1`**, 18 native DLDI writes / 534 sectors; SHA `73ca5be734d570d6fe873caec0abb84812b3eb5b26673d95efce0e977c2737e0`; cold readback matched and real frames posted again |
| One safe interruption | Deliberate **force-stop of only this disposable process** with a newer working image uncommitted; next launch displayed actual `RECOVERY_REQUIRED` chooser; affirmative verified-only choice produced `COLD_READBACK Alpha seq=2 counter=1` with the same SHA; uncommitted image **not promoted** |
| Controlled non-destructive failure | One-shot **pre-allocation** Beta admission denial: `BETA_ALLOCATION_REFUSED_ONCE no-new-image` and `NOT_COMMITTED Beta`; the old Alpha session first committed `seq=3 counter=2` SHA `421c8f06af1d1c3f59fa2c33d3d03e2baf0ddc722452d3280565c3648c972510`; **no Beta image/root created**, and later Alpha `seq=3` cold-opened intact |
| Actual switch to second game | Before native unload, Alpha committed **`seq=4 counter=3`** SHA `1b1593c735f68048dc295851640aebff0b34343440b60bb7a69400ff8c6b60e0`; Beta initialized its distinct per-ROM canonical store `seq=1 counter=0` and rendered genuine DS frames |
| Return from Beta to Alpha | Beta native closed and **`COMMITTED seq=2 counter=1`**, 18 writes/534 sectors SHA `fb0c167cc27b61c0690ead4e108ec6221b182fa04e7656e6b91c71db48f98775`; Alpha separately cold-opened its own `seq=4 counter=3` with unchanged SHA, real audio and frames |
| Explicit Save and Close | Alpha `COMMITTED seq=5 counter=4`, 14 writes/532 sectors, SHA `af50964e3215dc899f6cc58f9df94840b8f9ef96ff6e0f1b111b788d63d0944f`, then `SAVE_AND_CLOSE success=true`; Android launcher returned |

Independent **read-only device** commands inspected Alpha HEAD sequence 5, Beta HEAD sequence 2, and calculated SHA-256 on the respective 128 MiB immutable generation files. Exact hashes matched the app journal and both later **archived** generation files. No other ROM's generation advanced as an effect of another ROM's cold readback. The native E3F close receipt, genuine in-game FAT16 counter/report verification, immutable SHA and strict HEAD publication remain the actual durability authority, not the diagnostic journal.

## Full verification results

The complete offline six-variant Gradle check, **after the journal and final source edits**, ran:

```sh
./gradlew --offline --no-daemon \
  :app:testProductionDebugUnitTest :app:testE3testDebugUnitTest \
  :app:testE3interruptDebugUnitTest :app:testE3closeDebugUnitTest \
  :app:testE4sliceDebugUnitTest :app:testE4journeyDebugUnitTest \
  :app:assembleProductionDebug :app:assembleE4journeyDebug \
  :app:lintProductionDebug :app:lintE3testDebug \
  :app:lintE3interruptDebug :app:lintE3closeDebug \
  :app:lintE4sliceDebug :app:lintE4journeyDebug
```

**BUILD SUCCESSFUL in 1m 3s**, 238 tasks. Independently summed JUnit XML: production **174**, E3test **174**, E3interrupt **177**, E3close **174**, E4slice **174**, E4journey **174** = **1,047/1,047**, zero failures/errors/skips. Lint has zero errors across all six flavors; warning counts 21, 30, 30, 31, 22, 22. Exact ignored run log: `app/build/p4-e4b/final-full-regression.log`.

The **real Linux native writer** script `scripts/test-p4-e1b-real-dldi-writer.sh` passed genuine Alpha/Beta file writes, separate ROMs, 3 cold progressions, copied branch, corrupt-record and read-only rejection using the existing exactly SHA-pinned E2 host override. The genuine core **native-failure matrix** `scripts/test-p4-e3a-e2-native-failures.sh` passed all write, flush and close defects: each child rejected a false commit and retained the original canonical image. These tests are host-native, not new device-injected faults. Ignored logs: `app/build/p4-e4b/native-homebrew-regression.log` and `app/build/p4-e4b/native-close-fault-regression.log`.

A scoped Main Codex GPT-6 Luna xhigh read-only review session was attempted but hit its time limit before delivering a coherent independent audit; it is **not** counted as an accepted code review. All claims above rely on deterministic tests and observed Android/host receipts.

## Mandatory privacy-safe device cleanup

The latest new disposable package was **force-stopped**, the **exact installed APK** obtained and SHA-verified against the built artifact, then its entire **own app-private data** archived through `run-as` as a compressed tar **before uninstall**. The archived 68-member tar was checked for unsafe paths/links; gzip integrity passed. Its Alpha sequence-5 and Beta sequence-2 HEADs, full 128 MiB images' exact SHA-256 and the 95-event journal all passed independent archive readback. A three-file SHA-256 manifest was checked **both before and after uninstall**. The existing earlier E4A archive was also reverified and left unchanged.

| Cleanup quantity | Verified amount |
|---|---:|
| Initial device /data free before E4B install | 18,143,464 KiB |
| Immediately before E4B uninstall | 16,806,512 KiB |
| Immediately after E4B uninstall | 18,129,040 KiB |
| Reclaimed upon E4B uninstall | **1,322,528 KiB (~1.26 GiB)** |

The exact command `adb uninstall dev.plump.emulator.e4journey` returned **Success**. The subsequent Android package list contained **only** `package:dev.plump.emulator`. No test app icon or app-private image history remains on the phone, and no old history was restored. The private, Git-ignored E4B archive and cleanup receipt remain in owner-controlled offline storage for mastermind review; **neither archive nor test APK is in Git**.

## Limitations, retention decision and one recommended next gate

- **Only** pinned CC0 Alpha/Beta and **canonical** virtual-SD branches passed this device journey. Actual arbitrary commercial DS/DSi saves, branch-aware promotion/recovery, cartridge EEPROM + SD concurrency, or production state serialization are not enabled or verified.
- The positive cold restore uses a deliberate chooser from a prior RUNNING/PAUSED receipt, then strictly reads the latest committed generation. It does not restore an uncommitted frame, and no unverified state may silently become a save.
- The controlled Beta denial is **admission-level**, not actual Android ENOSPC, power loss or an injected native close failure on this phone. Native failure rejection is independently established by the host matrix.
- **Automatic history retention remains disabled**: rewriting an unknown ancestor, orphan quarantine, pending candidate, or incompatible older generation must not be guessed safe. The ten-image cap fails closed and eventually blocks further saves until a separately accepted dependency-aware retention/backup policy is implemented.
- The E4B compact gameplay status row and AlertDialog are narrowly scoped functional UX, not approved final Plump UI redesign. Final touch ergonomics, audible quality, transitions across more Android interruptions, backups/restores and historical branches require independent on-device acceptance.

**Recommended single next gate for mastermind review:** prove a **branch/parent-aware, backup-first virtual-SD retention and lifecycle integration** that keeps the last verified committed data and unresolved recovery authority, then exercise a longer controlled DS user session with explicit save/recovery UX. Do not automatically enable production writable virtual SD, increase the test quota, restore archived histories or proceed to a different milestone.
