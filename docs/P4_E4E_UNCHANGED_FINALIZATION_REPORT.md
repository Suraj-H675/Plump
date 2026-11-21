# P4-E4E — Verified unchanged DS native-SD close and SAF picker lifecycle

**Execution:** 2026-11-21–22 (Asia/Kolkata). **Accepted input:** local E4D commit `c16d20f87afbd522f44db72c59286e10fdf1db71`. **Status:** implementation and bounded Android experiment completed, awaiting mastermind review. **Scope:** exact new disposable `dev.plump.emulator.e4clean` package; NOT production writable DLDI or a licensed commercial-ROM compatibility claim.

## Source and repository authority

Before development, checked the canonical Plump Git root, `main` and accepted E4D HEAD, remote, one worktree and clean staged area. Read the live ignored source pack (`00_READ_FIRST`, decision register, architecture, save-integrity contract, engineering standard, P4 acceptance matrix and phase gates). Preserved without edits/staging the owner's unrelated modified `docs/P3_TECHNICAL_REPORT.md` and untracked `docs/P4_ENGINEERING_PLAN.md`. Did not restore, modify or delete archived E3/E4A–E4D histories. Private evidence remains Git-ignored.

The authority model is unchanged: **the native SD image under a verified immutable generation and strict HEAD is authoritative**, while the emulator-state checkpoint, resume pointer and Android session receipt are separate. A successful DLDI close alone is not a new save, and the guest write-call count alone is not proof of an unmodified image.

## E4D failure reproduction and root cause

Read-only source evidence: the accepted E4D export journal showed `SAF_EXPORT_PROVIDER_READBACK status=VERIFIED_AFTER_CLEAN_WRITE`, then `STATUS state=NOT_COMMITTED`, `SAVE_AND_CLOSE success=false` and `RECOVERY_REQUIRED`. The previous canonical HEAD and independently hashed export remained valid. The original `E4SdBridge.Prepared` rejected any close unless both `fields[7]` (sectors written) and `fields[11]` (guest DLDI write calls) were positive. This rule prevented closing an otherwise verified unchanged session.

The new E4E-only Android app initially reproduced the failure before changing the byte-level policy. Native receipt:

```text
state=4 fatResult=0 writeCalls=0 sectorsWritten=518
writeErrors=0 dirty=1 flushAttempted=1 flushSucceeded=1
closeAttempted=1 closeSucceeded=1 returned=1
SAVE_AND_CLOSE success=false
```

Importantly, the **raw working image was not identical to canonical**: immutable canonical seq4/counter3 full image SHA-256 `8c7c89f56dc42353b9530548e4afa913365a4a04c9cc0acb01178ce3554d7438` versus working image SHA-256 `5824164e8233595772197158e7e65bd558bf66fd302f7eb2eddced77668becd0`. Before further Android writes or a cold restart, saved the **complete** unresolved app-private history as `fail-closed-pre-restart-private.tar.gz`.

An independent, offline, full **128 MiB byte-by-byte comparison** of those archived images found exactly **one differing FAT16 sector, LBA 516**, with only **two bytes differing**: offsets **110 and 118** within that sector, the FAT16 creation/last-write time fields of the injected homebrew short filename `PLUMP-~1NDS`. The observed values were `0x04` versus `0x2a` at those two offsets. The pinned melonDS source in the verified engineering workspace routes homebrew loading through `CartHomebrew.cpp` to `FATStorage::InjectFile`, which independently explains a frontend-owned ROM metadata write even with **zero guest DLDI write calls**. The actual native record, native close/flush and core revisions were inspected; no speculative emulator-core replacement was introduced.

## Corrected, tightly bounded terminal disposition

The E4E-only `UNCHANGED` path is **not** a new native save transaction, does not publish a new generation, and is never triggered by a successful or failed close in production or older experimental package variants.

1. The normal `EmulatorSessionOwner` first quiesces frame and audio loops under the transition lock. The JNI `NativeDs.closeE3Dldi()` operation closes the pinned core's native storage under its own mutex, once.
2. Validate the full 22-field ABI: correct `CLOSED` state/version, expected 128 MiB size, no first/last error, zero read/write/DLDI failures, non-read-only mount, no folder sync, successful native close, and successful flush for dirty storage. Reject inconsistent DLDI call/sector counts and any bad FAT result. Never trust zero guest calls alone.
3. For real guest DLDI writes, keep the accepted `commitTransaction` path, required guest counter increment, valid native close and independent image/HEAD readback; an unsuccessful generation publication or cleanup never grants an `UNCHANGED` fallback.
4. For zero guest DLDI write calls, read/validate the existing FAT guest record and require **exactly the previous committed counter**. When the core reports housekeeping sectors and a dirty, successfully flushed image, allow only the pinned fixture's uniquely identified injected ROM short-entry FAT16 **creation time (bytes 14–15) and last-write time (bytes 22–23)** to differ. Compare **every one of the 134,217,728 bytes** before mutating anything. Any other changed byte (FAT contents, directory name, size, game record, payload, filesystem metadata, extra image) is a **rejected/uncertain close**, never a clean one.
5. After the full byte comparison, normalize those four timestamp fields **only on that session's disposable working image** (not in any committed generation). Force the working file, then call the existing generation store's new `retireVerifiedUnchanged`. It rechecks strict HEAD/base identity under the retained writer lease, exact tree/no-link rules, exact image geometry, FAT validation, and complete image SHA equal to the last committed generation.
6. Only after those checks may the exact unneeded session working image and its empty session directories be deleted, the working-directory parent synced and the writer lease closed. Success returns the **same HEAD generation**, `UNCHANGED`, and player-facing **“Closed — last verified save preserved ... No new save was created.”** `confirmedSaved()` remains **false** for unchanged closure.
7. A mismatched image, receipt, changed authority, failed validation or uncertain cleanup preserves recovery semantics and **blocks unsafe unload/switch**. No other generation, ancestor, quarantine, backup or old test history is pruned.

The injected-ROM timestamp normalization is a **strictly scoped experimental workaround** for an observed melonDS homebrew mounting side effect. It must **not** be assumed safe for arbitrary games, other core revisions, additional timestamp fields or production adoption. A longer-term upstream-core solution could avoid this internal mutation at source.

## Exact code changes

| File(s) | Change |
|---|---|
| `app/src/main/java/dev/plump/emulator/VirtualSdGenerationStore.java` | Adds terminal `UNCHANGED` outcome and exclusive lease-held, strict HEAD/whole-image-verified working-copy retirement. Does **not** alter generation publication or HEAD protocols |
| `app/src/main/java/dev/plump/emulator/E4InjectedRomTimestamp.java` | New bounded, host-testable exact FAT16 injected-homebrew short-entry timestamp verifier and ephemeral-only normalizer; checks all source/working bytes before any allowed byte restoration |
| `app/src/main/java/dev/plump/emulator/E4SdBridge.java` | Full native receipt classification and mutually exclusive `COMMITTED` versus `UNCHANGED` outcomes; guest record and normalized whole-image evidence; new exact E4E package gate |
| `app/src/main/java/dev/plump/emulator/EmulatorSessionOwner.java` | Terminal owner may retire on verified `UNCHANGED` **or** verified `COMMITTED`, never on `NOT_COMMITTED` or unresolved cleanup; stop/unload ordering and duplicate-finalization guards retained |
| `app/src/main/java/dev/plump/emulator/DsActivity.java` | Truthful player status and bounded receipt/event evidence; maintains standard dual-screen/touch/control/audio host; E4E-only **Reject close** control simulates bad receipt by mutating a Java *copy*, not the core image |
| `app/src/main/java/dev/plump/emulator/E4JourneyStatus.java`; `E4JourneyEvidence.java` | Unchanged close never says “SAVED”; separate exact E4E package-scoped private event journal |
| `app/src/main/java/dev/plump/emulator/VirtualSdPortableBackup.java` | Rejected wrong-ROM/import validation may delete an **exclusively created and provably never-published** `.stage-UUID` import scratch tree after exact structure/no-link checks. Any stage after a rename attempt or uncertain publication remains preserved |
| `app/build.gradle`; `app/src/e4clean/AndroidManifest.xml` | One **new disposable** `dev.plump.emulator.e4clean` UID, E4E-only gates, existing verified frozen melonDS native core and licensed CC0 assets, no production DLDI enablement |
| `app/src/test/java/dev/plump/emulator/E4NativeCloseReceiptTest.java` | Exact native receipt success, housekeeping, write/flush/close-error and contradictory counter tests |
| `app/src/test/java/dev/plump/emulator/E4InjectedRomTimestampTest.java` | Exact FAT16 time normalization, unrelated FAT/payload mutation, symlink, duplicate alias and geometry rejection |
| `app/src/test/java/dev/plump/emulator/VirtualSdGenerationStoreTest.java`; `EmulatorSessionOwnerTest.java`; `E4JourneyStatusTest.java` | Strict same-HEAD/same-image close, dirty/corrupt rejection, duplicate terminals, switch ordering, player status |
| `app/src/test/java/dev/plump/emulator/VirtualSdPortableBackupTest.java` | No-publish wrong-ROM/interrupt scratch cleanup; after-publication uncertainty still preserved |

## Real Android CC0 fixture journey (genuine melonDS, not simulated gameplay)

Device: **iQOO I2202**, stock **Android 14 / API 34**. The final exact installed `dev.plump.emulator.e4clean` ARM64 APK SHA-256 was **`bafa83234515b1a2f6a747b1d3f826829c2f403eed60660b1b45b0600e332061`**, and embedded pinned E3F native melonDS core SHA-256 **`abedb9ee7c1fcdc91a6b4451d3fba7fc9679f922e8b665c745e07a589eab27ad`**. The first failure was captured under the same new disposable UID and archived before a verified **in-place test-package APK update without data clearing**. No old E3/E4 test package was reinstalled.

| Step | On-device verified result |
|---|---|
| Initial Alpha and real saves | Genuine CC0 DS frames/PCM, real DLDI write/flush/close. Canonical seq2/counter1, seq3/counter2 |
| First export and fail-closed reproduction | Canonical **seq4/counter3**, image SHA `8c7c89f56dc42353b9530548e4afa913365a4a04c9cc0acb01178ce3554d7438`; SAF provider reread verified versioned ZIP; first close with 0 guest calls/518 housekeeping sectors **rejected** because raw image differed. Full private history saved |
| Explicit cold recovery | User chose **Open verified save**; exact canonical seq4/counter3 and same image SHA reopened. Real frames and audio resumed; old failed working state did not advance HEAD |
| Second export | Genuine game writes committed canonical **seq5/counter4**, image SHA `0748e266643b771bdfaa8e1d831b42090dfa2a92b04c04ea7291abaccfa936e9`. User-selected local Android Downloads SAF export reopened and verified successfully |
| **Corrected post-picker no-change Close** | Real receipt: **0 guest DLDI calls, 518 housekeeping sectors, dirty=1, flush/close success, all errors zero**. Full-image validation found only allowed injected-ROM FAT times; normalized **only working copy**; **`UNCHANGED_VERIFIED seq=5 counter=4 injectedRomTimeNormalized=true`**, followed by **`SAVE_AND_CLOSE success=true`**. Returned to launcher; **no generation 6 published by this close**. Post-close working directory empty |
| Actual cold readback | Same immutable **seq5/counter4**, HEAD.1 generation `4913c1e0-91ea-44cf-9199-267e83d3db04`, same `0748e266...936e9` image SHA; 180 actual DS frames and PCM again |
| Separate real new-write session | 14 genuine DLDI write calls/532 sectors; **`COMMITTED seq=6 counter=5`**, image SHA `61e8a5b99bb1635e94e46180c48b8363d70fb7ac4ba957c71cf0cd91ccec5249`; cold reopened independently. HEAD.0 generation `76298827-cdb5-486c-a0f3-a4984c6cfa0a` |
| Safe deliberately rejected close | **E4E test-only** button armed a fault in a Java copy of the real close receipt (`writeFailures=1`). Native save image was **not** modified by the injection. `NOT_COMMITTED`, `SAVE_AND_CLOSE success=false`, `RECOVERY_REQUIRED`; previously verified canonical seq6/guest counter5 unchanged, no false new HEAD. No intentionally induced ENOSPC or device crash |

The exact **two** local SAF export ZIPs were provider-readback-verified, independently pulled, and their complete 128 MiB payloads rehashed on the host:

| Backup ID | Portable ZIP SHA-256 | Full native-SD image SHA-256 |
|---|---|---|
| `3ccd69a7-88b1-47bb-a9f8-ce7ee180818e` | `a8057ab447ebeb7de5923ab10000ddc7f3fbfad2a2dd4e0b03be6d82d28c0574` | `8c7c89f56dc42353b9530548e4afa913365a4a04c9cc0acb01178ce3554d7438` |
| `ab5083b4-7d98-4bed-bffa-96703475d2c7` | `0dc1da1dcfb44c6293da5b609969e34dcb76353d875b9d01fddbb5c0b41bab9d` | `0748e266643b771bdfaa8e1d831b42090dfa2a92b04c04ea7291abaccfa936e9` |

Independently read back the **complete** private tar archive (64 safe relative entries), both final rotating HEADs, three full 128 MiB committed generation images (seq4/5/6) with SHA-256, and **116 app-private device events**. No false COMMITTED event followed the clean no-change close or the rejected receipt.

## Regression gates

New focused host tests covered genuine E4D receipt reproduction, real core housekeeping, complete unchanged session retirement, unrelated-byte FAT/payload corruption, actual new writes, native failures, idempotent close/switch, SAF cancellation/permission error, and provably unpublished failed-import scratch cleanup. The prior E4C storage/backup tests and E4D portable flows remain in the matrix.

The existing native-host genuine melonDS DLDI writer suite `scripts/test-p4-e1b-real-dldi-writer.sh` passed real write/reopen/cold progression, independent ROM and readonly checks. The separate `scripts/test-p4-e3a-e2-native-failures.sh` suite passed rejected native DLDI write, stream flush and file close faults while keeping the original canonical image intact. These are **genuine Linux host-native tests**, not device ENOSPC or power-loss simulations.

The **final full ten-flavor** offline Gradle run:

```sh
./gradlew --offline --no-daemon \
  :app:testProductionDebugUnitTest :app:testE3testDebugUnitTest \
  :app:testE3interruptDebugUnitTest :app:testE3closeDebugUnitTest \
  :app:testE4sliceDebugUnitTest :app:testE4journeyDebugUnitTest \
  :app:testE4historyDebugUnitTest :app:testE4exportDebugUnitTest \
  :app:testE4recoverDebugUnitTest :app:testE4cleanDebugUnitTest \
  :app:assembleProductionDebug :app:assembleE4cleanDebug \
  :app:lintProductionDebug :app:lintE3testDebug \
  :app:lintE3interruptDebug :app:lintE3closeDebug \
  :app:lintE4sliceDebug :app:lintE4journeyDebug \
  :app:lintE4historyDebug :app:lintE4exportDebug \
  :app:lintE4recoverDebug :app:lintE4cleanDebug
```

**BUILD SUCCESSFUL in 2m 20s**; **366 Gradle tasks** (138 executed, 228 up-to-date). Independently summed XML from every flavor: **production 212, E3test 212, E3interrupt 215, E3close 212, E4slice 212, E4journey 212, E4history 212, E4export 212, E4recover 212 and E4clean 212 = 2,123/2,123 JVM tests**, zero failures/errors/skips. E4clean's five new injected-ROM FAT tests, five native receipt tests, 32 generation-store tests, 11 portable tests, 26 session-owner tests and four status tests all passed. The production and E4E APKs both assembled; lint **zero errors across all ten variants**, warnings 22, 31, 31, 32, 23, 23, 23, 23, 23, 23 respectively. Full ignored receipts are `app/build/p4-e4e/full-ten-variant-regressions.log`, JUnit XML and lint reports. No test was weakened or skipped to achieve this result.

## Mandatory phone cleanup and private evidence

The complete archive is private and excluded from Git. Preserves the exact final installed APK, complete final app-private tree, entire first fail-closed working-image archive before upgrade, app-private event journal, both full portable ZIPs, `host-archive-digests.sha256` and detailed `CLEANUP_RECEIPT.md`. All SHA-256 checks passed **before and after uninstall**; no historical E4D package or archive was touched.

| `/data` available | Measured (KiB) |
|---|---:|
| Before E4E installation | 18,110,160 |
| Immediately before uninstall | 16,699,688 |
| Immediately after uninstall | 18,154,124 |
| After removing **only the two exact self-created, fully archived test SAF ZIPs** | **18,154,716** |

The disposable `dev.plump.emulator.e4clean` APK uninstall returned **Success**. Final `adb shell pm list packages dev.plump.emulator` showed **only production `dev.plump.emulator`**; no E4E icon/history or unarchived public E4E document remained. No production/private user data, old test histories or unrelated Downloads documents were accessed, cleared, imported or deleted. The owner-authorized 2 GiB preservation floor plus 768 MiB headroom was maintained and image counts stayed bounded.

## Remaining limitations and recommended next gate

- The injected-ROM timestamp correction is verified **only for the pinned CC0 DS fixture and frozen melonDS core**, not arbitrary homebrew or commercial DS games, DSi or other console families. Normal gameplay may legitimately change other metadata; those differences **fail closed**, not silently cleaned or adopted.
- Unresolved close, unexpected writes, uncertain sync and inherited quarantines remain recovery blockers. The intentionally rejected close was an injected **Java copy of the receipt**, not a destructive Android write/flush failure. Device full-storage, power-loss and arbitrary SAF provider durability remain untested.
- Native core still performs frontend homebrew ROM insertion into the FAT image at boot; the preferred long-term alternative is an upstream-safe option to **avoid this internal write in the first place**. The exact injected metadata model must be re-evaluated whenever the pinned core changes.
- Automatic generation pruning stays disabled: dependency closure across canonical/branch HEADs, ancestors, pending transactions, active leases, quarantine evidence and external backups remains unproven. No production writable-SD activation or public APK release.

**Recommended one next gate:** production-integration readiness review of **DS native-SD image ownership and the upstream injected-ROM write behavior**, with an upstream-reuse-first strategy to avoid incidental FAT changes, broader licensed homebrew compatibility and controlled lifecycle/failure proofs, before the mastermind considers any production activation. **Stop at E4E for mastermind acceptance.**
