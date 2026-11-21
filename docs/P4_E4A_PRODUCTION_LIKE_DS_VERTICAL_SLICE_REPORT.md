# P4-E4A — Production-like DS writable-SD vertical slice

**Execution:** 2026-11-21, iQOO I2202 (Android 14 / API 34). **Review state:** submitted to mastermind; E3I was previously accepted. **Base HEAD:** `6e6f44d1ccebe3038c96dff7903000fe1fe4499c`.

## Verdict and evidence level

**On-device vertical slice PASSED its bounded CC0/canonical use case:** Plump's ordinary portrait dual-screen `DsActivity` drove the genuine pinned melonDS core and an on-device 128 MiB FAT16 working image. The game itself produced a real libfat/DLDI counter file and independently reopened it. After native close and verified receipt, the accepted transactional store published immutable generations. Both Alpha and Beta achieved separately verifiable generation histories, with cold Android-process readback of the exact committed bytes. Normal Home/background return and one force-stop while a new working image was uncommitted preserved the last verified HEAD.

**Not a production-activation or product acceptance claim.** Writable virtual SD is *still disabled* in the ordinary `dev.plump.emulator` installation. The new test path is limited to two hard-pinned CC0 homebrew ROMs, one `canonical` branch per ROM, the E3F corrected 128 MiB FAT16 core, a fixed test budget, and explicit full-game restart after a durable save. No arbitrary DS game, branch migration, save-state replay, crash chooser, local backup, or user-facing production retention policy has been proven here.

## 1. Authoritative sources, checkout and isolation

Verified the canonical Plump checkout, one worktree on `main`, the accepted E3I base commit, and the current private project-source master documents before mutation: `00_READ_FIRST.md`, decision register, storage/save contract, architecture, engineering/workflow rules, acceptance matrix and P4 phase gate. The local private pack stays Git-ignored and untracked and is not reproduced here. The pre-existing owner changes to `docs/P3_TECHNICAL_REPORT.md` (modified) and `docs/P4_ENGINEERING_PLAN.md` (untracked) were never edited, staged or removed. The GitHub remote was not pushed, and no emulator-core revision was changed or rebuilt.

Device read-only preflight established `ro.build.version.sdk=34`, product I2202, `/data` approximately 5,177,160 KiB initially available, and eight pre-existing Plump identities. `dev.plump.emulator.e4slice` was **not installed** before the milestone. The owner-authorized isolated package was added without changing, clearing, uninstalling or upgrading any earlier package, including production and E3B–E3G. No personal games, firmware, saves, other app data, system settings or existing E3 history were read or changed. No root, deliberate kernel ENOSPC, power cut or package-data clearing was used. Only that package was force-stopped/reinstalled.

## 2. Implemented paths and exact ownership model

| Path | Change and authority |
|---|---|
| `app/build.gradle` | Explicit `e4slice` flavor, exact package `dev.plump.emulator.e4slice`, binary/ROM/baseline hash gates, separate `build/e4slice-core` staging; E3F DLDI C++ macro only in the new flavor; production stays disabled |
| `app/src/e4slice/AndroidManifest.xml` | The ordinary `DsActivity` is the sole E4 launcher, with existing dual-screen controls/surfaces; production library launcher does not acquire experimental write access |
| `app/src/main/java/dev/plump/emulator/DsActivity.java` | E4-only licensed ROM chooser, full-size game stop-and-restart save action, asynchronous store creation/switch, normal renderer/audio/touch reuse, `EmulatorSessionOwner` quiescence and native close before commit, truthful uncommitted/committed/error messages; normal cartridge saves untouched |
| `app/src/main/java/dev/plump/emulator/E4SdBridge.java` | Hard package/native pin, app-private storage root, bounded allocation probe, FD identity checks, image budgets, seed SHA/geometry, per-ROM immutable store, strict FAT record/counter verification, commit receipt verification |
| `app/src/main/java/dev/plump/emulator/E3DiagnosticFatRecord.java` | Move the accepted E3 read-only FAT16 verifier into common source; preserve original Alpha API and add exact Beta identity/record parser; no host-side editing of game-written file |
| `app/src/test/java/dev/plump/emulator/E4SdImageBudgetTest.java` | Three checks covering maximum-image-count admission, exactly-once allocation accounting, and invalid counts |

The isolated root is `files/e4-only/rom-<exact-sha256>/canonical`. Immutable generations and alternated HEAD slots remain owned by `VirtualSdGenerationStore`; the working image is held under its writer lock. The E3F native close ABI is exactly `NativeDs.closeE3Dldi()` with 22 status fields, decoded by the existing `NativeDs.e3Receipt()`. `EmulatorSessionOwner` stops real frame/audio threads before `Host.unloadGame`; only then is the image closed, validated and committed. The session may not switch to the next ROM if native close, FAT record verification, transaction commit, or cleanup is unsafe. Normal pause/background **does not claim an SD commit**, does not remount FAT, and retains in-process gameplay.

Two genuine source defects surfaced during device bring-up and were corrected:

1. Normal DS periodic **cartridge** save admission was incorrectly applied to the E4 DLDI-only homebrew, entering recovery due to a nonexistent cartridge-timeline promotion path. E4-only `save()` now explicitly distinguishes an uncommitted DLDI image from cartridge SRAM and does not issue a false durable-save claim. Ordinary DS cartridge-save code remains unchanged.
2. The E4 image-count guard counted a prospective new image once before `CREATE_NEW` and then again after the empty inode existed, refusing a permitted final working copy. The callback now tests already-created files without double counting, while independently rechecking free space and physical allocation. The bounded cap is **ten** 128 MiB images (up to 1,280 MiB nominal), including seed, committed, working and quarantined images. No history was deleted to fix this bug.

## 3. Exact installed APK and core evidence

| Attribute | Verified |
|---|---|
| Package / version | `dev.plump.emulator.e4slice`, version code 8, version `0.2.3-p4br-ds-reload-e4a-cc0-disposable` |
| Final tested APK | `app/build/outputs/apk/e4slice/debug/app-e4slice-debug.apk` |
| Final APK SHA-256 | `09185cf939b9fce469183b486b203dce67b39278a5bcf713375645e39392aada` |
| Embedded arm64 melonDS core | **E3F corrected**, `abedb9ee7c1fcdc91a6b4451d3fba7fc9679f922e8b665c745e07a589eab27ad` |
| Embedded Alpha CC0 `.nds` | `1dbbf7e6dea0068a4495b5d3fff5d20f61b099ba48bf9fc0dc0512b136c40588` |
| Embedded Beta CC0 `.nds` | `e01a1934e49732c6266bef6b51e64ae74ae5d0d5a426d802cf311f29854823e5` |
| Immutable 128 MiB FAT16 seed | `14788027f3601eafd227b15fd1ce50563f134d82ba47d3746b5f72d84539bd8e` |

The ELF and both game assets were SHA-256-checked independently inside the APK before installation. Builds and device tests use the existing frozen E3F/BlocksDS inputs: no native core version bump and no illicit game assets. Initial package installation, then two `adb install -r` updates **only to the new disposable package**, were successful; existing E4 test data were retained between updates. The final installed APK matches the hash above.

## 4. Android descriptor allocation and controlled space budget

On API 34, `StorageManager.isAllocationSupported(FileDescriptor)` returned `true`, and a bounded **1,048,576-byte** real `allocateBytes(fd, bytes)` succeeded. The test opened a brand-new regular private-file inode with `O_NOFOLLOW`, verified `st_dev`/`st_ino` for descriptor versus pathname before/after, verified exact file length, overwrote all 1 MiB from byte zero with deterministic data, forced it, and independently SHA-256-verified the result. Device receipt: `E4A_ALLOC_PROBE ... supported=true allocated=true byteIdentity=verified bytes=1048576 ... elapsedMs=28` on the final cold run. No existing save/committed image was resized or allocated.

The same supported API subsequently allocated each new 134,217,728-byte bootstrap/working image **only before copy**, with FD identity, exact size and a full source/destination hash check. Android allocation does not reserve extra HEAD/manifest/quarantine capacity or guarantee future native rewrites; the existing store and real I/O error handling remain authoritative. The implementation falls back to the old safe verified-copy path when the feature is unsupported. This supported-device case does not verify that fallback on a real unsupported Android filesystem.

Before every full-size write, the app rechecks the `/data` free-space floor of **2 GiB plus 768 MiB headroom**, its separate allocation preflight and ten-image count; failure refuses admission and never deletes a preserved generation to free space. The last read immediately after the E4 gameplay tests was **3,920,752 KiB available**, approximately 3.74 GiB, above the required safety floor. A later read-only closeout check unexpectedly reported **11,538,892 KiB available** (about 11 GiB). No device storage cleanup was commanded, so the cause and whether Android or another process reclaimed space are **unknown**; do not attribute this change to the test package. The final recheck still found exactly nine 128 MiB `dldi_sd_card.bin` files plus one 128 MiB seed, and separately validated both committed HEAD identities. The owner retains these E4 test-only histories for review. No additional allocations are approved by this E4A report.

## 5. Real gameplay, native close, immutable HEAD and cold recovery receipts

All of the following are **actual Android device observations** using the real pinned core and licensed CC0 ROMs, not mock writes:

| Event | Native / storage proof |
|---|---|
| Alpha initial new game | `COLD_HEAD ALPHA seq=1 counter=0`, genuine core loaded; DS frame metrics `181 posted=181 rejected=0`, about 59.99 FPS; in-game text displayed `RESULT: PASS`, `PREVIOUS: 0`, `COUNTER: 1`, and successful game write/flush/close/reopen checksum check |
| Alpha first durable save | **COMMITTED Alpha seq=2 counter=1**, **18 native DLDI write calls**, 534 written sectors; SHA-256 `dcfef8e86f187ce9fe249da0c1da26751dacf7f6570d73ba07bde6add6d073ea` |
| Alpha in-process next session | Same committed SHA revalidated as `COLD_HEAD ALPHA seq=2 counter=1`, new working image created; genuine DS frames resumed |
| Normal background/foreground | Android Home and activity return retained the **same app process** (PID 2364), no silent SD publication; real DS frames continued at approximately 59.8 FPS |
| One controlled interruption | Only `e4slice` force-stopped with the next working image uncommitted. Cold start in a **new process** (PID 4504) verified **Alpha seq=2 counter=1** and the original immutable SHA; abandoned working image was quarantined, not adopted |
| Alpha after interrupted work | Successful **COMMITTED Alpha seq=3 counter=2**, 14 native write calls/532 written sectors, SHA-256 `7bfa26edacd0c57607a13635ee35f996650de8da698b2c5d429aececc57f4f98` |
| Switch to different pinned ROM | Alpha closed and committed before switching to per-SHA **Beta** directory. Beta starts its own independent `seq=1 counter=0`, not Alpha's progress |
| Beta first durable save | Successful **COMMITTED Beta seq=2 counter=1**, 18 native write calls/534 written sectors, SHA-256 `bfc5c02cc4ba82fd637019c12adca5c57d5a96a860b984cb427758b623d52c88` |
| Separate-process Beta restore | Final APK launched with pinned `E4_FIXTURE=beta` in fresh PID 4658, verified `COLD_HEAD BETA seq=2 counter=1`, same committed image hash; genuine DS frames rendered at approximately 59.99 FPS |

**Independent ADB app-private verification, read-only:** `HEAD.1` Alpha has `sequence=3`, generation `8a535b14-752e-4ac9-9d15-72725fd0fdc7`; `HEAD.0` Beta has `sequence=2`, generation `49ba44c2-21df-4a83-904e-8b03ca34ab19`. Direct device `run-as ... sha256sum` of those two **immutable generation** image files produced, respectively, the exact Alpha `7bfa26ed...` and Beta `bfc5c02...` digests above. This independently corroborates the app's digest receipts. Old committed generations remain present.

App-only test log receipt: ignored `app/build/p4-e4a/device-e4a-app-only.log`. No raw screenshot is retained, avoiding unrelated on-screen content; the initial on-device gameplay was inspected but media proof is intentionally limited. Android package-private test files were not exported, modified or copied to public repository paths.

## 6. Final host/native verification

**Full affected offline Gradle run** (explicit `ANDROID_HOME`/`ANDROID_SDK_ROOT`):

```sh
./gradlew --offline --no-daemon \
  :app:testProductionDebugUnitTest :app:testE3testDebugUnitTest \
  :app:testE3interruptDebugUnitTest :app:testE3closeDebugUnitTest \
  :app:testE4sliceDebugUnitTest :app:assembleProductionDebug \
  :app:assembleE4sliceDebug :app:lintProductionDebug \
  :app:lintE3testDebug :app:lintE3interruptDebug \
  :app:lintE3closeDebug :app:lintE4sliceDebug
```

**BUILD SUCCESSFUL in 52 s**, 206 tasks (55 executed, 151 up-to-date). Independently summed XML: production **167/167**, E3test **167/167**, E3interrupt **170/170**, E3close **167/167**, new E4slice **167/167**: **838/838**, zero failures, errors or skips; includes three new E4 image-cap regressions in each variant. Production and E4 disposable ARM64 debug APK assemblies pass. Lint has zero errors across all five flavors; warning counts **21, 30, 30, 31, 22** respectively. SDK XML and existing Gradle deprecation warnings remain, without test skipping. Logs: ignored `app/build/p4-e4a/final-regression.log`; JUnit XML and lint reports under `app/build`.

**Genuine Linux homebrew native writer:** `scripts/test-p4-e1b-real-dldi-writer.sh` required a pinned host SHA different from its historical default because the local original-host artifact is now the accepted E2 build. The first attempt stopped at the SHA gate without executing a ROM. The supported `PLUMP_E1B_HOST_CORE` and `PLUMP_E1B_HOST_CORE_SHA256` overrides were then set to the independently SHA-confirmed **existing** E2 host core `3737f32e0c438a2dd5836abe1786c58ff02e93525239027c5d78b4c6b9df38c9`; no core was rebuilt. The rerun **PASSED** real Alpha three cold progressions, Beta two progressions and cross-ROM separation, copied historical branch, corrupted game record and read-only media rejection. Generated evidence uses a new uniquely owned ignored root: `app/build/p4-e1-b/runs/acceptance-uX4R9U1D`; old acceptance roots untouched. Receipt `app/build/p4-e4a/host-real-dldi-alpha-beta.log`.

**Pinned genuine Linux native failure matrix:** `scripts/test-p4-e3a-e2-native-failures.sh` **PASSED** DLDI write, stream flush and file close fault modes. Each failed native child rejected publication (expected exit 1), retained canonical seq1 and original seed SHA `14788027...`. Host matrix exit 0, fresh ignored fault roots; old E3 history untouched. Receipt `app/build/p4-e4a/host-native-close-fault-regression.log`.

## 7. Failure semantics, limitations and next gate

| Classification | E4 behavior / evidence level |
|---|---|
| `COMMITTED` | Only after real pinned native close receipt, real game FAT record/counter validation, successful store HEAD publication, cleanup resolved, and independent generation readback. **Device verified for Alpha and Beta** |
| `NOT_COMMITTED` | Bad native write/close or mismatched game record rejects a commit and blocks unsafe game switch; existing E3H/host native fault tests cover analogous failure cases. **Not deliberately re-injected on the phone in E4A** |
| Cleanup unresolved / `RECOVERY_REQUIRED` | The accepted store retains pending/recovery authority and the session owner blocks switching on native close/transaction uncertainty. **Host-tested by inherited E3 suite; not device-injected in E4A** |
| Low-space / image cap | Prospective and allocated file count, byte budget and per-file support are enforced. The first mobile cap refusal was safe but exposed a double-count bug, fixed and unit-tested. **Corrected mobile cold allocation at the new cap was device-verified** |

**Remaining gaps:** Experimental `canonical` branch only; no user-selected historical-branch lifecycle or same-game branch isolation on this phone (host E1-B branch fixture remains separate evidence). Saves require an explicit **stop/close and restart**; background/pause keeps a live uncommitted image, not an instant safe checkpoint. A cold recovery chooser, backup/export/restore, retention/quarantine policy, production quality user-visible error UX, console compatibility, DSi, GB/GBC/GBA or 3DS functionality were not authorized for E4A. The existing compact DS toolbar can truncate long E4 outcome strings on narrow devices; full text is logged, but a final product status treatment still needs actual UI interaction verification. Real touch gestures and audible audio were not independently reverified for E4A (the standard DS host already contains those P3-tested paths); zero AudioTrack underruns in sampled intervals do not establish audio correctness. No actual kernel ENOSPC or power-loss test was attempted. The final ten-image cap intentionally halts more allocations rather than automatically deleting data; the current Beta working image is uncommitted, while last verified Alpha/Beta HEAD images remain readable.

**Recommended next integration gate, subject to mastermind approval:** a single **P4 production DS integration/UX gate**: reconcile stop/close with explicit save confirmation and the session owner's lifecycle, implement protected bounded retention and usable app-facing error/recovery, separately prove historical branch isolation and local backup/restore, then device-verify a normal multi-session game journey with permitted fixtures and a controlled production activation decision. No new Android test package, quota expansion, actual kernel ENOSPC, production write activation or new milestone is automatically authorized here.

**Final device state:** the new E4 package is installed but backgrounded using Home, no other app was deliberately targeted, test histories retained with HEADs rechecked, and `/data` most recently reported 11,538,892 KiB available after the unexplained increase from the 3.74 GiB immediately-post-test reading. Earlier Plump package identities are still installed; no public APK release or GitHub push. Android's own file allocator can reclaim device caches; this test did not inspect or assert the behavior of other apps' caches.
