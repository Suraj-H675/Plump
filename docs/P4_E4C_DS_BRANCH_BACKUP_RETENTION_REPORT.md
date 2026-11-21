# P4-E4C — Branch-aware DS virtual SD, backup-first restore and retention safety

**Execution:** 2026-11-21 (Asia/Kolkata). **Status:** engineering complete within the bounded CC0 experimental scope; awaiting mastermind acceptance. **Accepted base:** `1f92a576b8c76996db0041702da10c2c313f3081`. This report does **not** authorize production writable DLDI, automatic save deletion, a public APK or GitHub push.

## Source authority and starting state

Inspected the live private authoritative source pack (read-first, decision register, architecture, save-integrity standard, engineering standard, acceptance matrix and phase gates), not just uploaded historical snapshots. Its critical distinction: the authoritative **native game save** is not an emulator machine checkpoint or resume pointer. No restoration may silently roll canonical native storage backward, and a failed/incompatible/uncertain transaction is not a successful save.

Verified the canonical repository on `main` at the accepted E4B commit, remote, one worktree and initially clean engineering paths. The owner's unrelated modified `docs/P3_TECHNICAL_REPORT.md` and untracked `docs/P4_ENGINEERING_PLAN.md` were not edited, staged or committed. Private project sources and phone archives remain Git-ignored; older E4A/B test histories remain preserved and were not reinstalled.

## What changed, file by file

| File | Exact engineering change |
|---|---|
| `app/src/main/java/dev/plump/emulator/VirtualSdBackupStore.java` | New host-testable offline export/verify/restore adapter with version 1 complete manifest, source/head/parent provenance, exact ROM/core/ABI/branch identity, image geometry and SHA-256, checksum on the manifest, forced payload/metadata, atomic directory publication and independent complete-backup verification; restore uses a **new UUID branch only**, stages and publishes through the accepted `VirtualSdGenerationStore.initializeTransaction`, and independently validates the resulting HEAD and image |
| `app/src/main/java/dev/plump/emulator/VirtualSdRetentionPlanner.java` | Read-only ancestry/HEAD/working/quarantine/pending/lease/export-dependency inspection. Reports unknown and active dependencies; provides **no physical deletion method and never authorizes pruning** |
| `app/src/main/java/dev/plump/emulator/VirtualSdGenerationStore.java` | Two narrow read-only backup authority guards: exact game/core/branch identity and **new, nonexistent** restore destination. The accepted native commit/HEAD/close-receipt protocol is unchanged |
| `app/src/main/java/dev/plump/emulator/E4SdBridge.java` | Isolated per-ROM `canonical` and `branches/branch-<UUID>` save ownership; explicit canonical fork, local versioned export, verified restore into a separate branch, branch and backup enumeration, other-ROM incompatibility test, dry-run retention; identical frozen 128 MiB FAT16 validator, descriptor allocation checks and safety floor. Explicit new E4C package gate and **16 image cap** for E4C only, including backups and stages |
| `app/src/main/java/dev/plump/emulator/DsActivity.java` | E4C-only, small functional “History & backups” menu layered over the existing real DS portrait dual-screen gameplay; fork/export/restore/open branch/return canonical/compatibility check/retention inspect. Expensive operations execute through the existing session owner stop/close/switch gate and background storage worker. Explicit confirmation before a backup becomes a new branch. Player status identifies the selected canonical or forked native authority |
| `app/src/main/java/dev/plump/emulator/E4JourneyEvidence.java` | Reused bounded, non-authoritative app-private event journal under the new isolated E4C UID |
| `app/build.gradle`, `app/src/e4history/AndroidManifest.xml` | New explicitly allowlisted disposable `dev.plump.emulator.e4history` flavor and launcher, pinned E3F ELF, CC0 Alpha/Beta assets, unchanged ordinary production package and production C++ DLDI disablement |
| `app/src/test/java/dev/plump/emulator/VirtualSdBackupStoreTest.java` | Nine adversarial tests for generation provenance, independent forks, full versioned export/verify, wrong-ROM identity, corruption/truncation/symlink, unsafe existing branch restore, interrupted backup and restore, unknown HEAD authority, strict reconciliation, writer contention and identity relabeling |
| `app/src/test/java/dev/plump/emulator/VirtualSdRetentionPlannerTest.java` | Three adversarial read-only dependency and active-writer retention tests; no deletion |
| `app/src/test/java/dev/plump/emulator/E4SdImageBudgetTest.java` | Exact E4C/test/production package gates and bounded image-count admission assertions |

The new export is **app-private local storage**, not yet SAF-based user-chosen folder export or a cross-device backup UX. It is independently accessible to Plump's own restore path, offline and versioned; a full private app archive can additionally preserve it outside the device during authorized testing. The next integration gate must add approved user-visible local export/migration semantics before this can be relied on as long-term off-device protection.

## Exact storage authority and restore semantics

Each ROM has its own `rom-<SHA-256>` root. `canonical/` owns its authoritative native image generations. A separate `branches/branch-<UUID>/` stores each historical native-SD fork; the first fork generation references the **verified source branch/generation**, subsequent commits reference a parent within that branch. The game uses exactly its chosen branch's working image; no symlink to canonical or shared native writable file is introduced. A native game file, not a serialized emulator-state blob, is copied and independently FAT/hash-validated.

The backup v1 `backup.vsdb` records: format/version/status, backup ID/time, console, ROM SHA-256, core ID/Git revision/frontend Git revision/binary SHA-256/ABI/API, source branch ID, sequence, generation ID, exact manifest SHA and HEAD SHA, parent branch/generation ID, checkpoint reference, fixed relative image path, byte count and SHA-256, plus a checksum of the complete manifest. Any unknown format, wrong game/core, non-new restore namespace, incomplete file, hash mismatch, link or unexpected extra object is refused. Files are first staged under a unique hidden path, forced and checked; a complete backup becomes visible only by an atomic folder rename and a successful independent re-read. Interrupted backup stages remain untrusted evidence and **never count as successful exports**.

Restore does not rename a backup image over an existing generation, replace `canonical/HEAD`, reuse an old branch ID, or modify the backed-up source. It verifies the entire source, obtains a fresh new UUID namespace, calls the existing transaction protocol with the backed-up source parent references, and returns success only after `COMMITTED`, resolved cleanup, a validated cold HEAD and identical image hash. A failed/indeterminate restore does not report success, does not grant other games access, and must be reconciled in its isolated destination before reuse. Emulator state loading is not performed, and old machine states never advance native save authority.

## Genuine Android device evidence (not simulated game writes)

The iQOO I2202 (Android 14, API 34) was initially running **only** production Plump. Installed solely the verified new `dev.plump.emulator.e4history` test APK, then launched the embedded licensed CC0 Alpha DS homebrew. Genuine E3F pinned melonDS emulation posted real frames, displayed the guest's successful DLDI read/write/reopen report, and delivered stereo PCM buffers. Status and storage receipts were independently inspected through the **new app's private** evidence journal and immutable files. The app was eventually force-stopped for a verified archive and uninstalled; existing experimental histories were not restored or examined on the phone.

| Event | On-device verified facts |
|---|---|
| Canonical Alpha | Native DLDI save/close committed **seq 2, in-game counter 1**, then after explicit fork transaction **seq 3, counter 2**, SHA `730186d2d2ff9df5208e780b62c345bba6dd1a499bd0cd2a597d8e89f5e8f271` |
| Fork | Created UUID branch `840d178d-9246-4aba-8816-83ab2e9f1a00` from exact canonical generation `70e378f2-0902-4953-94f9-2ebd05ab7d86`. Restored its native counter **2** and exact image SHA; genuine gameplay continued |
| Branch writes | Guest DLDI writes/close advanced original branch **seq 2/counter 3**, then **seq 3/counter 4**. Backup source image SHA `2a57538009e099708680fdbb52d5698b915c79a0aab457a0ca2dafb4c4da8590` |
| Backup | **`BACKUP_VERIFIED`** ID `183825b5-2ae4-46cd-bf7d-70c507f0bf1b`, versioned complete manifest, original branch ID, source seq 3/source generation `35ead10b-71fd-4822-a54f-5a4c6d8ad6c0`, full 128 MiB payload SHA independently matched on device |
| Incompatible backup | Attempt to validate the exact Alpha backup under the other pinned CC0 **Beta** ROM identity produced `INCOMPATIBLE_RESTORE_REJECTED`, **no destination created** and no storage image count increase |
| Explicit restore | After an affirmative “Restore separately” confirmation, original branch first committed **seq 4/counter 5**. Backup restored to independent UUID branch `d3911985-a200-4815-9fc8-4709a44b2aea` **seq 1/counter 4**, exact backup image SHA and source-parent reference. Real DS frames resumed |
| Restored branch writes | Genuine guest DLDI write/close advanced restored branch **seq 2/counter 5**, then **seq 3/counter 6**. Original source branch retained its own seq 4/counter 5 and did not inherit these newer writes |
| Canonical return | Successfully returned from the restored branch; canonical cold reopened **seq 3/counter 2** with unchanged SHA, proving neither branch overwrote canonical progress |
| Final Save & Close | Canonical independently committed **seq 4/counter 3**, 14 native DLDI write calls/532 sectors, SHA `4725a597778fe919199f330b9fb28eae26e790929018573e7191b9c77b765b01`; `SAVE_AND_CLOSE success=true`, launcher appeared |
| On-device retention dry-run | With an active native writer, **3 branch scopes, 9 image generations, 8 parsed parent dependencies, 2 unknown/preservation dependencies, busy=true, deletions=0** |

The final device's immutable image HEAD records and SHA-256 digests were independently read under `run-as`, **then recomputed again from the full private archive**:

| Scope | Final HEAD | Independent full image SHA-256 |
|---|---:|---|
| Canonical Alpha | seq 4, counter 3 | `4725a597778fe919199f330b9fb28eae26e790929018573e7191b9c77b765b01` |
| Original fork | seq 4, counter 5 | `63b68ede5ce75aa8130bf88239c33ae671a55c6d33a3a124236ee38d35158868` |
| Restored fork | seq 3, counter 6 | `95c202dbeeb7b6b4f8c8bc23354335cb7bd99586634826b53a5c088b1f1b9bf7` |
| Local versioned backup | source seq 3, counter 4 | `2a57538009e099708680fdbb52d5698b915c79a0aab457a0ca2dafb4c4da8590` |

No arbitrary commercial ROM, DSi firmware, real user save, production Plump data, root access, actual kernel ENOSPC, power interruption or emulator-core revision change was used.

## Host/JVM/build/lint/native verification

The final affected seven-flavor offline Gradle run included all JVM tests plus production/E4C APK assemblies and lint for every flavor:

```sh
./gradlew --offline --no-daemon \
  :app:testProductionDebugUnitTest :app:testE3testDebugUnitTest \
  :app:testE3interruptDebugUnitTest :app:testE3closeDebugUnitTest \
  :app:testE4sliceDebugUnitTest :app:testE4journeyDebugUnitTest \
  :app:testE4historyDebugUnitTest :app:assembleProductionDebug \
  :app:assembleE4historyDebug :app:lintProductionDebug \
  :app:lintE3testDebug :app:lintE3interruptDebug \
  :app:lintE3closeDebug :app:lintE4sliceDebug \
  :app:lintE4journeyDebug :app:lintE4historyDebug
```

**BUILD SUCCESSFUL in 1m 28s**, 270 tasks (95 executed, 175 up-to-date). Independently summed XML: **production 186, E3test 186, E3interrupt 189, E3close 186, E4slice 186, E4journey 186, E4history 186 = 1,305/1,305** JVM tests, zero failures, errors or skips. E4history includes 9 new backup/restore tests, 3 new retention tests and the 29 legacy virtual-SD store tests. Lint: **0 errors** for all seven variants; warning counts 21, 30, 30, 31, 22, 22, 22. Ignored receipts: `app/build/p4-e4c/final-regression.log` and JUnit/lint XML.

The genuine pinned **Linux melonDS DLDI writer** matrix passed real Alpha/Beta, multiple native cold runs, branch separation, corrupt record rejection and read-only denial using the existing verified host-core SHA pin; ignored log `app/build/p4-e4c/host-genuine-dldi-writer.log`. The separate genuine native failure matrix passed injected **write**, **stream flush** and **file close** failures, with old canonical seq1 and original SHA preserved; ignored log `app/build/p4-e4c/host-native-write-flush-close-failures.log`. These are host-native failure tests, **not Android ENOSPC/power-loss device tests**.

One initial host test discovered a mistaken manifest checksum that included the checksum field's prefix; all exports were rejected, **not falsely published**. A corrected encoder, strict tests and lint subsequently passed. An initial retention-fixture test also placed a synthetic source file inside the inspected root, intentionally counted as unknown; it was relocated outside the inspected root. No tests were skipped, weakened or silently deleted.

## Mandatory disposable Android test cleanup

| Metric | Measured |
|---|---:|
| Initial available `/data` before installing E4C | 18,132,164 KiB |
| Before uninstall | 16,414,052 KiB |
| After successful uninstall | 18,130,332 KiB |
| **Reclaimed by uninstall** | **1,716,280 KiB (~1.64 GiB)** |

The exact installed E4C APK SHA-256 was `de7ebebba40d83f27bd6acce3aab8af1511989e501bf52304dd7d7e61f0ee2e4`, independently matched to the built artifact; its embedded pinned melonDS arm64 core SHA-256 was `abedb9ee7c1fcdc91a6b4451d3fba7fc9679f922e8b665c745e07a589eab27ad`. Before uninstalling, copied the actual installed APK and **complete E4C app-private data** into a private, Git-ignored E4C cleanup archive. The compressed tar passed gzip integrity and an 88-member safe-path/link audit. Three final generation HEAD records, four 128 MiB image hashes, the v1 backup manifest and 92 logged device events all passed independent archived readback. Four file SHA-256 entries were verified both **before and after** deleting only `dev.plump.emulator.e4history`.

Final `adb shell pm list packages dev.plump.emulator` returned **only** `package:dev.plump.emulator`. The earlier E4A/B archive digests were reverified unchanged. The full receipt is retained privately. These private archives remain outside Git and must not be restored or deleted without authorization.

## Retention no-go, production readiness and next single gate

**Retention decision: dry-run only.** A complete backup and a visible ancestor graph do not suffice to delete older native images: both rotating HEAD slots, older rollback generations, cross-branch parent references, source export dependencies, pending publication candidates, active writer leases and unresolved quarantines must be preserved. The planner currently errs on preserving too much, has no deletion API and is not an approved garbage collector. At the 16-image cap, E4C refuses further allocations rather than silently discarding history. The owner's **2 GiB preservation floor + 768 MiB test headroom** remains enforced.

**Not yet production-ready:** app-private E4C snapshots are not yet a robust SAF-selected external export or independently tested cross-install restore; the retention planner is intentionally no-op for deletes; restore uses an explicit new native branch and does not handle arbitrary legacy emulator machine-state semantics; branch choice UX is provisional and test-only; real device power-loss/full-storage/corrupt-backup paths beyond the wrong-ROM rejection were not stress-tested. Broader DS game compatibility, DSi/3DS and approved final OpenPencil UI are outside E4C. Production writable DLDI is **not** activated.

**Recommended single next gate for mastermind consideration:** complete a **user-controlled, offline export/import and backup verification UX** (SAF-selected local destination, safe import staging with explicit ownership and conflict handling), then prove a dependency-complete retention eligibility model on owned test histories before any automatic prune or production writable-SD activation. Stop at E4C pending mastermind acceptance.
