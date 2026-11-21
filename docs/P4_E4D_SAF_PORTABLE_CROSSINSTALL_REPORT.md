# P4-E4D — Offline SAF export, cross-install native-SD import and recovery

**Execution:** 2026-11-21 (Asia/Kolkata). **Mastermind status:** submitted for review, not yet accepted. **Accepted base:** `9d7999e5bc4f4a45254432637b153cbd78e44880`. **Scope:** two newly isolated, disposable CC0 DS test UIDs. Neither production writable DLDI nor automatic retention/deletion was enabled. No GitHub push or APK distribution.

## Authority, design and Git boundary

Read the local project instructions, especially read-first, decisions, architecture, save integrity, engineering, P4 acceptance and phase gates, and reviewed E4C `VirtualSdBackupStore`, `VirtualSdGenerationStore`, `E4SdBridge`, `EmulatorSessionOwner`, `DsActivity` and device report. Before edits, verified the canonical checkout on `main`, accepted E4C HEAD, origin, a single worktree, and two unrelated owner changes. Left the existing modified `docs/P3_TECHNICAL_REPORT.md` and untracked `docs/P4_ENGINEERING_PLAN.md` untouched/unstaged. Private sources and evidence remain ignored, and existing E4A/B/C archives were neither restored nor removed.

**Native-SD game state remains the only native save authority**; emulation machine states and session receipts are not backup content. The existing E4C v1 `backup.vsdb` manifest and full virtual-SD image remain unchanged. `VirtualSdPortableBackup` is *only a transport envelope* around these two files; imported authority still passes `VirtualSdBackupStore` verification and the preexisting immutable-generation protocol's independent HEAD publication/readback.

| Changed path | Exact E4D behavior |
|---|---|
| `app/src/main/java/dev/plump/emulator/VirtualSdPortableBackup.java` | Streaming, bounded standard ZIP envelope; exactly `backup.vsdb` and `melonDS DS/dldi_sd_card.bin`; strict central-directory entry count and names, duplicate/path/size/CRC rejection. Streams provider content to private scratch, checks complete manifest and image via E4C validator, stages under UUID, then atomically publishes *only new private backup*; supports independent provider readback and uncertain-write results |
| `app/src/main/java/dev/plump/emulator/VirtualSdBackupStore.java` | Shares its authoritative manifest parser, identity/checksum verification and staged-directory validation with the portable adapter. Independently re-reads a potentially valid backup after a failed final publication rather than claiming success or deleting it |
| `app/src/main/java/dev/plump/emulator/E4SdBridge.java` | E4D-gated Android `ContentResolver` streaming to/from **user-selected SAF content URIs**, E4C local staging and strict restore into a new UUID branch; provider readback SHA receipt and sufficient free-space admission |
| `app/src/main/java/dev/plump/emulator/DsActivity.java` | Disposable E4D-only Games → History & backups → export via `ACTION_CREATE_DOCUMENT`; Games → Import Alpha/Beta via `ACTION_OPEN_DOCUMENT`; accurate cancellation, unreadable-provider and provider-uncertainty messages; recovery UID starts with **no automatically created canonical image**. Ordinary DS portrait screens, audio and controls retained |
| `app/src/main/java/dev/plump/emulator/E4JourneyEvidence.java` | Separate bounded, non-authoritative app-private E4D evidence journal, strictly gated to new disposable UIDs |
| `app/build.gradle`; `app/src/e4export/AndroidManifest.xml`; `app/src/e4recover/AndroidManifest.xml` | New `dev.plump.emulator.e4export` and `dev.plump.emulator.e4recover` packages, exact allowlist, pinned existing native core and CC0 fixtures, independent UIDs, no production enabling |
| `app/src/test/java/dev/plump/emulator/VirtualSdPortableBackupTest.java`; `app/src/test/java/dev/plump/emulator/E4SdImageBudgetTest.java` | Ten streamed portable/identity/integrity/uncertainty/fault tests and exact E4D package exclusions |

**SAF correctness boundary:** no broad storage or INTERNET permission was added. Android's standard picker grants access only to the selected document for the operation. Export uses the actual `ACTION_CREATE_DOCUMENT` provider stream, closes it, **reopens the same provider URI**, imports and validates the entire ZIP/image in a private scratch area, and compares source identities and SHA. This establishes immediate provider readback, *not* provider-side durable directory sync or survival under sudden power loss; SAF providers need not support POSIX atomic rename or fsync. A write/close error followed by valid readback is reported as **readable but durability uncertain**, not as a confirmed backup. If readback is missing or mismatched, the UI says **NOT verified** and preserves the source. Provider refusal, cancellation and incomplete imports cannot replace existing canonical or branch storage.

## Portable format and exact cross-install source

The host-verifiable portable ZIP is **670,007 bytes** with exactly two paths:

1. `backup.vsdb` — 1,075-byte E4C format version 1 manifest, `status=complete`, the original source ROM, full pinned core/Git/frontend/ABI identity, source generation HEAD/manifest checksums, exact parent references, sector-aligned length and SHA-256 plus the record checksum.
2. `melonDS DS/dldi_sd_card.bin` — compressed in ZIP but fully decompressed to the **134,217,728-byte** native-SD image; CRC, FAT16 structure, declared size and SHA-256 verified.

Exact archived portable ZIP SHA-256:

`f4831ef4bc50a5d02fdba54902d0d0ed2cbcba4d3e29e4e0637f885341ae52ce`

Exact full native image SHA-256:

`ae01cc2a06426f6ec70e8fc538d89c56788ba97a617f8efb71937ef92e7166cb`

Key manifest values independently read from the downloaded ZIP:

| Key | Original exported value |
|---|---|
| `format` / `version` | `PLUMP_DS_VIRTUAL_SD_BACKUP` / `1` |
| `backup_id` | `15f7d8b1-3334-4362-896e-66ebf481fc67` |
| `rom_sha256` | `1dbbf7e6dea0068a4495b5d3fff5d20f61b099ba48bf9fc0dc0512b136c40588` (licensed CC0 Alpha) |
| `core_binary_sha256` | `abedb9ee7c1fcdc91a6b4451d3fba7fc9679f922e8b665c745e07a589eab27ad` |
| `source_branch_id` / `source_sequence` | `canonical` / `3` |
| `source_generation_id` | `13c07444-d9cd-4317-8251-f4d87398e089` |
| `source_manifest_sha256` | `9cee5e542dc4774741482fb9cd013229222dbeb5b0b5fb8fb356b4e4acaed005` |
| `source_head_sha256` | `ee6d10ab11e710976ed90325eba9f226dccc0dc561d874ed0f43abff31e1d5ec` |
| `parent_branch_id` / `parent_generation_id` | `canonical` / `48a2f1be-75d3-4e97-9725-b40ecec343a9` |
| `image_bytes` | `134217728` |
| `record_sha256` | `a40fc10ad4e6e15b73af9fd59f5f5e9c8092d3630928ac5f6ae8b77e23ebc5b7` |

Remaining manifest fields contain the exact DS console mode, core identifier/revisions, ABI/API, checkpoint reference and fixed image path as defined by E4C. The manifest is **not** silently re-signed to match a different game or core.

## Genuine Android / CC0 cross-install result

Device: **iQOO I2202**, stock **Android 14 / API 34**; neither root nor device modification. E4D begins and ends with **only** `dev.plump.emulator` installed. The old E4A/B/C archived histories were not installed or imported.

| Journey step | Actual independent evidence |
|---|---|
| New exporter installed | `dev.plump.emulator.e4export`, independently retrieved **exact installed APK** SHA-256 `10e0443cdd9ef48ff7aa3849999d45b64612ff585e2dfdf8e90950b14a386788`. Native `libmelondsds_libretro.so` matched the pinned SHA above |
| Real source save | Genuine CC0 Alpha DLDI gameplay, audio PCM and 180 posted frames; native close/commit **canonical seq 3, in-game counter 2**, image SHA `ae01...7166cb` |
| User-controlled SAF export | Android **Downloads** `ACTION_CREATE_DOCUMENT` picker created one uniquely named E4D ZIP; `SAF_EXPORT_PROVIDER_READBACK status=VERIFIED_AFTER_CLEAN_WRITE` reported ZIP length 670,007 bytes and the exact SHA above. Independently pulled the exact public test document to ignored host evidence and verified both ZIP SHA, full 128 MiB image SHA and versioned manifest |
| Source uninstallation | Stopped and archived the **actual installed** exporter APK and **complete exporter-private data tree**, gzip-validated and independently rehashed the canonical and backup full 128 MiB images and HEAD. `adb uninstall dev.plump.emulator.e4export` succeeded; only production remained installed. External SAF ZIP survived with the same hash |
| New recovery UID | Installed distinct `dev.plump.emulator.e4recover`; exact installed APK SHA-256 `7a341e0b18640eb39c23bf832e1e23d5c929bfc65e49c8887b65151a5120bd74`. Confirmed **zero virtual-SD images before import** |
| User-controlled SAF import | Opened **exact original Downloads ZIP through Android `ACTION_OPEN_DOCUMENT`**. `SAF_IMPORT_VERIFIED` matched the original provider ZIP SHA and native image SHA. A new private E4C backup was verified; its manifest was byte-identical to the export |
| New branch authority | `RESTORE_VERIFIED` created **`beb08f5e-55e3-4e2f-93a2-220f93b996fe`**; generation 1 had source parent branch `canonical` / source generation `13c07444...`, full original image SHA. The fresh recovery UID had **no canonical directory** |
| Real resumed native save | Genuine pinned melonDS loaded the imported CC0 homebrew and cold-reopened the in-game FAT16 record **counter 2**, posted 180 real frames, produced stereo PCM buffers and displayed the valid DLDI guest report |
| Independent continued saving | Real DLDI writes/close advanced **only the imported branch** to **seq 2 / counter 3**, 14 DLDI write calls / 532 sectors. `SAVE_AND_CLOSE success=true`; independent on-device HEAD and image verification SHA `259095e6e92dfb3b8245fd14046ceaf0241801f218fd36e9195ce704e3337b00` |
| Wrong-game provider import | Selected the same Alpha ZIP but requested **Beta**: `SAF_IMPORT_REJECTED game=Beta reason=IOException`. No Beta canonical tree created, recovered Alpha HEAD seq 2 unchanged |
| Real picker cancellation | Canceled `ACTION_OPEN_DOCUMENT`; UI explicitly said no backup/restore was claimed, prior image count and validated Alpha HEAD unchanged |

**Known device failure (preserved, not hidden):** Immediately after returning from the source's successful SAF export picker, an additional explicit source “Close” attempt produced `NOT_COMMITTED` and `SAVE_AND_CLOSE success=false`, then `RECOVERY_REQUIRED`. The verified source canonical HEAD remained seq 3 / counter 2 and the external ZIP was unaffected. E4's strict native close/guest-record rule requires actual advancing DLDI writes; the precise post-picker no-change lifecycle cause was **not** independently isolated. Do not count that Close action as a confirmed save or assume the failed working session is a committed generation. The complete source private data, including unresolved evidence, were archived before disposable uninstall. The **fresh recovery installation's** own Save & Close after real guest writes succeeded. A separately approved next gate must reproduce/resolve no-change session closure and SAF-return lifecycle semantics without weakening existing native save protection.

## Regression and simulated fault evidence

Nine-flavor full offline Gradle command:

```sh
./gradlew --offline --no-daemon \
  :app:testProductionDebugUnitTest :app:testE3testDebugUnitTest \
  :app:testE3interruptDebugUnitTest :app:testE3closeDebugUnitTest \
  :app:testE4sliceDebugUnitTest :app:testE4journeyDebugUnitTest \
  :app:testE4historyDebugUnitTest :app:testE4exportDebugUnitTest \
  :app:testE4recoverDebugUnitTest :app:assembleProductionDebug \
  :app:assembleE4exportDebug :app:assembleE4recoverDebug \
  :app:lintProductionDebug :app:lintE3testDebug \
  :app:lintE3interruptDebug :app:lintE3closeDebug \
  :app:lintE4sliceDebug :app:lintE4journeyDebug \
  :app:lintE4historyDebug :app:lintE4exportDebug \
  :app:lintE4recoverDebug
```

**BUILD SUCCESSFUL in 1m 47s**, **353 Gradle tasks**. Independently inspected unit XML across nine variants: **196 production, 196 E3test, 199 E3interrupt, 196 E3close, 196 E4slice, 196 E4journey, 196 E4history, 196 E4export, 196 E4recover = 1,767/1,767 tests**, zero failures, errors or skips. Lint **zero errors in all nine**; warnings 21, 30, 30, 31, 22, 22, 22, 22, 22 respectively. Ignored evidence: `app/build/p4-e4d/final-nine-variant-regression.log`, JUnit XML, lint reports.

The **10 new host JVM** portable tests include source removal/fresh namespace roundtrip, duplicate/extra/traversal ZIP entry rejection, wrong ROM and binary core IDs, corrupted/truncated input, cancellation/empty input, simulated permission revocation, provider write-close failure with independently readable data marked **uncertain**, failure before/after private import publication, and E4C post-rename export uncertainty. These are **host fault simulations**, not Android provider corruption/real ENOSPC or deliberate power loss. Inherit the 9 E4C backup and 3 retention tests unmodified.

Genuine pinned Linux melonDS host writer test `scripts/test-p4-e1b-real-dldi-writer.sh` passed native game write/cold run, distinct ROM, copy-branch, corrupt/readonly denial. The genuine E2 native failure matrix `scripts/test-p4-e3a-e2-native-failures.sh` passed all three reject/write/flush/close cases without rewriting the old canonical image. Ignored logs: `app/build/p4-e4d/genuine-native-dldi-writer.log` and `app/build/p4-e4d/genuine-native-failure-matrix.log`. No native/core source or binary pin was changed.

## Private archive, controlled cleanup and storage

The private cleanup archive is retained outside Git. Preserved: exact actual installed APKs for both UIDs, their **complete** compressed `run-as` app-private data (each 45 safe tar members), source and target bounded event journals, original portable ZIP, SHA-256 digest manifest and exact readback/cleanup receipts. **All three source full-image copies** (ZIP decompressed, canonical generation, private backup) agreed at `ae01...7166cb`; the target's imported backup and branch sequence-1 image agreed at the same SHA, and target branch sequence-2 SHA was independently `259095...7b00`. A host inspection verified the imported private backup manifest was **byte-for-byte identical** to the exported version and no target canonical data existed. The seven-item `full-e4d-evidence-digests.sha256` integrity list was verified **before and after** device cleanup.

| `/data` measurement | Available space (KiB) |
|---|---:|
| Before any E4D disposable app installation | 18,126,576 |
| Immediately before fresh recovery app uninstall | 17,460,160 |
| Immediately after recovery app uninstall | 18,126,492 |
| After removing the **exact self-created, independently archived** E4D Downloads ZIP | **18,127,048** |

Exporter app was removed **before** installing the recovery app. The recovery app was removed after archive readback, and only the single exact test-generated, SHA-matched public ZIP was removed. No other downloaded/user-created file, personal ROM/save, original app data or earlier private test archive was altered. Final `adb shell pm list packages dev.plump.emulator` returned **only** `package:dev.plump.emulator`. Uninstallation of both disposable test packages returned **Success**.

## Retention, limitations and recommendation

**Automatic pruning stays disabled** with zero deletion actions. The exact blocker remains proof of the **full dependency closure across alternating canonical/branch HEADs, all rollback ancestors, cross-install foreign source-generation references, active leases, pending transactions, quarantine evidence and externally retained backups**; validated portable ZIP integrity alone does not authorize deletion. The E4D test retains the E4C 16-image ceiling for local generations/backups, plus the existing 2 GiB free-space floor and 768 MiB test headroom admission policy; extra transport scratch is bounded.

**Not proven:** power-loss durability or atomic publication on arbitrary SAF providers, persistent cross-restart URI grant, arbitrary third-party provider correctness, destructive full-disk failures, commercial DS/DSi ROMs, bulk backup sets, production SAF UI acceptance, machine-state compatibility, or production writable DLDI. The actual test used the local Android Downloads provider, entirely offline. Importing a foreign but syntactically valid ZIP still requires exact game/core identity match; wrong or unsupported files are rejected. The source's post-picker Save & Close refusal is a concrete unresolved lifecycle blocker, albeit fail-closed.

**Single recommended next gate for mastermind:** investigate and correct the **no-new-native-write E4/SAF picker-return session-finalization lifecycle** with genuine DS tests, ensuring a legitimately unchanged session can be closed safely without inventing a new committed save, while preserving strict rejection of defective native close receipts. Only after this should production adoption, further SAF provider durability coverage or deletion-capable retention be considered. **Stop at E4D for mastermind verdict.**
