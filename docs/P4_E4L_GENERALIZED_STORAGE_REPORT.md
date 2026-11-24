# P4-E4L — generalized DS native-storage compatibility

Date: 2026-11-24. Acceptance candidate; not production activation.
Baseline: 0520112738a75f01526f14b730ce9edfcdabd577 (accepted E4K).

## Scope and upstream behavior

Read the private authoritative source pack (00, 06, 07, 09, 10, 12), repository
instructions and actual pinned source. Core revision
16f127dbb587a73371827ce79689c5d237c4b59b; frontend revision
f394adbacb5722ee97c1b37c8064da9a25818310. Host core SHA-256
55035f7f0e471e6816264eac2481c493682da2812fa724623a3b0c8a77b3373d;
ARM64 experimental core SHA-256
9846373535250be9aed51256c90d8312bde597d872194d7340f7de148e0983cd.
Both unchanged. No production installation or private user ROM access.

- NDS_Header.h IsHomebrew and NDSCart.cpp ParseROM distinguish homebrew and
  cartridge candidates; R4 is a separate CartSD route. A header does not
  establish the actual native save capacity; libretro SRAM initialization
  and the loaded core region are the relevant authority.
- CartHomebrew Reset and SetupDirectBoot patch DLDI and inject a padded ROM
  into the attached SD image for argv. Attachment itself can cause internal
  writes even if the guest never uses FAT. A DLDI reservation does not prove
  that storage is required: NitroFS was demonstrated without SD.
- CartHomebrew native guest write calls write one sector per call; physical
  write count also includes internal activity. The accepted core skips
  identical reinjection. DSi-enhanced ROMs may use DS mode; DSi-exclusive,
  NAND-install DSiWare, separate DSi SD and flashcart routes are not
  supported by this experiment. The current close ABI is not DSi authority.
- Existing cartridge GameSaveStore and ActiveTimelineStore handle native
  EEPROM/Flash, not the SD image. No-SD paths retain exact identity and
  native restore readback. The legacy two-slot policy is unchanged.

## Implementation and safety

The new isolated e4general flavor (dev.plump.emulator.e4general) uses five
exactly pinned, licensed workloads. E4L_GENERAL is false elsewhere. No
arbitrary external ROM import and no automatic SD activation from a header
signature. E4LFixtureCatalog explicitly selects two SD writers and three
plain routes. E4LNativeStorage provides bounded header inspection as a
candidate classification, not a general compatibility detector.

scripts/p4-e4l-patch-oracle.cpp calls upstream melonDS CartSD DLDI patch and
PadToPowerOf2 methods in the pinned host ELF on independent ROM bytes; it
does not derive its expected bytes from the FAT image. E4HProvisioning
accepts a trusted raw-ROM identity, padded patched SHA and length. It proves
the exact permissible initial differences from the pinned FAT16 seed
(14788027f3601eafd227b15fd1ce50563f134d82ba47d3746b5f72d84539bd8e):
canonical root entry/alias, cluster chain, exact padded bytes, permissible
timestamp fields, and otherwise identical image. No FAT writer added.
Final oracle rebuilt after bounds tightening; output equals earlier proof
bytes for Input, NitroFS, BlocksDS and multi-file workloads.

Generalized close verifies strict 22-field native close receipt, valid
booleans, success, dirty/flush consistency, physical and guest sector-write
counts, no unexplained internal writes, both resident ROM proofs, unchanged
boot/reserved bytes, and full-image changed-sector count bounded by reported
writes. Existing bounded FAT16 validator checks the two FATs, chains,
cross-links, cycles, bounds and orphan clusters. Full candidate SHA binds
the verified image to the existing transactional commit; unchanged bytes
retire without generation publication. No Alpha/Beta diagnostic record
needed for E4L publication. Game-specific evidence remains in independent
test verifiers only. A rewrite of identical logical data may still change
FAT metadata and create a generation. Exact-image equality after native
writes was covered synthetically, not observed as a real workload result.

This is not a per-sector authenticated native write log: aggregate counts
cannot attribute every individual changed sector or validate game-specific
save semantics. Cooperative private file ownership is assumed. A different
FAT geometry or moved/deleted/modified resident ROM is not supported.
Runtime retains fixed 128 MiB FAT16, fixed resident file layout, bounded
proof catalog and canonical-only general route. Full arbitrary FAT naming
semantics are not claimed. Original E4H/E4K fixture paths remain.

For E4L only, global nonblocking ownership is acquired after quiescence and
before native close; held through existing verification/publication. Busy
leaves close uncalled, retryable and old HEAD untouched. This avoids the
E4K contention-specific post-close receipt gap, not all process death.
No new durable receipt or recovery authority. Death after successful close
and before durable publication still preserves previous HEAD and evidence,
not automatic promotion. A durable receipt design would require mastermind
approval; no such design implemented.

Plain cartridge operations reuse existing native store and timeline under
coordinated ownership with conservative 8 MiB admission. No-SD homebrew
does not provision an SD image. The initial device plain-path failure was
caused by Android private-directory alias validation; canonical private
directory corrected only for E4L. Later API26 lint caught three API33
array-range equality calls; replaced with compatible comparisons. Both
earlier APKs and complete private data preserved before in-place updates.

## Legal workload evidence and timings

CC0 Input 110080 bytes; CC0 synthetic cartridge 99840 bytes; new CC0 NitroFS
144384 bytes (embedded resource, real green guest screen); upstream BlocksDS
CC0 save_data example 152576 bytes; new CC0 multi-file 455680 bytes.
BlocksDS source cache revision 5153fe216a218d676efdd6baed842ef6899fcfb5,
examples/filesystem/save_data/source/main.c. Exact raw and patched pins are
in E4LFixtureCatalog.java and independent verifier. No commercial ROMs.
Host native proofs include real frames/audio, Input/NitroFS no SRAM or SD,
cartridge 8192-byte EEPROM, actual SPI write/readback, separate-process
restore and in-game verification. Older serialized DS state erased newer
in-memory EEPROM; state load remains disabled for this experiment. No
coherent SD + machine-state checkpoint or DSi state authority established.

Both real SD host workloads: first zero-frame detached provisioning (516
internal sectors example; 1034 multi), wrong ROM proof rejected, real native
child killed before provisioning close, no HEAD, stage preserved, successful
retry. Each ran five sessions: unchanged, write, write, unchanged, rewrite.
Example sector writes/changed sectors 0/0,12/4,14/2,0/0,14/2.
Multi 0/0,32/20,16/7,0/0,16/1. Four immutable generations each. Independent
fsck.fat -n and PyFatFS verify eight clean images, exact patched payload,
manifest checksums, parent chain and guest data. BlocksDS counts 2,4,5;
multi visits 1,2,2 and terrain bytes 7311,1025,1025. All host negative tests
rejected unexplained internal writes, changed sector without writes, changed
boot, wrong resident ROM and insufficient capacity. Closed digest binding
has a permanent store regression. No prior generation deleted.

Milliseconds (actual host samples, no claimed production performance):
- BlocksDS provisioning 2689; reopening 734–1103; native child execution
  784–850; unchanged finalization 704–806; changed finalization 1684–2108.
- Multi provisioning 2692; reopening 699–929; native child execution
  482–507; unchanged finalization 706–820; changed finalization 1659–1849.
- No-SD host first load Input 48, NitroFS 52, cartridge 46; 180 frames
  execution 357,155,369; close approximately 9 each.
- Device first multi launch from allocation probe to core load ~7283;
  detached stage creation to HEAD 3418; subsequent native load 78–83;
  180 frames ~3 seconds; native close to verified changed publication
  3390,3609,3672; recovery unchanged close 1453. Not equivalent timing
  boundaries to host process measurements. All existing integrity checks retained.

## Device acceptance evidence

Single disposable package, Android API34. Three installed revisions in the
same package; initial path failure, intermediate API34 success, final
API26-compatible byte comparison. Archived each exact installed APK and
full private tree before changing/removing it. Input, NitroFS and cartridge
ran on intermediate revision without any SD image (empty plain-image-list).
Cartridge save slots and restored native 8192-byte payload SHA match host
SPI proof 4cd149f96fd40ac5c9c314f4222d3ad3ab6e3036f69b48517292b46f5b41d8ad;
guest marker at offset 384. Cold process restored generation 2 and then
closed through generations 3 and 4 under existing two-slot policy.
BlocksDS example host only. Multi-file workload ran on intermediate and
final revisions. Final revision reopened generation 3, exercised contention
and committed generation 4; independent device helper held the global lock,
native close not invoked while busy, release/retry generated exactly one
receipt and one new HEAD. Final revision also passed interrupted gameplay
recovery and unchanged close. Actual last four authoritative SD generations:

| Seq | SHA-256 | Guest visits |
|---|---|---|
|1|ce9bdd27ca59f1f1d3c383605344fe42b2092f121d89f637d2c28814bb9bac9c|initial|
|2|3de875466def6729615c623efb4d917eea9c7ad6652cf1e48b8066c93e00bb66|1|
|3|0f94b38413a4bf7e7c1bebe26d0bcc3899c98d4ae61fe8d9a54f2e735c08ef7c|2|
|4|8a7c3dc8c193366898caa679d5846c72eac14f1dceb34a3c2251a449d307719d|3|

Force-stop after additional real guest write, recover via OPEN VERIFIED SAVE:
all prior generations identical, abandoned working image preserved under
quarantine SHA 96b95188bf74014ff0af7f7f9763cb3048e19c2b88c08b47d54fd46ffd13b17c.
Independent read-only fsck on quarantine reported one unused cluster and
empty visits file; incomplete guest save, not an authorized generation.
Do not repair, delete or promote. Four authoritative images plus seed pass
fsck. Independent guest bytes confirm visits 1,2,3 and matching terrain.
Device allocation from original stat (not extracted tar): 671744 bytes
for four immutable SD images (logical 512 MiB), working and quarantine
fully allocated, 2 GiB cap and 2.75 GiB floor preserved.

## Regressions and artifacts

Final 15 debug flavor JVM gates: 3573 tests, 0 failures/errors/skips.
Production, E4coord and E4general debug assembly and lint passed.
Legacy NativeSavePromotionStore regressions included in full gate. Existing
E4K runtime path retained; no repeat of all prior Android E4K journeys.
Production core SHA remains
83e7b9389083576d70c05466911f4796a8099bc1b43f5d56381c493c0d950c30.
Final installed APK SHA
c30ac609714cc5c4f6ba747013176331dcd041d138caa2b313ca622402cffa42.
Initial failed APK b20554bf1254dbc0075b26d5c7a9e904a515f04a9a5967d620e7ebc9a8b7fd98;
intermediate APK e9b0db93e7a83fddbbc0c7adddc1f87d222398bc1f0883fbe6108d9cd4434457.
Verified archive file and directory sets and per-file SHA for all three
snapshots: 2/10, 30/23, 34/27 (files/directories). Final exact APK readback
and device private hashes checked again before uninstall. No symlinks.
Only dev.plump.emulator remains installed.

Private evidence: retained offline; location not published
650 manifest entries verified; SHA256SUMS.txt SHA
df881a5f3734043cd7662e84ce212035dfffb37d6b8f40ecca7bf1e359af654c.
Contains all APKs, complete private archives, device hash inventories,
journals, read-only independent checks, contention and recovery evidence,
host legal ROMs, oracle outputs, host histories including interrupted
provision and corrupted negative samples, and all 15 flavor JVM XMLs.
108 copied host history files independently compared with originals.
Original E4K and earlier archives untouched. Owner documents remain
untouched and unstaged, original hashes checked.

Reproduction: use local pinned source/build inputs under app/build; new
CC0 fixture Makefiles use the installed BlocksDS toolchain (environment
from /opt/wonderful/bin/wf-config env generate -a). Build in fresh ignored
directories, verify exact raw pins before staging; oracle links the pinned
host ELF and headers. Host probe E4LStorageHostProbe invokes
tests/roms/verify-p4-e4l-native.py. Independent read-only verification:
tests/roms/verify-p4-e4l-images.py FILES_ROOT {example,multi} {x86_64,arm64-v8a}
(with --host-journey for original host histories). Private archive contains
command logs and input pins. All binaries/test data remain ignored/private.
No pstack/Poteto entrypoint found in inspected paths; direct execution,
no alternative model worker launched.

## Acceptance boundaries and next gate

Meaningful compatibility expansion within a narrow licensed catalog, not
general retail compatibility or arbitrary file import. No commercial games,
DSi modes, mixed cartridge/SD save authority, arbitrary DLDI layouts,
checkpoint/SD dependencies, legacy promotion on device, external SAF,
persistent pins or retention policy verified. No automatic pruning,
historical deletion, production writable DLDI, public release, or push.
Recommend mastermind review of E4L, particularly aggregate receipt limits,
the bounded proof/catalog, and the pre-close ownership change. Future
production support requires a trusted runtime proof source, explicit
compatibility policy, broader licensed content tests and approved recovery
and checkpoint design. Stop here; no next milestone started.
