# P4-E4K — Storage ownership and capacity admission

## Current disposition (corrective continuation)

The initial E4K delivery at `19e89c3b81dcce7b4c99f7c6b226c6ea76a88324` was
rejected by the mastermind for an independently reproduced branch-lock ownership
defect and missing device acceptance. The original report below remains historical
evidence. See **Corrective continuation — ownership and deferred publication**
at the end for the subsequent correction, new proofs and residual boundaries.
The corrective result is a candidate for independent acceptance, not an accepted
milestone or production-wide storage claim.

## Disposition and scope (original delivery)

Accepted predecessor: `a9c33d13ef964a7493ec8bfe1ec63db3da91da94` (E4J). Candidate for mastermind acceptance within the coordinated experimental native-SD host scope and the Android observations below, not production-wide storage acceptance. No new authority, generation format, retention expiry, automatic pruning, or production writable-DLDI activation. No GitHub push. The unrelated owner edits to P3_TECHNICAL_REPORT.md and P4_ENGINEERING_PLAN.md are excluded. Direct implementation on main; main Codex account route checked, but no Codex/pstack workers used.

## Ownership contract

`StorageOwnership` uses a permanent zero-length E4K_STORAGE.lock inode in the canonical app files root. A JVM-local root guard prevents a second descriptor to that inode in the same process; `FileChannel.tryLock()` provides a nonblocking OS lease interoperable with POSIX record locks. Same-instance, same-thread lexical nesting is allowed. The lock file is never removed as stale. Cancellation is checked before acquisition and at entry, with existing transaction cancellation checkpoints preserved. Resource release is lexical; process death releases kernel locks. No timestamp-based ownership, lease stealing, persistent reservation ledger, or new recovery authority.

Order for new work is global lease then branch try-lock. Gameplay holds the existing branch lease, not the global lease. Existing branch finalization may try global ownership while holding its branch lease; both acquisitions must remain nonblocking, so neither waits for the other. A conflicting close fails closed rather than reporting a save; the previous HEAD and working evidence survive. Automatic retry of a blocked close is not proved. Synchronous provider I/O may hold the global lease for an extended time; provider timeouts/cancellable UI scheduling remain production work. Independent branch allocation is demonstrated, not concurrent native core emulation.

## Mutation audit and boundary

| Entry point | E4K disposition |
|---|---|
| E4SdBridge seed, allocation probe, initialize/provision/open | Global lease spans admission and mutation; E4H detached provisioning still verifies before publication. |
| VirtualSdGenerationStore initializeTransaction, openSession, commitTransaction, abort, retireVerifiedUnchanged, current/currentForWrite, reconcilePendingStrict | Optional ownership guard; even directory-creating reads require ownership. Existing branch lease, strict identity, pending/quarantine and HEAD semantics retained. |
| Prepared.finishAfterNativeClose and abortUnloaded | Global try-lease with existing branch ownership; no authority publication without verified native receipt and existing store checks. |
| E4SdBridge forkCanonical/export/restoreAsNewBranch; VirtualSdBackupStore export/restore | Global ownership around verification, namespace creation and copying. Independent backups remain independent. |
| VirtualSdPortableBackup receive/export; bridge SAF import/export | Global lease and combined prospective admission for scratch, backup, restored branch and provider output where applicable. Existing owned scratch cleanup only. No external-provider deletion. |
| SessionReceiptStore publish and lifecycle receipts | Coordinated with small prospective allowance; not native save authority. |
| CheckpointStore.create/pruneAutos, HistoricalBranchStore.create/quarantine, ActiveTimelineStore select/recover/recordDurableSave/markAmbiguous, GameSaveStore and NativeSavePromotionStore prepare/publish/retry/rollback | Separate legacy cartridge/checkpoint/timeline authority. E4K host callbacks for these stores disabled; ordinary E4K native path bypasses cartridge save loading/writing. Production and GBA MainActivity paths unchanged, not coordinated by E4K. Existing legacy auto-checkpoint behavior is not a new retention policy. Mapping these relationships is a blocker. |
| Native auxiliary system/core files, empty legacy directories, optional journey evidence and OS/cache/other app files | Not fully coordinated writers. Private files allocation accounted conservatively; unknown/auxiliary content blocks a reclamation conclusion. Other volumes/processes remain outside this cooperative quota. |

Existing runtime per-game retention planner runs under the lease; new complete cryptographic graph inventory is a host-only verifier of explicitly owned trees, not an Android retention UI or production migration tool. It enumerates every object, actual allocated blocks, HEAD and previous slots, all generation ancestry, branches, independent backups, supplied pins, working sessions, pending transactions, quarantine, provisioning and portable staging, legacy checkpoints and unknown objects. It holds the same global record lock and uses E4I strict branch-lock and cryptographic validation; snapshots before/after detect inventory changes. Live branch lease, unknown object, unresolved transaction, malformed manifest, unsupported checkpoint dependency, missing pin, and other unresolved relationships block the verified graph conclusion. External SAF inventory remains unresolved. Pins are explicit verifier inputs, not a persisted app pin registry. `deletion_allowed=false`, `migration_allowed=false` unconditionally.

## Capacity model

Experimental Android cap 2 GiB for allocated blocks under the canonical files root, retaining the prior ten-image guard. Host workload cap 640 MiB, with 64 MiB retained threshold before backups. Account all file and directory blocks (`st_blocks * 512`), not logical sparse sizes; shared/hardlinked blocks can be counted conservatively. Reject links/special objects in admission, negative probes/overflow and unbounded traversal (50,000 objects, depth 32). Both filesystem available and platform allocatable probes must satisfy the existing 2 GiB + 768 MiB preservation floor (2,952,790,016 bytes) plus prospective allocation. Bridge adds 4 MiB metadata allowance; lifecycle receipts have their own bounded allowance.

Admission spans allocation under one global lease, then subsequent operations rescan materialized allocation; simultaneous cooperative requests cannot independently spend the same budget. No quota or physical reservation is promised for unmaterialized candidates. Working files still require the full 128 MiB actual allocation. Sparse commit admits an additional full candidate; detached provisioning admits both 128 MiB images and two image slots. Portable import admits MAX_ZIP (132 MiB) + two images + metadata; export admits two MAX_ZIP + one image + metadata. Existing image count and physical free checks remain. External allocations, filesystem overhead and uncoordinated writers can still defeat estimates; existing I/O failure paths must preserve authority. No actual disk-exhaustion experiment.

## Actual host evidence

Fresh exclusively owned `app/build/p4-e4k` tree. Pinned host core SHA-256 `55035f7f0e471e6816264eac2481c493682da2812fa724623a3b0c8a77b3373d`. E4H seed/Alpha/Beta provisioning verified. Twelve actual Alpha guest saves (180 frames each), first native receipt 18 sectors/18 guest calls, subsequent 14/14. Same ROM basename `plump-local.nds` as provisioning, avoiding E4J host filename reinjection. Alpha canonical seq13 counter12 SHA-256 `ced55b1657e3651726dae091cdd3f3ecb2dce13b95759753c4e9b6083044cdec`; all historical bytes preserved; Beta baseline preserved. Fork and restore, portable file-stream export/readback and import/restore, duplicate backup UUID rejection. Final allocated bytes 271,179,776 / 671,088,640; before backups 2,244,608. These are fixture-specific sparse allocations, not guaranteed savings.

Independent inventory: 117 objects, 17 generations (13 Alpha canonical, three Alpha branches, one Beta canonical), six HEAD records, two independent backups, explicit Alpha seq3 historical pin. Inventory digest `7af607e1b448a4f62f2e7d8aa56c59d5504c5becabed84fcfdcd77ab4083050b`. No blockers in the clean owned host graph, external SAF unknown. Existing generations never pruned.

Actual separate-process tests: 16 MiB budget; first holder synced 10 MiB fallocated bytes, competing 10 MiB admission and Python audit refused busy. SIGKILL, same inode, abandoned allocation remained counted; 10 MiB request denied, 4 MiB admitted. Active Alpha branch rejected another Alpha writer while Beta working allocation succeeded under global ownership. Live branch inventory blocked; SIGKILL Alpha owner, cold recovery preserved HEAD and quarantined abandoned working. Separate actual native guest counter1 commit killed after first 4 KiB synced sparse candidate under global + branch ownership. Concurrent inventory rejected; no HEAD.0/pending publication; cold open preserved old HEAD, quarantined abandoned closed image and partial candidate. No pruning.

13 negative inventory tests: unknown root, unsupported checkpoint, detached provision, pending, working, quarantine, backup stage, portable stage, malformed generation, unmapped checkpoint reference, backup lineage conflict, symlink, missing explicit pin. First clone-test restoration assertion incorrectly compared timestamps after deliberately restoring record bytes; corrected to compare authenticated graph identities, then all 13 passed on fresh clone. Original failure log retained. Seven new JVM ownership tests include admission/lease, competing thread/instance, nesting/release on exception, overflow/floor/platform, cancellation, bad lock/link, and receipt contention. Final 14-flavor gate: 3,209 tests, zero failure/error/skip; production/E4J/E4K debug builds and lint successful. No check removed. Production original core SHA confirmed, E4K flag false outside its exact disposable flavor.

## Verification latency profile

| Phase, 12 saves | Min / median / max (ms) |
|---|---|
| Working open | 707 / 843.5 / 990 |
| Native execution | 416 / 454.5 / 524 |
| Commit | 1651 / 1799 / 1935 |

Optional thread-local instrumentation counts full-image verification and copy scan/force passes; not used as an authority cache. First save 5 open + 13 commit passes; later 6 open + 14 commit, 2.5 GiB logical bytes scanned per cycle. Open medians: immutable store SHA 192 ms (normally two passes), immutable copy readback 92.5 ms, working copy readback 116.5 ms, copy scan/force 139.5 ms, working store SHA 101.5 ms. Commit medians: immutable store SHA 708 ms (normally seven passes), working cancellable store SHA 317 ms (three), candidate store SHA 99 ms, working readback 97 ms, candidate readback 119.5 ms, working scan/force 132 ms. Scan/force includes copying and sync; host cache and allocation stat overhead affect timings. No performance improvement claim relative to E4J. Recommendation: first prove within-lease immutable identity reuse and stable inode/length/digest binding with adversarial replacement tests, then consider avoiding duplicate immutable verification; separately profile scan/write/force; keep independent post-publication and candidate checks until equivalent safety established. Do not trust metadata alone across lease boundaries or reuse a mutable working digest after guest writes.

## Android observations and limitations

One new allowlisted package `dev.plump.emulator.e4coord`, corrected build version 8, `0.2.3-p4br-ds-reload-e4k-coordinated`. Initial APK `10114a0f5ab72df4d2ab0f8a2438126abf4edf565db9e6897db466c813cb35ad` failed launch because Android's alternate app-data pathname was passed to the canonical-root guard for session receipts. Archived exact initial APK and independently verified private tree (one empty lock file, no save data), uninstalled, corrected E4K caller canonical path without relaxing guard. Final APK `990017998aa06f566b17bc5cb7a03fd6eacadca1ddb37d6f612c8adcd6381cc8` (identical final regression output). ARM64 core `9846373535250be9aed51256c90d8312bde597d872194d7340f7de148e0983cd`; same accepted seed and fixture hashes. Actual app-private F2FS allocation/admission: seven receipts, 126,976-byte sparse immutable image and 134,352,896-byte fully allocated working image. Input zero-frame provisioning succeeded; native load 359 ms. HEAD seq1 counter0 SHA `b774d82a83295b644872e989238d7143d21b2d2c824d4b6aee6af98a1ed9f1bf`, UUID `b1f3b0ad-ec81-40c0-8d89-4cf31f9a29da`. HEAD SHA `64811f5b5897a926c999dd4e8c56e56512cabe586b23fd5e10ca3d5f08a2ad80`. Actual force-stop and cold restart reported RECOVERY_REQUIRED. All six native-tree file hashes unchanged; global lock inode 1959097 unchanged. No HEAD.0, pending or guest save publication. Screen slept/locked; wake/dismiss did not expose activity, no credential or settings changes. No Android interactive close, recovery selection, real guest save, SAF or device cross-process contention claimed for E4K. Host tests provide those independent cooperative/concurrency and native-save proofs where applicable, not a substitute for on-device lifecycle acceptance.

Independent final device archive verified ten private file hashes, 30 tar members, three FAT images, seven admission records and seed-to-Input provisioning proof. Both exact installed APK versions and private trees preserved before their respective uninstalls. Final cleanup verified production-only package list, removed only self-created UI XML scratch. No public SAF document created. Archive: the private QA archive; includes host receipts, graph/inventory, fault and negative logs, final XML, production flag/core proof, host image trees and independent verification, exact APKs, private histories, and final checksum manifest. All previous histories retained. All mutations confined to this disposable package and fresh host trees.

## Retention policy alternatives (not selected or implemented)

1. No expiry; explicit manual export and later user-authorized deletion after independent verification. Best historical availability; admission stops when budget exhausted. Recommend retaining this non-deletion behavior until dependencies are completely mapped and owner chooses policy.
2. Bounded rolling unpinned generations, with current/previous per branch, user pins, independent backups and unresolved evidence protected. More predictable growth; old recovery points disappear. Requires explicit approval of count/age/byte semantics, safe ancestry retention, clear UI and verified deletion transaction; no default chosen.
3. Verified cold archival of old generations (local or selected SAF). Lower hot storage, slower restore and external-media/provider availability risks; archive validation and recoverability proof required, no new format or authority introduced here.

Next gate recommendation: complete the application-wide mutation/dependency map and production-safe integration (including legacy checkpoint mapping and persistent pins, cancellable provider operations, and retry/recovery UX for busy close); obtain explicit retention decision before designing any reclamation. Verify device interactive lifecycle and app-wide integration, with previous HEADs and independent backups protected. E4K does not authorize production writable DLDI or any automatic deletion.

## Changed source paths

- app/build.gradle; app/src/e4coord/AndroidManifest.xml
- app/src/main/java/dev/plump/emulator/{DsActivity,E4JourneyEvidence,E4SdBridge,SessionReceiptStore,SparseImageCopy,StorageOwnership,ImageVerificationProfile,VirtualSdBackupStore,VirtualSdGenerationStore,VirtualSdPortableBackup}.java
- app/src/test/java/dev/plump/emulator/{E4SdImageBudgetTest,E4KStorageHostProbe,StorageOwnershipTest}.java
- scripts/{p4-e4i-retention-plan,p4-e4k-dependency-inventory,test-p4-e4k-inventory}.py
- this report

Reproduction: use E4KStorageHostProbe against fresh app/build/p4-e4k owned directories with pinned host core, verified provisioning seed and fixtures; modes history, hold-budget/admit, branch-hold/branch-conflict/branch-recover, interrupt/recover-commit. Use separate JVMs and SIGKILL only the owned probe after its synced barrier. Run p4-e4k-dependency-inventory.py on the resulting files root with explicit pins, and test-p4-e4k-inventory.py on fresh owned clones. Exact run logs and native receipts are private evidence. Final regression uses all 14 flavor JVM test tasks and assemble/lint for Production, E4sparse and E4coord. Do not run probes against real app data.

## Corrective continuation — ownership and deferred publication (2026-11-24)

### Baseline and defect

Resumed on canonical main at `19e89c3b81dcce7b4c99f7c6b226c6ea76a88324`, no
active Plump build/device/archive worker, production-only phone package list,
ADB connected. Verified all 518 prior archive checksums. Preserved both owner
documents unstaged. No reset, amend, push, pruning, new generation authority or
production writable-DLDI activation.

Confirmed original Linux POSIX process-record-lock defect: second same-JVM
store acquisition opens a second descriptor, Java rejects overlapping lock,
closing that descriptor silently releases the original process lock. Original
FileLock validity is not evidence of kernel exclusion. Retention planner can
trigger the same failure. Actual compiled-store reproducer output:
```
CHILD_STORE_DENIED
SAME_JVM_STORE_DENIED
CHILD_STORE_ACQUIRED
```

### Correction and exact scope

- `PermanentFileLease`: one cooperating descriptor per canonical pathname and
  (device,inode) per JVM, registry claim before descriptor open and held
  through descriptor closure. Canonicalize parent aliases, reject linked,
  nonregular, nonempty or multiply linked lock files; verify inode before and
  after acquisition and before critical publication. Lock inode never removed.
  Atomic create-if-absent only; busy acquisition releases only its own
  descriptor; repeated lease close is idempotent. Linux Unix stat view or
  isolated Android lstat fallback. OS record locks remain the cross-process
  authority; registry does not replace them. The correction assumes cooperating
  app-private writers; arbitrary hostile external rename/unlink between path
  checks cannot be made safe by this pathname-based Java protocol, and no
  persistent inode registry was introduced.
- `VirtualSdGenerationStore`, `VirtualSdRetentionPlanner`,
  `StorageOwnership` now share the descriptor gate. All experimental global
  and branch acquisitions remain nonblocking. Branch owner survives rejected
  store and retention probes. Existing strict recovery checks retained and
  lease revalidation added before HEAD publication. Read-only retention
  planner still never authorizes deletion; host graph verifier unchanged.
- Audit found equivalent descriptor risk in the separate legacy
  `NativeSavePromotionStore` inspection and acquisition paths; both now use
  the shared gate. Its existing blocking cross-process acquisition is
  retained, with same-process duplicate refusal before opening. No promotion
  authority or data format changed. Legacy promotion regression passed on
  host; no production phone installation/update was performed.
- `NativeClosePublication`, `E4SdBridge.Prepared`, `DsActivity` and
  `EmulatorSessionOwner`: retain one native close receipt in memory. Explicit
  global-busy denial before publication starts is nonterminal; preserve
  exclusive session/branch ownership, no native unload/resume or duplicate
  close, no reported save. A later Save or Close may retry the same receipt
  after global release. Once a publication action starts, it is never
  retried through this mechanism; existing strict transaction outcomes and
  recovery control. Terminal rejected close and unresolved cleanup stay
  terminal. Existing owner serializes transitions, does not re-stop the
  already quiesced core on publication retry. No persistent receipt or new
  authority. If the owner process dies before publication, the in-memory
  receipt cannot be recovered automatically; existing cold recovery selects
  the previous verified HEAD and preserves abandoned working evidence in
  quarantine. Recovering that newest closed image as an authoritative save
  after owner death would require a separately reviewed durable proof design.
- `BranchLeaseProcessProbe`, `VirtualSdGenerationStoreTest`,
  `PermanentFileLeaseTest`, `EmulatorSessionOwnerTest` and
  `E4KStorageHostProbe` add permanent actual process/ownership and retry
  regression coverage. `scripts/p4-e4k-lock-probe.c` is a narrow ARM64
  device test helper, not an APK component. It opens only the disposable
  package's existing empty global lock, holds a POSIX record lock, and
  releases on one byte or process termination (bounded alarm). No production
  package access. Direct execution in shell scratch was denied by SELinux;
  the permitted run-as disposable code-cache execution succeeded without
  changing security settings.

No accounting/reservation, image-count guard, sparse copy, native core, manifest,
HEAD, historical pin, checkpoint mapping or retention policy was replaced.
Mixed ordering remains safe under nonblocking acquisition: global then branch
for allocation; branch then nonblocking global for finalization; rejected
same-process acquisition cannot release the branch. Busy publication stays
recoverable in the same process, not a busy-wait.

### Host proof

Real independent child JVM regression:
```
CHILD_STORE_DENIED
SAME_JVM_STORE_DENIED
RETENTION_BUSY
CHILD_STORE_DENIED
CHILD_STORE_ACQUIRED
```
Last acquisition occurs after explicit original release. Child SIGKILL,
cold verified HEAD and quarantined abandoned working, independent branch,
thread contention, alias/hard-link/symlink/inode replacement and exception
release checks passed. Actual E4K budget race, abandoned 10 MiB allocation,
same-branch conflict/other-game allocation, busy inventory and mid-sparse
publication SIGKILL/cold recovery were rerun and passed. No historical
deletion. Native write, stream flush and file close failure injection
(`scripts/test-p4-e4f-native-failures.sh`) all failed closed, preserving
original HEAD. Targeted gate 81 tests passed. Initial implementation compile
caught a Java lambda variable shadow; first child-process regression caught
host JVM linkage to Android ErrnoException. Both fixed; original failure
logs preserved.

Actual guest contention probe (`E4KStorageHostProbe contention-close`):
independent JVM holds global lease while pinned real guest runs and closes,
counter 1; publication denied; previous HEAD, original immutable generation,
newest closed working image and in-memory receipt unchanged; release holder,
publish same closed bytes once, sequence 2/counter 1, exact parent; duplicate
denied; strict cold HEAD readback and two generations. Closed SHA
`d34511e9f9c573bc3f1161f3a6b3fb0c95733cb6351562370aebf06f4184d917`.
Actual native receipt and host image tree archived.

Fresh `E4KStorageHostProbe history` passed 12 native guest saves, canonical
Alpha 13 retained generations; Alpha final SHA
`61c1a61d2bbb231ef11a48902c5d38778640bec4bd3d6cb69d3f57f6542ae7d5`.
Before backups 2,244,608 allocated bytes; final 271,179,776 / 671,088,640.
Independent Beta baseline, fork, backup, portable duplicate rejection,
import and restore all verified. Inventory 117 objects, stable, zero
blockers, digest
`f3222982ca8c2cb5b0b1f294d2b73f7d3a7a3b880227ad22d13858e35e3c443b`.
All 13 negative inventory cases passed. External SAF inventory and unsupported
checkpoint/native-SD dependencies remain unresolved; neither deletion nor
migration authorized.

Host latency (min/median/max ms, 12 saves): open 637/799.5/952, native
423/442.5/512, commit 1467/1735/1899. Same verification passes retained;
not a controlled improvement comparison. No integrity verification removed.

Complete Gradle offline gate: all 14 debug flavor unit-test tasks
(Production, E3test, E3interrupt, E3close, E4slice, E4journey, E4history,
E4export, E4recover, E4clean, E4injection, E4provision, E4sparse, E4coord),
plus assemble and lint Production/E4sparse/E4coord. 3,279 tests (234 per
flavor, 237 E3interrupt), zero failures/errors/skips. Build successful
in 3m56s. Production E4K_COORDINATED=false and E4_SLICE=false; production
melonDS SHA remains
`83e7b9389083576d70c05466911f4796a8099bc1b43f5d56381c493c0d950c30`.
No native core changes, no APK distributed. Direct engineering execution
on main; no new Codex/Poteto worker launched (the installed Poteto/pstack
entrypoint was not found in the inspected paths).

### Physical Android proof

One fresh disposable `dev.plump.emulator.e4coord` install. Exact installed
APK SHA `cdaacce52158722f0bf364c6f11217824cf52033cb85a60f7a0c65a0f70fdff6`
matches host build and installed APK readback. Accepted ARM64 melonDS
`9846373535250be9aed51256c90d8312bde597d872194d7340f7de148e0983cd`
unchanged. API 34, actual Android F2FS. Device unlocked, no security change.
Input, Alpha and Beta first boot provisioned with zero guest frames before
initial HEAD; 180-frame and stereo PCM milestones. Input close zero guest
writes, verified unchanged. Alpha first native close returned 18 writes,
18 sectors, no errors, successful flush and close; deliberately occupied
global lease caused deferred publication and SAVE_AND_CLOSE success=false.
Original HEAD/image/manifests and newest closed working image verified by
independent device hashes. Same receipt retried once after holder release;
COMMITTED sequence 2/counter 1, digest equal to deferred closed image.
No duplicate native close or generation. Alpha cold reopen verified
counter 1, committed counter 2. Beta first committed counter 1, subsequent
session force-stopped after 180 frames; cold launch displayed explicit
recovery choice, selected Open verified save, reopened counter 1 and
committed counter 2. Interrupted working image preserved byte-identical
in quarantine; old immutable generations and previous HEAD preserved.

| Fixture | Final seq/counter | Final image SHA-256 |
|---|---|---|
| Input | 1/0 | `8e4b0a5d9d531f2ac2a71e79370be0a245ecaca5148c6b20cb1c4a6c4e7636fe` |
| Alpha | 3/2 | `cfebe3f82e50e929d0e3e1d48aa59d3edbf916515536a411495e392a81655cba` |
| Beta | 3/2 | `3b788b266bfba9e328ebbcf1606502bc8fd6a09307634c1858de7f71624b15c7` |

Alpha deferred closed image and committed seq2 SHA
`7e4938efd9e743ba5321e1345c402e8298612f6d04a50ba642be61080661150d`.
Global inode 1972041 before/after all journeys. Independent verifier checked
29 capacity admissions, 13 sparse-copy receipts (6 writable preallocated,
7 immutable), 34 complete private file hashes, 76 tar members including all
directories, 9 FAT images, 7 manifests and 5 HEAD slots. Verified seed and
provisioned images, guest records, exact APK/ROM/core identities, FAT checks,
closed image and interrupted quarantine, no pending transaction or active
working image after clean close. Immutable logical 939,524,096 bytes vs
1,093,632 allocated (99.884% fixture reduction); total image allocation
269,799,424 bytes including fully allocated seed and quarantine. No physical
disk exhaustion, production APK device update, Android SAF import/export or
arbitrary commercial ROM compatibility claim.

### Evidence and cleanup

Separate private archive:
the private QA archive.
Full corrected APK, complete disposable data tar, original device-side
SHA-256/allocation/directory inventories, receipts/journals, recovery UI,
before/deferred/after native file hashes and independent verifier. The
original shell scratch execution denial log is retained; optional logcat
capture was restricted to exact disposable process IDs (no matching retained
PID records, so the journal is the runtime proof). Complete archive and
pre-uninstall device hashes independently verified before uninstall;
removed only the exact proven temporary helper and disposable package.
Production alone remains installed. Final /data available 16,891,444 KiB,
above floor. All original archives retained.

Host logs, full flavor XML, reproduction source/results, new native history,
contention and interruption trees copied into corrective archive with
source file checksums verified. Final archive checksum manifest
`SHA256SUMS.txt`: 629 verified entries, zero failures, SHA-256
`2d653b519253ea151276c2f16a8fc41158bba7e80e2512eff7973401a9495348`.

Disposition: corrective experimental E4K acceptance candidate, pending
independent mastermind review. Explicit remaining boundaries: cooperative
private-inode model; live-owner retry only, no durable deferred-close
receipt or newest-progress promotion after process death; legacy checkpoint
and cartridge mapping unresolved; external SAF dependencies unresolved;
bounded ten-image experimental guard remains; no pruning or production
writable-DLDI. Next step is independent E4K acceptance, not E4L execution.
