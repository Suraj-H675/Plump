# P4-E4J — Transactionally verified sparse native-SD storage

**Date:** 2026-11-24. **Disposition:** implemented, host-tested and Android-verified
within the new disposable CC0 scope; submitted for mastermind acceptance.
Accepted predecessor: `d424d1b68f63b0e6fecaee1f4f3b66411574f3f6`.

## 1. Architecture and authority

Reviewed local authoritative source pack, AGENTS, E4H provisioning,
E4I retention report, generation store, capacity and allocation paths,
and existing strict HEAD/close regressions. Work remains on main.

E4J is an opt-in copy strategy, not a new image format or authority.
Only `dev.plump.emulator.e4sparse` has E4J_SPARSE=true and the exact
E4H/E4G disposable flags. It reuses the frozen accepted core, the E4H
zero-frame provisioning operation and the existing store, manifest,
HEAD slots, pending transaction and strict recovery protocol.

`SparseImageCopy` creates a new exclusive regular file, reads the source
in 64 KiB buffers and examines 4 KiB subranges byte by byte. Consecutive
nonzero ranges are written at their exact offsets. Only all-zero ranges
are skipped. A trailing zero byte extends a sparse immutable output
to the exact logical length when necessary. No inference from FAT free
clusters, hole punching, cloning, hard links, format change or compression.
The copy computes the complete source SHA as it scans, independently
rehashes both source and output after fsync, checks exact lengths and the
expected SHA where available, and checks cancellation throughout.

The opt-in store behavior is:

1. E4H's detached provisioning stays fully allocated and is verified
   before any HEAD. Initial immutable publication uses the sparse copy
   instead of dense allocation, with full prospective image capacity
   admitted and expected provisioning digest checked before publication.
2. Gameplay always opens a fresh owned working image. If the existing
   allocator proves full allocation, E4J skips zero writes into that
   allocated new file. If allocation is unsupported it writes every
   byte (dense fallback); allocation errors refuse. Android additionally
   requires reported allocated blocks >= logical bytes before allowing
   gameplay. Original allocator's identity/length/fsync checks, platform
   preflight and 2 GiB + 768 MiB preservation floor remain intact.
3. After genuine native close and guest record validation, the store
   forces and validates the original dense working image. Its SHA is
   established before sparse conversion. It independently admits one
   additional full image and creates an exclusive sparse-candidate-UUID
   alongside the unpublished working image. FAT, exact source and
   destination SHA and directory sync precede replacement. The only
   replacement is atomic rename over that closed, unpublished working
   image, with same bytes, never an existing immutable generation.
   Directory sync and exact working-tree/hash recheck follow.
4. Only then does the unchanged generation manifest/pending/rename/HEAD
   transaction proceed. Failed or interrupted conversion keeps the
   existing HEAD. The original working file and partial candidate remain
   evidence if failure precedes replacement; after successful replacement
   the same verified logical bytes remain. Existing recovery quarantines
   abandoned work. No new prune/delete API or new storage authority.
5. No-write gameplay takes E4H/E4G strict unchanged path and does not
   create a sparse replacement or new generation.

E4J retains the ten-image Android guard including seed, all generations,
working files and quarantines, and now counts sparse-candidate-* files
even if incomplete. The extra publication candidate requires a second
full-image prospective admission while the closed working copy still
exists. This is deliberately conservative for incompressible data.
The existing capacity checks are advisory for future writes, with actual
preallocation for working images and all write failures fail-closed.
No claim of app-wide retention coordination, arbitrary ROM support,
or sufficient storage for indefinitely many saves.

## 2. Exact package and input identities

New package `dev.plump.emulator.e4sparse`, e4sparseDebug, version code 8,
version 0.2.3-p4br-ds-reload-e4j-sparse, minSdk 26, targetSdk 35.
Only one new isolated APK installed; production never updated.

| Artifact | SHA-256 |
|---|---|
| Exact installed APK, independently pulled back | `46feba10dbac8f96fb19639b19e825509692a29ee67ec9c458a106727fb77622` |
| ARM64 frozen E4F/E4G/E4H melonDS core | `9846373535250be9aed51256c90d8312bde597d872194d7340f7de148e0983cd` |
| Frozen Linux host core | `55035f7f0e471e6816264eac2481c493682da2812fa724623a3b0c8a77b3373d` |
| Unchanged seed | `14788027f3601eafd227b15fd1ce50563f134d82ba47d3746b5f72d84539bd8e` |
| CC0 Input | `109b7c302ade948e73b8b52081c37a380d8f1ea6a4c1be2cee062e1cd304482d` |
| CC0 Alpha | `1dbbf7e6dea0068a4495b5d3fff5d20f61b099ba48bf9fc0dc0512b136c40588` |
| CC0 Beta | `e01a1934e49732c6266bef6b51e64ae74ae5d0d5a426d802cf311f29854823e5` |
| Rebuilt production core | `83e7b9389083576d70c05466911f4796a8099bc1b43f5d56381c493c0d950c30` |

APK, native core, all fixtures and decompressed seed verified before
installation and from exact installed archive. Final regression build
matches installed APK byte-for-byte. No change to core binary, JNI
close/provision operation, seed, V1 manifests or HEAD record formats.
Production E4_SLICE/E4G/E4H/E4J flags false, core unchanged, no experimental
assets. E4H flavor E4J=false; only new disposable E4J=true.

## 3. Android device proof

iQOO I2202, API 34, app-private F2FS. Before installation production
alone was installed; 16,919,944 KiB /data available. The actual
StorageManager probe reported supported=true/allocated=true with exact
readback. Seven gameplay working copies were preallocated and each
reported 134,352,896 allocated bytes for a 134,217,728-byte logical image.
All six immutable copies reported far fewer blocks.

| Journey | Underlying sectors | Guest write calls | Authority |
|---|---:|---:|---|
| Input provisioning | 260 | 0 | seq1 counter0 |
| Input first close | 0 | 0 | UNCHANGED seq1 counter0 |
| Input cold reopen and close | 0 | 0 | UNCHANGED seq1 counter0 |
| Alpha provisioning | 516 | 0 | seq1 counter0 |
| Alpha first native save | 18 | 18 | seq2 counter1 |
| Alpha cold reopen/save | 14 | 14 | seq3 counter2 |
| Beta provisioning | 516 | 0 | seq1 counter0 |
| Beta first native save | 18 | 18 | seq2 counter1 |
| Beta cold reopen and force-stop | no close receipt | uncommitted counter2 | seq2 counter1 retained |
| Beta explicit verified recovery and bad-close simulation | 14 | 14 | NOT_COMMITTED seq2 counter1 |

Each provisioning receipt: ABI1, state4, correct 128 MiB, five underlying
read sectors, zero guest reads/writes, no errors, dirty flush and close
successful, zero guest frames. Independently compared each initial
image against pinned seed, exact FAT changes and DLDI-patched payload.
Input first/second close has zero unnecessary writes, no timestamp
normalization, no new save, same image SHA. Real 180-frame milestones
and stereo PCM observed. Native load 55–77 ms for these tiny fixtures,
not complete startup time.

Beta: actual force-stop of exact disposable package after 180-frame
milestone in the counter-2 working session. Captured all Beta branch
file hashes immediately after stop. Cold reopen selected OPEN VERIFIED
SAVE, retained the abandoned working image in quarantine and opened
the same generation 2 SHA. The E4E bad-close control altered a copy
of the actual successful receipt (writeFailures=1). Newer counter 2
was rejected before candidate creation, not a real physical I/O fault.
All interrupted-generation/HEAD hashes unchanged and quarantined image
byte-identical to pre-recovery working evidence.

### Independently verified Android generation images

| Fixture | Seq | Counter | Allocated bytes | Full SHA-256 |
|---|---:|---:|---:|---|
| Input | 1 | 0 | 126,976 | `e8ff497a41811992b2406857f18d8b50983739177a946414bd3abc642f784099` |
| Alpha | 1 | 0 | 155,648 | `f92cdce916a5269cad201dbc3d688ba8a36008d40abe2a8b0d3a93ce6d0de156` |
| Alpha | 2 | 1 | 163,840 | `961bf7422e39956f2fcb54717a3bbe9dc8e34062d826963433efbc8336dd878d` |
| Alpha | 3 | 2 | 163,840 | `5ffe258458b3a15518c8140031468bafe9364e7ea04da51aabccb64e835387e9` |
| Beta | 1 | 0 | 155,648 | `f9a2f0a264be005498b8a5020094389f6cb3fe726bdef7e744514e05f4be9d5b` |
| Beta | 2 | 1 | 163,840 | `eae5127e9077413a90a69f62f7233e99fb3163004b69911572a8ea6f124f78e4` |

Rejected Beta working image SHA
`4d0295328ff73e496902a205590968f32bfde567401c86cd91d8d4c2e4c3c266`;
abandoned Beta counter2 SHA
`f387c0c18ab53ee86a117780783abc1cc68c532612b36a16b3906285fe5e8f27`.
Both are fully allocated, read-only fsck clean, valid guest counter2,
neither HEAD authority. Seed unchanged. No pending transaction left.
All nine archived images passed independent fsck.fat; six manifests,
five HEADs, links, identities and guest records checked. Current
authorities Input1/0, Alpha3/2, Beta2/1; previous Alpha2/1 and Beta1/0
also immediately readable.

### Allocation, write and time measurements on Android

All numbers are actual app-private stat st_blocks*512; include
filesystem-specific block accounting, not NAND telemetry. The archived
tar reconstructs logical bytes, not necessarily the device's holes.

Six immutable images: 805,306,368 logical bytes, 929,792 allocated
bytes (908 KiB), 99.8845% reduction relative to logical dense size.
The dense source images each reported 134,352,896 allocated bytes.
Seed and two retained unresolved Beta working images remain dense.
Total nine-image allocated bytes 403,988,480, not merely the tiny
immutable total. No automatic reclaim of unresolved evidence.

| Copy phase | Copies | Actual user-data bytes written | Copy+force ms | Readback verify ms |
|---|---:|---:|---:|---:|
| Sparse immutable | 6 | 114,689–151,553 | 315–408 (median 396.5) | 270–340 (median 320.5) |
| Preallocated working | 7 | 114,688–151,552 | 328–438 (median 412) | 260–354 (median 320) |

Copy timings include allocation when relevant and source scanning;
verify timing includes independent source/destination SHA rereads,
not all later store FAT/HEAD checks. Data-written counts are the copy
algorithm's exact payload writes, not whole-process I/O. The dense
source and sparse target coexist and their maximum measured block
sum was 134,516,736 bytes. Worst-case logical peak for that pair is
268,435,456 bytes (256 MiB); budget admits full second image, not just
expected sparse bytes. Legacy dense commit renames the working image
without another copy, so its temporary allocation is one 128 MiB
working image (plus existing authority/metadata); E4J deliberately
requires extra headroom at commit. Lowest recorded free bytes
16,907,718,656, far above floor. The phone test finished with nine
images and no image pruning. No deliberate full-disk test.

No new matched dense APK device run was performed; same-UID measured
dense source/working allocation provides direct allocation comparison,
and the matched full-transaction timing/I/O comparison is host-only.
Accepted E4H provisioning still uses full dense staging and seed.

## 4. Host matched genuine workload

Fresh exclusively owned ignored `app/build/p4-e4j/` tree. Created a
fresh zero-frame Alpha provisioned source with accepted host core,
verified through E4H independent verifier against seed. Both dense
and sparse histories began from the exact same source SHA
`92d39c802b6f0b04f959cc23d3659d35a53f164a13ce57367a9ffc5f8bae56ef`.

Twelve actual saves per mode, 180 native frames per save, each guest
record counter advanced exactly one; every predecessor and all 13
generations verified. First host save in both modes had 540 internal
sectors/18 guest write calls: the existing real-session host harness
passes the original ROM filename, whereas zero-frame provisioning
uses plump-local.nds, so a second injected filename adds writes.
Subsequent eleven sessions each 14 internal sectors/14 guest calls.
This is not a proof of host first matching-ROM no-write behavior;
Android uses the consistent accepted name and proved that separately.
The initial independent host audit assumed the Android first-save
18-sector value; corrected the exact expected host value to 540
after examining both native receipt sets and harness paths. Original
refusal log kept. Both histories and all archive checks then passed.

| Metric | Dense | E4J sparse |
|---|---:|---:|
| Genuine saves | 12 | 12 |
| Generations | 13 | 13 |
| Logical retained image bytes | 1,744,830,464 | 1,744,830,464 |
| Actual allocated bytes | 1,744,830,464 | 3,588,096 |
| Median save elapsed ms | 2,031 | 3,453.5 |
| Elapsed range ms | 1,841–2,603 | 2,276–8,744 |
| Median userspace rchar | 2,159,048,837 | 2,964,675,164.5 |
| Median userspace wchar | 134,245,808 | 595,985 |
| Median read_bytes | 15,253,504 | 9,938,944 |
| Median write_bytes | 135,495,680 | 1,732,608 |

99.7944% retained allocation reduction and 99.5560% median userspace
write reduction. All host working images physically preallocated
to 134,217,728 bytes using fallocate. Peak measured closed working
plus sparse candidate was 134,504,448 bytes, full worst-case extra
128 MiB reserved. Host sparse retained-image budget capped at
64 MiB for this workload, max 16 images in sparse test tree, fixed
12 saves; dense comparison also fixed 12 saves. No pruning.
Kernel /proc/self/io counters include Java and waited-for helper/native
work, not device flash write amplification. Btrfs compression,
cache temperature and concurrent build load are not controlled.
Sparse increases logical reads and transaction time; do not claim
faster saves. A separate matched copy benchmark using the same
scanner and SHA verification: dense writable fallback wrote
134,217,728 bytes, allocated same, 979 ms copy/550 ms verify;
immutable sparse wrote 143,361 bytes, allocated 147,456,
454 ms copy/391 ms verify. This benchmark uses dense fallback
of the new scanner, not isolated timings inside legacy copyAndForce.
Actual full transaction table above compares the original store
with opt-in sparse store. Dense/sparse image SHAs differ after
real sessions because independent native FAT timestamps may vary;
each retained image matches its own real receipt, not normalized.

Final dense seq13 SHA
`3e622aebadb0467d47826435aa28eb2bc76a453d7635b54bdd103e0081eff46c`;
sparse seq13 SHA
`8847639cdd65718d4bb7e67faf69c3c3374f2c88823cc37b596b47722e564d22`.
Independent host archive audit rechecked all 26 images, both HEAD
slots per mode, all receipt/image links and read-only FAT checks.

## 5. Fault and regression results

Six new JVM tests cover all-zero, mixed boundary bytes, random
high entropy, trailing zero/nonzero partial block and exact source
preservation; preallocated-copy semantics and dense fallback;
wrong allocation length, allocation refusal, wrong expected hash
and existing destination; cancellation during copy; corruption of
closed candidate and denial of extra capacity preserve HEAD and
closed working bytes; successful sparse replacement preserves
previous generation and exact new image bytes. Android allowlist
negative cases extended without increasing test count.

Real host interruption: run genuine native guest counter1 and
successful receipt, begin sparse commit, stop after first 4,096
bytes of candidate are synced, send SIGKILL to exact child. No HEAD.0
or pending transaction created; previous generation 1 SHA unchanged.
Cold open quarantined original verified closed working bytes and
partial sparse file, opened old authority, and preserved evidence.
No mid-sector device power-loss claim. Initial host interruption
harness compilation used unavailable Files.readString/writeString
APIs; corrected to byte APIs and reran successfully. Runtime APK
unchanged. Initial empty harness log and failed compiler output
retained.

Offline Gradle all 13 flavors: Production, E3test, E3interrupt,
E3close, E4slice, E4journey, E4history, E4export, E4recover,
E4clean, E4injection, E4provision, E4sparse. 2,889 tests, 225 in
E3interrupt and 222 in each other variant; 0 failures/errors/skips.
Production/E4provision/E4sparse debug builds and lint successful
(0 errors; respectively 22/23/23 warnings). Full gate 5m56s.
Existing transactional, backup/portable and recovery JVM regression
tests remain intact. No new Android SAF journey or full native
fault-matrix rerun claimed; physical native fault proof retained from
accepted predecessors. No weakening of tests.

## 6. Reproduction, delivery and cleanup

Exact source changes: app/build.gradle, app/src/e4sparse/AndroidManifest.xml,
app/src/main/java/dev/plump/emulator/{SparseImageCopy,VirtualSdGenerationStore,
E4SdBridge,DsActivity,E4JourneyEvidence}.java,
app/src/test/java/dev/plump/emulator/{SparseImageCopyTest,E4JSparseHostProbe,
E4SdImageBudgetTest,VirtualSdRealCoreProbe}.java, this report.
One local main commit; no push, no production install/activation.

Compile production host test classes and use classpath:
`app/build/intermediates/javac/productionDebug/compileProductionDebugJavaWithJavac/classes:app/build/intermediates/javac/productionDebugUnitTest/compileProductionDebugUnitTestJavaWithJavac/classes:$ANDROID_HOME/platforms/android-35/android.jar`.
Set PLUMP_HOST_CORE to frozen Linux core, PLUMP_HOST_CORE_SHA256 to
above SHA, PLUMP_E2_PYTHON to existing FAT inspector venv Python.
Create a fresh child under app/build/p4-e4j, copy frozen seed into
save/melonDS DS/dldi_sd_card.bin, chmod owned copy writable, create
system directory, run tests/roms/verify-p4-e1-virtual-sd.py
FRESH_PROVISION_ROOT plump-alpha 0 provision-only. Then run Java
E4JSparseHostProbe FRESH_HISTORY_ROOT SEED PROVISIONED_ALPHA_IMAGE.
For interruption use --interrupt-child FRESH_INTERRUPTED_ROOT
PROVISIONED_ALPHA_IMAGE, bounded controller waits for durable
partial-copy-barrier.txt then kills exact child, then
--verify-interruption INTERRUPTED_ROOT PROVISIONED_ALPHA_IMAGE.
Use fresh disjoint ignored roots. Never point probes at existing
app storage or previous histories.

Private archive:
the private QA archive.
Exact APK and complete 73-member private tar with 31 independently
matched device file hashes, native receipts, stat/inventory, all
nine images, archived verifier, pre-cleanup checksums, cleanup receipt.
Device data tar SHA
`b55528b1e1b7ada712ba6074e640be5c7094125c8f781d597ce543a04365b80d`.
Host-regressions includes raw native receipts, complete both owned
canonical histories, copy benchmarks and interruption evidence,
host archive of 141 members/68 files independently hash-verified,
full regression XML, flags/lint and isolation proof. Host tar SHA
`415c31e8a3da1d6841145087d0914d569aa4b89ff4b773ba505398b2dfaeea24`.
Final evidence manifest and exact commit recorded in completion receipt.

Device archive verified before uninstall; exact disposable package
removed, only own /data/local/tmp/plump-e4j-ui.xml removed.
No public SAF file created. Production alone installed afterward,
16,919,380 KiB free. Previous private archives and existing histories
untouched. Owner documents remain unstaged. Main Codex account route
verified; direct bounded engineering, no Codex/Poteto workers used.

## 7. Boundaries and next gate

Accept E4J within its demonstrated disposable scope. Sparse images
are not a retention policy. Fixture data highly compressible/sparse;
high entropy copy remains dense. Worst-case reservation not reduced.
No app-wide dependency lock or retention migration, no generation
pruning, no power-loss or actual full-device storage exhaustion.
Device rejected close used deliberately invalid receipt copy;
actual sparse copy interruption and candidate corruption tested on host.
No new arbitrary ROM/DSi/3DS compatibility proof. Existing same-format
source/target copy verification adds significant latency/read work.
F2FS result is for this actual app UID/device/kernel, not all Android.

**One recommended next production-integration gate:** dependency-safe
admission/retention coordination: unify game/branch/backup/checkpoint/
pin/working/provisioning ownership under a proven global lease and
explicit byte budget, while keeping sparse copy and strict HEAD
protocol unchanged. Prove capacity denial, concurrent namespace
creation and recovery on the existing experimental scope; profile
duplicated full-image SHA passes but remove none without equivalent
independent verification and reviewed evidence. No physical reclamation
or production writable-DLDI activation without separate authorization.
No E4K or other milestone started.
