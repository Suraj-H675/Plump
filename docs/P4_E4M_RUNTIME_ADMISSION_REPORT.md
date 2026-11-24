# P4-E4M — runtime ROM admission and native-storage proof

Status: experimental acceptance candidate; production writable DLDI remains disabled.
Parent: 38bfe76daad61b12ae39b4defc92fad79e86cb6f (accepted E4L).
Device: iQOO I2202, Android API 34. Work directly on main, no push.

## Design and scope

Consulted the private authoritative project sources and accepted E4L report,
verified Git root, branch, HEAD, remote, owner-document hashes and device state.
Direct execution: the Poteto/pstack entrypoints were not found in inspected
paths. No owner ROM collection accessed, no commercial ROMs obtained.

The new e4runtime flavor (dev.plump.emulator.e4runtime) launches the existing DS
Activity, uses ACTION_OPEN_DOCUMENT and bounded stream reading, and contains
only the existing FAT seed (no diagnostic ROM assets). No catalog entry or
compile-time ROM hash grants admission. The package/core identity gates remain.
The older experimental flavors retain their own fixture restrictions.

The proof adapter uses the accepted melonDS binary's C++ ABI rather than
reimplementing the DLDI patcher. It calls NDSCart::ValidateROM, ReadROMParams,
ParseROM (detached, no SD, no frames), PadToPowerOf2 and CartSD::ApplyDLDIPatch
with upstream melonDLDI. The raw import is held as a byte array; Java hashes it,
validates the native classification/padded size/SRAM capacity, and rebinds its
identity before use. On explicit SD selection the native adapter patches a
separate padded ROM buffer, returns its bytes and Java computes the expected
SHA-256. The FAT image is not involved in generating this expectation.
Existing E4H provisioning validates exact injected bytes and first-boot FAT
changes; E4L validates close receipts, resident ROM, filesystem and byte
changes; E4K coordinated ownership and E4J sparse publication are reused.
No new authority, no FAT writer, no checkpoint semantics change.

Native bounds include 4 KiB–64 MiB, header CRC, ARM binary spans and overlap,
bounded boot memory, metadata/FAT/overlay spans, NitroFS file bounds, unit
code, special cartridge type and native SRAM length. A single bounded
DLDI driver reservation must have valid size/version/name/relocation
metadata. DSi-only and encrypted DSi content are rejected; unit-code 2
content may be admitted only for DS mode. Special cartridge hardware and
NAND saves are excluded. This is a bounded parser/admission check, not a
proof of all possible ROM behavior or a hostile-input sandbox.

The experimental policy is:

* Retail-class cartridge, native capacity <= 1 MiB: no SD, compare actual
  loaded native memory size against detached parser's prediction before
  resolving/creating timeline.
* Homebrew without DLDI: no SD, zero cartridge memory required.
* Homebrew with valid DLDI: show explicit No SD / Enable virtual SD / Cancel
  choice; capability does not prove requirement. No SD is the safe default.
  SD path requires zero actual cartridge SRAM at detached provisioning and
  actual game load.
* Ambiguous, malformed or unsupported content: fail closed; no speculative
  save authority. Existing opposite-route evidence prevents route change.
  Native promotion and historical checkpoint/branch evidence block this
  experimental route; no migration/combined authority. A failed SD branch
  may also block later plain routing. No new durable route selector.
* Before fresh SD provisioning, account for a missing seed and both concurrent
  staging/publication images under the global lease; reopening accounts for
  the working image. Existing strict HEAD and capacity verification still run.

Adapter binary binding: CMake pins the accepted ARM64 core SHA and all 14
upstream headers in the actual compiler dependency closure. The separate
proof shared library is linked to libmelondsds_libretro.so using its basename.
NDK 28.2.13676358; existing core unchanged. This uses internal upstream C++
ABI, not a promised stable public API, so any new core/header/toolchain needs
review and retesting. Proof generation copies ROM buffers; upper-bound peak
memory/large real-world cartridges have not been measured on Android.

## Licensed content and tests

Original CC0 painter and EEPROM source built with BlocksDS; upstream CC0
input, NitroFS POSIX and directory examples from pinned clean checkout
5153fe216a218d676efdd6baed842ef6899fcfb5. Reproduction via
scripts/build-p4-e4m-licensed-roms.sh in fresh ignored build directory.
Synthetic EEPROM cartridge has a deliberately manufactured retail header
and FreeBIOS marker with correctly recomputed CRC. Old synthetic P3 cartridge
has a stale header CRC and is refused by E4M (not silently repaired).
No extra app catalog entry. Source/provenance and input binaries archived.
Five uncatalogued ROMs admitted on host; directory example only admitted,
not exercised in a complete native game journey. Four others exercised on
host and actual Android through the existing picker. Two malformed imports
also exercised on device (CRC and DSi-only); no seed, HEAD, native journal
or selector produced by those rejections. Initial Downloads provider did not
list transferred files; internal-storage document provider did. No import
intent injection or direct filesystem bypass. Only the owned shared test
folder and its six copied ROMs were used and removed after hash verification.

Final host negative probe: 14 denials (truncation, random, 64 MiB+1,
bad CRC, ARM overflow/overlap, invalid DLDI reservation/base/name, DSi-only,
bad FAT metadata, encrypted DSi, explicit SD without DLDI). No output proof
on denial. Existing E4L multi proof remained byte-identical. Host painting
transaction probe also refused wrong ROM proof, unexplained internal write,
unexplained sector, resident ROM mutation, boot mutation; process killed
after native provision before receipt/publication, stage retained and no
HEAD, then successfully retried. Capacity denial after history; unit test
fresh 3-image peak against 2-image budget creates no seed/branch.

Host painter: 5 sessions x 240 real frames; 0,5,7,0,7 guest write calls.
Generations 1–4: empty, tile 1, tiles 1+2, then tile 1 (erase).
Three write sessions each emitted 15,900 nonzero PCM sample values.
Input/NitroFS/cartridge plain runs no SD. Cartridge actual 8192-byte EEPROM,
guest writes at 0x240, cold restore and second write, verified pattern.

Android: input and NitroFS no-SD route run; 180 frames posted per session
without rejection, audio track and PCM callback evidence. Explicit NitroFS
switch to SD refused after native timeline exists. Cartridge first write
gen1, cold restored gen1, second write gen2. Two exact duplicate follow-up
saves skipped. Painter first import explicit SD, native detached provision
zero guest frames, 516 internal sectors, exact receipt, first unchanged
close retained seq1. Reopen, real button A, five writes/seq2; cold reopen
and real A, seven writes/seq3. Both close receipts successful with flush,
zero errors. Opposite no-SD selection refused with seq3 preserved. Device
audio callback and actual frame posting recorded; nonzero sample amplitude
verified on host, not independently measured at physical speaker.
Three generations on device, four host; independent fsck.fat -n and
pyfatfs verify each resident ROM byte, 192-byte painting, image/manifest
hash, chain, HEAD full-manifest hash, seed; both Android PLSV payloads
match host byte-for-byte. Device immutable allocations 151552,155648,
155648 bytes (462848 total), seed remains fully allocated. No pruning.
Independent verifier initially compared HEAD's full-manifest hash to the
manifest's internal record hash; corrected verifier (not storage) and
reran all checks successfully.

## Timings (observed, not generalized performance)

Android seven successful route instances (small inputs): SAF reads 15–39 ms,
native inspect plus Java raw hash 3–8 ms. SD proof plus route preflight
18–20 ms; no SD 3–6 ms. First SD route selection to provisioned verified
HEAD 5.444 s (stage-created to committed 3.253 s), to native load
7.032 s; subsequent selection to actual native load 2.143 and 2.413 s,
native load 73–77 ms. Unchanged SD close receipt to outcome 1.060 s,
changed 3.156 and 3.331 s. Cartridge actual publication 43/46 ms,
verified identical skip 4/4 ms. Host painting provisioning 2660 ms,
reopen 711–1138 ms, native run 549–644 ms (240 frames), finalize
864–1955 ms. Timing boundaries differ between host and device.

## Cartridge duplicate publication and checkpoint recommendation

E4L consecutive save paths could commit identical bytes. E4M-only
matchesVerifiedNative requires unblocked promotion, committed timeline,
exact verified durable generation and SHA, positive generation and exact
payload equality; skip changes neither native nor selector generations.
An initial empty save and every changed payload still use the existing
store. Invalid/missing/mismatched native evidence is not a skip. Tests
exercise exact equality, mismatch, and stale selector. Existing flavors
do not use the new dedup path.

A separate real host experiment captured a 19,228,045-byte machine state,
wrote newer EEPROM, then loaded the old state. The newer 8192-byte SRAM
hash b4d4674129a630ac45507b62713dfdcbe70e70d42de945e32e18dfecb1f127bf
was replaced by 9f1dcbc35c350d6027f98be0f5c8b43b42ca52b7604459c0c42be3aa88913d47
(the original zero bytes). Before/after equality and newer-vs-first-save
equality verified. Recommendation: preserve latest canonical native
authority, capture coherent machine/native pair under pause and exact
identity, permit exact resume only when the latest native generation and
bytes still match. Older machine states should reopen in an isolated
historical branch with matching native snapshot; branch progress stays
separate, explicit reviewed native promotion only. Do not overlay latest
SRAM on stale state without proving guest cache and pending cartridge
operation coherence. Require a separate checkpoint authority review for
SD dependencies and combined storage. No unrestricted state loading here.

## Evidence and boundaries

Archive: retained offline; location not published
Exact installed APK: 07a0043f9a82abd3c692354967f47a9f3ce8e3a5df50a9b364aa2a53c23eaa2f
Adapter lib: 833cd252a5dba2c421aec927c8242ec85cf2f847d96978cf3a7ce64478fc5adf
ARM64 core: 9846373535250be9aed51256c90d8312bde597d872194d7340f7de148e0983cd
Host core: 55035f7f0e471e6816264eac2481c493682da2812fa724623a3b0c8a77b3373d
Production core: 83e7b9389083576d70c05466911f4796a8099bc1b43f5d56381c493c0d950c30
Painter raw: 2bfebd24af47e79cb453c5378016f89da3d8762cefb8d0aad939b17fddccc927
Expected padded patch (host and Android):
f5ee95ac41a7f82432c4d5b3545611d441281193c7d3a7c298acc332147c8d71

Complete private tar: exact 30 files, 23 directories, no links;
pre/post device file hashes agree. Exact APK pulled before testing and
again before uninstall, both identical to the build. Device package
removed after independent verification, shared test files removed by exact
name and unchanged hash, only production remains. Prior evidence untouched.
Owner-document hashes unchanged. No root, security change, production
update, public release or push.

Limitations: no commercial ROM claims, compatibility corpus remains small; unknown retail codes use the accepted core's fallback native capacity (validated against actual loaded region, not proof of the correct capacity for an arbitrary game);
directory example classification only. No DSi-specific storage, combined
cartridge/SD, arbitrary FAT geometry, route migration, historical retention,
SAF dependent directory trees or durable receipt changes. Reimport
exact ROM on cold reopen; no persistent external URI authority. User
must choose SD where required; no automatic inference from DLDI signature.
No physical disk exhaustion test; bounded admission failure simulated on
host. Route rejection during a paused prior session may require manual
resume; no automated active-game picker lifecycle stress matrix. Current
E4K post-close process-death boundary remains unchanged. Recommend
mastermind review of runtime admission and hostile-ROM/memory bounds
before expanding experimental scope.

## Final regression gate

16 explicit JVM flavor suites: 3,907 tests, 0 failures/errors/skips.
Production, E4general and E4runtime debug assembly and lint all passed
in one invocation (5m18s). Initial combined command failed because the
shell had no ANDROID_HOME; retried with correct SDK environment.
Rebuilt runtime APK matches exact installed APK byte-for-byte. Production
core SHA unchanged, E4M_RUNTIME=false and E4_SLICE=false; production APK
does not contain proof adapter. Production APK not installed.
