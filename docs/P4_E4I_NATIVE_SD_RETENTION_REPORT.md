# P4-E4I — Sustainable native-SD storage and dependency-safe retention

**Date:** 2026-11-24. **Scope:** host feasibility, plus a bounded Android
shell filesystem capability measurement. Submitted for mastermind acceptance,
not a production retention implementation. Accepted predecessor:
`a3d3dea079ee7459cdfdaa3509911b88836c5a6c`.

## 1. Executive disposition

The E4H ten-image cap is a protective experimental admission limit, not a
retention policy. Twelve genuine Alpha saves were committed by the existing
store, ending at generation 13/counter 12. A copied graph was extended through
the real branch and backup APIs: a historical fork from counter 4, its
independent verified backup, and a new restored branch. The graph contained
15 generations, four HEAD slots and one backup image. Each logical image is
128 MiB; the 16-image graph accounted for 2 GiB in per-file allocated blocks.

**Recommendation: transparent sparse immutable copies first, retaining the
existing image path, exact logical bytes, generation manifest and HEAD
contract.** Keep both verified HEAD slots per branch and all pinned and
unresolved dependencies. Continue reserving worst-case full capacity for
writable working copies. Sparse storage is a representation optimization,
not permission to discard history or reduce the safety floor. A separate
approved retention policy is still needed to bound bytes, especially for
nonzero/incompressible images and indefinitely retained user saves.

Independent sparse copies of the entire graph used 2,285,568 allocated bytes
(2.18 MiB) on the measured host. The unmodified Java store read the sparse
HEAD and committed a genuine counter-13 generation 14, preserving all prior
image identities. This is a fixture result, not a general compression
ratio or an Android app-private sparse-copy proof.

Independent Zstandard cold copies of ten older images also reconstructed
exactly. A separate, non-authoritative representation with six full-size
protected/backup images, ten cold objects and all original metadata used
806,219,776 allocated bytes. It fit a 1 GiB experiment budget with one
128 MiB reconstruction reserve. A real core resumed an older materialized
image from counter 4 to 5. This representation is not a store, has no
operational HEAD, and has no production reader, migration or deletion API.

No existing or experimental generation, backup, quarantine, detached
provisioning stage or previous private archive was reclaimed. All original
test trees remain in ignored build output. Only the new phone shell scratch
files were cleaned up. No Android app was installed or updated.

## 2. Source and ownership audit

Read the authoritative local source pack (read-first, save integrity,
engineering standard, architecture, decision/acceptance and phase gates),
repo AGENTS and current source. R-004/R-010/R-011/R-014 and SV-01 through
SV-10 still apply: native progress, independent resume, user manual
states, rolling automatic checkpoints and backups must not silently
overwrite or lose the last usable save. Manual state count is not a
native-image retention authorization.

Reviewed `VirtualSdRetentionPlanner`, `VirtualSdGenerationStore`,
`VirtualSdBackupStore`, `VirtualSdPortableBackup`, `E4SdBridge`,
`E4HProvisioning`, `CheckpointStore`, `ActiveTimelineStore` and related
tests. The original planner remains unchanged: it counts branch/parent
references and reports busy/unknown dependencies, but does not authenticate
all records or image bytes, and releases individual branch leases during
the scan. Its deletionAllowed=false/deletions=0 must remain in effect.

### Dependency model

| Object/reference | Byte requirement | Lineage/ownership requirement | E4I disposition |
|---|---|---|---|
| Current HEAD and previous rollback slot, each branch | Both immediately readable exact raw image bytes | HEAD checksum, slot parity, sequence adjacency, manifest SHA, identity, parent relationship | Protected, never cold-only or reclaimed |
| Older immutable generation | Exact reconstructible bytes for retained saves; not necessarily direct raw storage in a future approved format | Original immutable manifest, ID, sequence, image SHA, ancestor links | Preserve all bytes; cold-copy candidate only, no deletion |
| Explicit user historical pin/manual retained save | Exact image available, not merely metadata | Stable pin identity and source manifest | Keep raw in this conservative prototype; no silent expiry |
| Same-branch parent | Child contains full independent image; parent bytes not required to decode child | Parent identity/sequence and manifest lineage | Preserve lineage; cold-copy only if no other byte requirement |
| Fork parent / restored branch | Branch has its own complete image; no chained differential reconstruction | Source branch and generation provenance | Preserve branch HEADs and parent metadata; all source bytes still preserved |
| Published local backup | Independent complete image and verified backup manifest | Source ROM/core/ABI, generation/HEAD/manifest SHA, parent and checkpoint reference | Keep backup independently usable; source lineage verified when present |
| Portable SAF backup / imported foreign snapshot | Independent ZIP payload; external provider may be unavailable | Backup identity and provenance; source branch may not exist locally | Unknown external reference blocks a reclaim plan; valid standalone restore is not invalidated |
| Checkpoint / active timeline / state reference | Machine state and cartridge native blob are separate; coherent SD image may also be required | Exact checkpoint-to-SD generation mapping is not defined for production | Non-none checkpoint reference blocks the host plan; no assumptions about state-only coherence |
| Working session and writer lease | Owned writable full image and its authoritative base | ACTIVE.lock, owner/session lifecycle, strict previous HEAD | Active or abandoned work blocks plan; preserve all bytes |
| Pending transaction / staging / stale HEAD temp | Both old and candidate images may be necessary | Expected old HEAD, target slot identity, candidate parent/sequence, checksums | Uncertain outcome blocks plan; use existing strict reconciliation, never infer success |
| Quarantine or orphan generation | Preserve all bytes until reviewed | Recovery evidence and owner identity | Block, never treat as unreferenced garbage |
| E4H detached provisioning / seed / allocation stage | Seed and interrupted stage bytes must remain intact until proven disposition | Stage is under app-private E4 root, outside a per-game branch; not HEAD | Global dependency; unknown/provision stage in audit scope blocks; app-wide accounting not implemented |
| Export/import temporary stage and unknown files/dirs/links | Preserve until ownership/transaction resolved | Complete marker and ownership proof | Reject, not an eligible deletion candidate |

The current store verifies raw image length, SHA and FAT validity when
reading each HEAD. A manifest by itself is not a usable save. Backups and
forks copy full independent images, so old lineage links are not a delta
chain; however a future metadata-only ancestor would need an explicitly
reviewed availability schema and reader. Never leave a V1 generation
manifest silently pointing at a missing image. CheckpointStore's paired
machine/native blobs and ActiveTimelineStore's cartridge timeline cannot
be assumed to own virtual-SD generations. External SAF documents, pin
ownership and unresolved detached stages require app-wide coordination.

## 3. Alternatives and mature approaches

Studied established filesystem and backup mechanisms, rather than building
a bespoke diff/chunk storage system:

- Bounded immutable snapshots: keep immediate rollback authority and
  user-selected history; separate selection from reclamation. Restic
  separates forgetting snapshots from pruning unreferenced data and offers
  a full-data check. This is a useful policy pattern, not a dependency
  imported into Plump.
- Sparse image copies: holes read as logical zeros. Copy only proven zero
  regions as holes in a newly owned file; verify the complete logical SHA
  and filesystem before publication. No change to raw reader/manifest.
  Do not infer free FAT clusters are zero, punch holes into existing files
  or count logical file lengths as allocated bytes.
- Filesystem reflink: FICLONE may share extents within one supporting
  filesystem, with later writes isolated by COW. A full size reservation
  can unshare blocks, and a shared clone is not an independent media-loss
  backup. Treat this as an optional per-device capability, never an
  assumption or hard-link substitution.
- Independent compressed historical copies: reuse standard gzip or
  Zstandard, full SHA of encoded bytes plus exact decoded length/SHA and
  FAT verification, exclusive reconstruction, no dependency on prior
  image/delta. Zstandard provides independent lossless frames (RFC 8878);
  its optional checksum is not a substitute for full SHA-256. Existing
  Java portable ZIP infrastructure may be a lower-complexity alternative
  to adding another codec. Any cold authority format requires separately
  reviewed migration and recovery semantics. Do not implement it now.
- Chunk deduplication/delta chains: not selected; shared chunk indexes,
  reference counts, garbage collection, chain reconstruction and crash
  recovery add new authority and corruption blast radius. No demonstrated
  need before transparent sparse-copy feasibility is exhausted.

References inspected (technical background, not proof of this device):
[FICLONE Linux manual](https://www.man7.org/linux/man-pages/man2/FICLONE.2const.html),
[F2FS kernel documentation](https://www.kernel.org/doc/html/next/filesystems/f2fs.html),
[RFC 8878](https://www.rfc-editor.org/rfc/rfc8878.html),
[restic forget/prune](https://restic.readthedocs.io/en/stable/060_forget.html),
[restic full data check](https://restic.readthedocs.io/en/stable/045_working_with_repos.html).
Current upstream F2FS documentation describes optional compression
capabilities; it is not evidence that this older vendor kernel or its
app-private encryption policy supports them.

## 4. Read-only cryptographic retention assessment

`scripts/p4-e4i-retention-plan.py` is a HOST-ONLY independent auditor of
the pinned Alpha/x86_64 experimental format in fresh ignored E4I trees.
It does not change the existing Android planner or store. It checks:

- Exclusive regular files, no symlink/hardlink/unknown objects, exact
  directory layouts and bounded ordered manifest/HEAD/backup record schemas.
- Every record SHA-256, complete image length/SHA-256 and read-only
  fsck.fat; fixed ROM/core/ABI, branch identity and image geometry.
- Continuous per-branch sequences, current and previous slots, HEAD parity
  and manifest links, exact parents, cross-branch ancestry closure and
  acyclicity; independent backup source manifest/HEAD/image hashes.
- Explicit pins. Non-none checkpoint IDs, missing source lineage, pending
  transaction, working image, quarantine, unknown or staging object
  cause rejection.
- All existing cooperating branch POSIX locks held together for the scan,
  with namespace/stat inventory checked before and after lock acquisition
  and after verification. Real Java FileChannel-held lock tested.

It emits a canonical JSON plan with full SHA-256, identities, manifest
and image hashes, allocation measurements, parent graph, protected HEADs,
pins, backups and classification of older candidates. SHA is integrity,
not a keyed signature or proof against a malicious local actor. All
records are preserved. `deletion_allowed=false`,
`migration_allowed=false`, `global_namespace_lock_proven=false`.

Original graph plan: 15 generations, 4 HEAD slots, 1 backup, 5 raw-required
generations (four slots plus one explicit historical pin), 10 cold-copy
candidates, no unresolved objects in the owned test scope.

Plan SHA:
`8fbf3aabdfb22d81996a429a8d1e1469cacb26e65c694a017660509e23b907fb`.

Important boundary: existing branch creation and export/import do not
share an app-wide namespace lease with the planner; an object created and
removed between scans might evade a snapshot comparison. The prototype
owns an offline test tree, not a running app. It cannot certify global
quiescence or authorize applying a stale plan. A real global lease must
cover branch creation, checkpoint/pin/backup operations, E4H root stages
and all generation writers before any production reclamation is considered.
This is an unresolved production gate, not solved by per-branch locking.

## 5. Real native workload and storage measurements

Frozen host candidate SHA:
`55035f7f0e471e6816264eac2481c493682da2812fa724623a3b0c8a77b3373d`.
Alpha ROM SHA:
`1dbbf7e6dea0068a4495b5d3fff5d20f61b099ba48bf9fc0dc0512b136c40588`.
Seed SHA:
`14788027f3601eafd227b15fd1ce50563f134d82ba47d3746b5f72d84539bd8e`.
Same CC0 fixture and accepted native core as E4H; original seed is not
modified. This host history uses the existing E2 real-session harness
and unprovisioned baseline (first guest save includes initial injection),
not a new E4H Android provisioning run.

12 sessions, each 180 native frames and verified close, advanced exactly
one genuine guest counter each; old image SHAs checked after each
commit and all 13 immutable generations checked at end. First session
534 underlying write sectors/18 guest calls (includes injection);
sessions 2–12 each 14 sectors/14 guest calls. Original canonical final
HEAD seq13/counter12 SHA:
`57b2f6d80a4ee5143b0aa48f8f873f519149654464fe68e128eaeee4d59d4f4b`.
Rollback seq12/counter11 SHA:
`1003001013a060fa88fffb7d5567809ddfe8ed6c362a618a9e22bdc02d143925`.
Host save transaction elapsed 1,904–2,926 ms (unpaced host fixture).

Historical fork from canonical seq5/counter4
`8e5e4355-9810-4188-a3ff-082a1e5896a9` had SHA
`31d7ad15226dbe42869cac0aa63ae04f672e0bfb3e8bb330806ff43276a9d1df`.
Real VirtualSdBackupStore export and restore into independent new branch
verified the same image hash and canonical HEAD unchanged.

### Host filesystem and allocation

Host Btrfs, mount compress=zstd:3. Numbers are st_blocks*512 after file
sync, not logical lengths or device-wide free-space deltas. For reflink
copies, per-file block accounting can count shared extents multiple times;
Btrfs filesystem du was also recorded. It is extent accounting, not
physical NAND write telemetry. Independent sparse and dense copies used
cp --reflink=never; reflink test explicitly required --reflink=always.

| Representation | Logical bytes (images or compact files) | Per-file allocated bytes |
|---|---:|---:|
| Original 13 canonical images | 1,744,830,464 | 1,744,830,464 |
| Full 16-image graph | 2,147,483,648 | 2,147,483,648 |
| Byte-identical sparse graph (16 images) | 2,147,483,648 | 2,285,568 |
| Sparse graph after one genuine new dense commit (17 images) | 2,281,701,376 | 136,503,296 |
| Non-authoritative compact graph, including metadata | 806,120,735 | 806,219,776 |
| Compact graph + 128 MiB reconstruction reserve | 940,338,463 | 940,437,504 (projected with full reserve) |

Btrfs extent tool reported sparse graph after advancement 130.18 MiB
exclusive; compact graph ~768.79 MiB total. Original graph is a clone
of the canonical test tree plus independent branch/backup data; do not
claim its shared extent counts equal unique physical storage. The
compact experiment's 1 GiB bound applies only to this representation
and one reconstruction scratch image, not the preserved source tree,
other experiments, all active sessions or all games. Admission reserves
worst-case output length for one operation. All ten compressed historical
objects together had 788,954 logical encoded bytes and 819,200 allocated
bytes; five protected generations and one backup retain full raw bytes.
The initial benchmark was tightened to materialize the replay image only
after other reconstruction scratch is retired, so one reserve covers
one output. Final rerun passed.

### Copy / codec measurements on same 128 MiB current image

| Method | Reported allocation | Wall time |
|---|---:|---:|
| Dense independent copy | 134,217,728 bytes | 97.0–736.5 ms (two runs, second concurrent workload) |
| Sparse independent copy | 151,552 bytes | 51.0–67.9 ms |
| Reflink | 134,217,728 per-file bytes (shared) | 15.9–17.9 ms |
| Full preallocation | 134,217,728 bytes | not separately timed |
| gzip level 6 | 212,992 bytes (212,833 encoded) | encode 413–418 ms; reconstruct 220–253 ms |
| zstd level 3 | 90,112 bytes (87,169 encoded) | encode 60–87 ms; reconstruct 197–238 ms |

Writing 4 KiB to the owned reflink clone preserved the source SHA;
Btrfs reported 4 KiB exclusive for the mutated clone. Source/copy
hash verification is outside copy-only wall times. Reconstruct timing
includes compressed SHA, bounded decode, full dense output, fsync,
full output SHA and read-only FAT validation. For ten cold historical
objects the final encode range was 90–155 ms (median 117 ms),
reconstruct 221–369 ms (median 239 ms). Cache temperature and concurrent
load were not controlled; these are host feasibility observations,
not Android latency guarantees or standardized benchmarks.

A 16 MiB high-entropy control expanded to 16,782,354 bytes with gzip
and 16,777,614 with zstd. Do not assume fixture sparsity/compressibility
for arbitrary game data. Finite quota requires policy, admission and
possible user-directed export/retirement, not just encoding.

### Read/write amplification

One extra genuine seq13→14 transaction on a separate dense test clone
took 1,978 ms. Native receipt: 544 underlying read sectors (278,528 B),
14 write sectors (7,168 B), 28 guest read calls, 14 guest write calls,
zero errors, successful flush and close. Linux /proc/self/io deltas
around runAndCommit (Java plus waited-for native/helper work):

| Counter | Bytes | Ratio to native underlying sector bytes |
|---|---:|---:|
| rchar (userspace reads) | 2,159,405,907 | 7,752.92× |
| wchar (userspace writes) | 134,244,581 | 18,728.32× |
| read_bytes (kernel storage I/O accounting) | 66,347,008 | 238.21× |
| write_bytes (kernel storage I/O accounting) | 135,221,248 | 18,864.57× |

These include full-copy/readback, strict HEAD rereads, hashes, filesystem
validation, native process and ancillary I/O. Kernel counters depend on
cache and filesystem behavior and are not NAND or device flash
amplification. The underlying-sector denominator includes internal
native reads, not an isolated guest read byte counter. Dense working
copy alone entails 128 MiB write versus 7 KiB native dirty sectors;
commit renames its verified working image rather than copying it again.
Preserve durability and verify any optimization against the same
authority checks. Sparse immutable representation reduces retained
allocation, but does not itself remove the existing dense working copy
or full logical SHA reads.

### Real reconstruction and store compatibility

Independent sparse graph copied with unchanged V1 manifests, HEADs,
backups and full logical image SHAs. Existing store read seq13 and
committed genuine counter13/seq14, SHA
`7260179e8e1849107f4205b9b27c821ddea76f2aa853d78dca4eafbe813441a0`.
All old images and backup graph verified again; source graph unchanged.
The new commit is dense, proving the existing store does not yet
produce sparse generations automatically.

Independent zstd cold image of canonical counter4 reconstructed to
`31d7ad15226dbe42869cac0aa63ae04f672e0bfb3e8bb330806ff43276a9d1df`.
Replayed a fresh copy with actual native core (180 frames), verified
counter5, full FAT integrity and source SHA unchanged. Result SHA
`01d82c44d4f591308a45aa108449cf8dbce5227f5c4b6be62fe863c8652d6907`.
Replay ~602 ms unpaced host. No new authority published from the
non-authoritative catalog. Dense IO measurement result seq14 SHA
`fb80380975c0152a3f29fbc845dd03d3f34a125d87d120b415186031b6b4f9a1`
belongs to its separate cloned graph, not canonical source.

## 6. Android filesystem capability (no installation)

ADB read-only inventory: Android API34, vendor kernel 4.19.152-perf+,
/data F2FS, about 16 GiB available; only production Plump installed.
Narrow native shell-only capability measurement justified because
Btrfs reflink/compression results do not transfer to F2FS. Built
`tests/native/p4-e4i-filesystem-probe.c` using NDK 28.2.13676358
ARM64/API26. Executable SHA:
`e4f996ac82f587c792bec16d299f1ceb1ce48a1bd9c2b70f7974f82a1c375533`.
Pushed and verified only within an exclusively created shell scratch
directory on /data/local/tmp; no package or app-private access.

| Operation | Logical bytes | Actual st_blocks*512 |
|---|---:|---:|
| ftruncate empty sparse file | 8,388,608 | 0 |
| One 4 KiB write + fsync | 8,388,608 | 8,192 |
| Independent dense copy + fsync | 8,388,608 | 8,396,800 |
| posix_fallocate | 8,388,608 | 8,396,800 |

Sparse and dense SHA both
`9cc59c5836672c932a38aa599add041ebb77d1ff7ec38e71f27df5254cb1ff4d`.
SEEK_DATA returned 4,194,304 and SEEK_HOLE 4,198,400; actual dense
copy 31 ms. Allocation returned success. FICLONE returned -1/EACCES,
not evidence of kernel-wide lack of support; clone not usable in
this shell context. No hole punch, native-image reclamation, compression
ioctl or APK installation. Only created scratch files/executable removed;
exact scratch path absence and package inventory verified afterward.
No phone-side Plump storage/history altered. Shell encryption/SELinux
context may differ from app-private UID; app-private sparse allocation,
copy cancellation, durability, fsync semantics and low-space behavior
remain a future Android gate. Do not treat shell fsync as a power-loss
test.

## 7. Adversarial and regression proof

`scripts/test-p4-e4i-retention.py` operated only on a newly created
clone and fresh reconstruction outputs. Final rerun rejected 28 cases:
malformed record, checksum, unresolved checkpoint, missing same-branch
parent, wrong core, re-checksummed missing cross-branch parent and HEAD,
backup source manifest conflict, foreign backup source, missing
rollback slot, missing image, corrupted image, pending transaction,
unknown branch object, working session, quarantine, backup stage,
detached provision object, unknown root, symlink, hardlink, unknown
pin, actual competing Java FileChannel lock, insufficient capacity,
incorrect compressed SHA, truncated archive with valid object SHA,
wrong decoded SHA, oversized decode, duplicate destination.
All negative graph mutations were restored on the test clone only,
and its graph reverified. Original source plan unchanged. No production
or existing history touched. Capacity failure is injected admission
denial, not a physically full disk. No old generation was deleted.

Real child process killed after fsync of first 4 MiB of a historical
gzip reconstruction. Partial output retained, no catalog/HEAD published;
a new exclusive reconstruction from the SAME historical archive
recovered exactly the expected full SHA. Initial exploratory interruption
test used latest sample rather than the historical archive on retry;
corrected and reran full matrix in a fresh tree. This tests interrupted
materialization, not power-loss-safe archive migration. Malformed
compressed inputs are bounded by decoded output size in this prototype;
production decompression still needs explicit memory/time/resource limits
and transactional ownership/cleanup design.

Existing regression suite run offline across Production, E3test,
E3interrupt, E3close, E4slice, E4journey, E4history, E4export, E4recover,
E4clean, E4injection and E4provision. All 2,595 JVM tests passed
(219 E3interrupt and 216 in each remaining variant), zero failures,
errors or skips. Production debug build and lint passed (0 errors,
22 warnings); full gate 3m31s. Production E4_SLICE, E4G_INJECTION_CANDIDATE
and E4H_PROVISIONING remain false, original packaged core SHA
`83e7b9389083576d70c05466911f4796a8099bc1b43f5d56381c493c0d950c30`,
no experimental assets. No runtime/main source was changed, nor was
the legacy planner changed. All result XML and isolation checks are
archived.

## 8. Reproduction and evidence

Host-only source files:

- app/src/test/java/dev/plump/emulator/VirtualSdRealCoreProbe.java:
  optional pinned 11–20-save E4I mode with genuine counter checks and
  immutable history verification; existing three-argument behavior
  retained; shared native-session helper.
- app/src/test/java/dev/plump/emulator/E4IRetentionGraphProbe.java:
  existing-store fork/backup/restore, actual sparse-store progression,
  Java writer lock and Linux I/O probes, guest record check.
- scripts/p4-e4i-retention-plan.py: strict non-mutating audit.
- scripts/p4-e4i-storage-probe.py: non-authoritative independent
  representation, sparse/dense/reflink/codec measurements, bounded
  reconstruction and full source revalidation.
- scripts/test-p4-e4i-retention.py: adversarial graph and reconstruction
  matrix. Reflink-only cloning in this test harness is a host prerequisite,
  not an Android or production dependency.
- tests/native/p4-e4i-filesystem-probe.c: shell-only capability probe.
- This engineering report.

After compiling production host unit-test classes, use classpath
`app/build/intermediates/javac/productionDebug/compileProductionDebugJavaWithJavac/classes:app/build/intermediates/javac/productionDebugUnitTest/compileProductionDebugUnitTestJavaWithJavac/classes`.
Set PLUMP_E2_REAL_BASELINE_IMAGE to the pinned E3 seed,
PLUMP_E2_PYTHON to the existing FAT inspector venv. The real core probe
accepts CORE ROM FRESH_OUTPUT_ROOT 12. Create a fresh child of
app/build/p4-e4i, copy its canonical tree to a new game graph using
cp -a --reflink=always, and run E4IRetentionGraphProbe GAME_ROOT
HISTORICAL_GENERATION_ID (sequence 5). Run
python3 scripts/p4-e4i-retention-plan.py GAME_ROOT --pin canonical:GEN_ID
(sequence 3), then python3 scripts/p4-e4i-storage-probe.py GAME_ROOT
FRESH_REPRESENTATION --pin canonical:GEN_ID, and
python3 scripts/test-p4-e4i-retention.py GAME_ROOT FRESH_REPRESENTATION
FRESH_NEGATIVE_ROOT --classes CLASSPATH.
For sparse compatibility clone the verified game graph with
cp -a --reflink=never --sparse=always, compare plans, then run
E4IRetentionGraphProbe --advance-sparse SPARSE_GAME FRESH_RESULTS.
For dense I/O use an independent copy and --measure-dense.
For cold replay materialize the historical-replay.img into a fresh
save/melonDS DS/dldi_sd_card.bin and run the existing
verify-p4-e2-real-core-session.py, check guest counters 4→5.
Use explicitly fresh disjoint roots; do not point at real app data.
No rerun requires Android installation.

Private evidence:
the private QA archive.
Includes real session receipts, strict plans, compact catalog,
measured results, adversarial logs, device probe executable/receipt,
cleanup, full regression XML and independent archived file verification.
Two tar archives preserve the owned original game graph, sparse graph,
compact evidence, reconstructed/replayed image and separate I/O
generation. 123 file hashes/227 tar members verified against source;
all original/sparse generation, HEAD and backup hashes matched plans.
All ten compressed objects independently decoded to exact full image
SHA. Initial archive command had a shell sed quoting error selecting
the I/O generation; the main archive was valid for the other entries,
and the omitted I/O generation was captured and independently verified
as a separate archive.

Main archive SHA:
`be665660d0b730f0b75687a0a5ba6d7b5da66b2041c9bea0789002b1d3d7e07d`.
I/O generation archive SHA:
`9c08263f79d9e6e9f67446ffab9d3be07a1c8f43b7494ca2d701c3df238adb3e`.
Compact catalog SHA:
`0a9101e17d9651ff7c938910829f70305a93aedbb91b07aaac12945b630352b9`.
Final evidence manifest and local Git commit recorded in completion
receipt. Unrelated owner changes remain preserved and unstaged.

## 9. Production gate recommendation and remaining risks

Submit E4I as retention **feasibility**, not a fully sustainable
production lifecycle. Transparent sparse immutable copies require
no new storage authority. Propose one next approved gate: implement
an exclusively owned sparse-copy staging path with whole-image
SHA/FAT verification, real app-private Android capability tests,
worst-case capacity admission and existing transactional publication
unchanged; compare full-copy I/O, cancellation, real native close,
cold recovery and low-space behavior. Before any physical reclamation,
prove global lease/dependency inventory, exact pin/checkpoint/backup
ownership, and explicit budget/retention policy. A failed sparse
copy must fall back safely or refuse, not compromise existing HEAD.
Do not silently change the generation format, delete history or
make compression the authority.

Retain current and previous HEADs for every branch, all explicit pins
and user backups, and block on unresolved work. Count actual allocated
bytes and reserve all simultaneous full-size writable/staging copies,
metadata and filesystem overhead; hard cap/deny new allocation when
insufficient. Sparse/compression do not bound unlimited user pins or
incompressible history. A future user-approved expiry or external
verified backup policy must explicitly model old lineage and
availability; no automatic pruning authorized by this milestone.

No app-private Android durability or reflink support proved, no
power-loss simulation, no actual disk exhaustion, no arbitrary ROM
compatibility proof, no app-wide locking/migration implementation.
No production main/runtime code changes, writable DLDI activation,
automatic pruning, public release or GitHub push. Direct bounded
engineering execution; local main account route verified, no
additional Codex/pstack invocation. Stop at E4I for acceptance.
