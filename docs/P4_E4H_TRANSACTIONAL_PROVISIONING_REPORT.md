# P4-E4H — Transactionally verified first-boot native-SD provisioning

**Date:** 2026-11-24. **Disposition:** implemented, host-tested and Android-verified
within the pinned experimental fixture scope; submitted for mastermind acceptance.
Not production activation. Accepted predecessor: `acc2081e3da93b13459e70fe1d1f4f5d4ed8db89`.

## 1. Architecture and authority

E4G proved clean matching-ROM closure on Android but published the empty seed as
HEAD before the native core injected its homebrew ROM. The first no-guest-write
close could therefore fail closed. E4H moves this provisioning to before initial
HEAD publication, without changing the accepted melonDS ELF or creating another
storage authority. It retains the existing E4G rejection of positive internal
sectors in an otherwise no-write gameplay close.

The pinned software-rendered direct-boot core calls StartConsole and
CartHomebrew::SetupDirectBoot during retro_load_game. ROM injection occurs here,
before retro_run. The E4H-only JNI operation holds the same core mutex used by
frame() across native load, status, close and unload. No retro_run is called.
It checks the pre-close state and zero guest read/write calls, and the Java
validator requires the exact close ABI, zero guest I/O, positive internal
sectors, successful dirty flush and close, and no errors. Only E4H exports this
JNI entry. The session owner has quiesced the previous game.

1. Confirm exact disposable package, core, fixture identity, seed, admission and
   strict current HEAD. Existing HEAD is reused; initialization cannot overwrite it.
2. Create an exclusively owned UUID staging directory under the disposable
   app-private root. Reuse the store's allocation, exclusive copy, force and
   whole-image copy/readback verifier; sync directory hierarchy. The immutable
   seed is never passed as the core's writable save directory.
3. Provision through the native operation and shut down that core. Reject
   missing, malformed, failed or guest-I/O receipts.
4. Validate FAT16 integrity and every byte of the expected mutation against
   the frozen seed: both FATs, exact new LFN/short-name entries and allocated
   cluster chain, full padded DLDI-patched payload SHA, and all unrelated
   bytes. New-file timestamps are observed, not normalized; no existing
   timestamp or sector is exempt. Reject unexpected sidecars and changed seed.
5. Use existing initializeTransaction with the independently verified
   image SHA, checked again on the source and publication copy **before HEAD**.
   Reuse its lock, pending transaction, manifest, atomic rename, sync,
   publication and strict readback. Do not publish or label player progress.
6. Retire only the exclusively created staging image after verified publication.
   Failed/interrupted staging is retained, not adopted or pruned. A retry
   starts a new stage; strict pending authority still uses the existing store.
7. Open the normal verified working copy and run the game. A zero-sector close
   retires unchanged, leaving sequence 1/counter 0 and UI explicitly stating
   that no game save was created. Real guest advancement follows the normal
   close/record/commit protocol.

Scope: the verifier is deliberately strict for the frozen 128 MiB seed,
three licensed CC0 fixtures and current DLDI-patched/padded ROM bytes, not
a generalized FAT writer. The existing CC0 input diagnostic has no game-save
writes. No core ABI change or new emulation engine. E4H limits all full images,
including seed, working copies and retained stages, to ten; existing E4C
historical flavors retain their existing caps. Preserve the 2 GiB + 768 MiB
free-space floor, account for the detached and publication copies separately.

## 2. Exact package and inputs

| Artifact | SHA-256 |
|---|---|
| Installed APK pulled back from Android | `82e1ee47a21754c93cb94077a9fe2eaa53be4fb6eeb238888003ae0fa5b6be22` |
| Accepted ARM64 E4F/E4G core | `9846373535250be9aed51256c90d8312bde597d872194d7340f7de148e0983cd` |
| Accepted Linux host candidate | `55035f7f0e471e6816264eac2481c493682da2812fa724623a3b0c8a77b3373d` |
| Original production core (verified in rebuilt production APK) | `83e7b9389083576d70c05466911f4796a8099bc1b43f5d56381c493c0d950c30` |
| Pinned seed, decompressed | `14788027f3601eafd227b15fd1ce50563f134d82ba47d3746b5f72d84539bd8e` |
| CC0 input fixture | `109b7c302ade948e73b8b52081c37a380d8f1ea6a4c1be2cee062e1cd304482d` |
| Alpha fixture | `1dbbf7e6dea0068a4495b5d3fff5d20f61b099ba48bf9fc0dc0512b136c40588` |
| Beta fixture | `e01a1934e49732c6266bef6b51e64ae74ae5d0d5a426d802cf311f29854823e5` |

Package: `dev.plump.emulator.e4provision`, e4provisionDebug, version code 8,
version 0.2.3-p4br-ds-reload-e4h-verified-provisioning, minSdk 26, targetSdk 35.
ARM64 core and all fixture and seed identities independently verified before
installation and from the pulled-back installed APK. The exact installed APK
also matches the final regression build. Existing E4G assets and native core
staging reused, separate E4H-only input asset staging. Production flags
E4_SLICE/E4G_INJECTION_CANDIDATE/E4H_PROVISIONING false, no test assets or
experimental JNI exports. E4G has no E4H provisioning export. Only one new
disposable UID installed; no production update.

## 3. Android evidence

iQOO I2202, Android API 34. Preflight only production installed, 16,932,272
KiB available on /data. Android allocation probe proved file allocation and
byte-verified readback. Test stayed within the ten-image cap (nine full
images at end), without pruning. Native counters below are actual JNI receipts;
counter denotes guest save progress, not storage generation number.

| Event | Internal sectors | Guest write calls | Authoritative result |
|---|---:|---:|---|
| Interrupted input provisioning | 260 | 0 | no HEAD |
| Cold retry input provisioning | 260 | 0 | seq 1, counter 0 |
| Input first gameplay close | 0 | 0 | UNCHANGED seq 1, counter 0 |
| Input cold reopen close | 0 | 0 | UNCHANGED seq 1, counter 0 |
| Alpha provisioning | 516 | 0 | seq 1, counter 0 |
| Alpha first real save | 18 | 18 | seq 2, counter 1 |
| Beta provisioning | 516 | 0 | seq 1, counter 0 |
| Beta first real save | 18 | 18 | seq 2, counter 1 |
| Input additional cold reopen close | 0 | 0 | UNCHANGED seq 1, counter 0 |
| Beta rejected later close | 14 | 14 | NOT_COMMITTED, seq 2/counter 1 preserved |

All four provisioning receipts have state=4, ABI version 1, 128 MiB,
5 underlying read sectors, zero guest read/write calls, zero errors,
dirty=1, flush attempted/succeeded, close attempted/succeeded, returned=1.
The native operation calls no guest frames. All three input gameplay closes
were UNCHANGED_VERIFIED, SAVE_AND_CLOSE success=true, exact same full image
SHA and no timestamp normalization. Real rendered frames and stereo PCM
events observed; seven 180-frame milestones report 180 posted, zero rejected.
Normal native load 69–74 ms for these small fixtures; 180 frames about
3 seconds after run start. The measured stage-created to native receipt
interval was 74–80 ms; stage-created to durable initial publication about
2.5–2.7 s, excluding stage allocation/copy and later working-copy admission.
This is not isolated ROM-comparison time or general startup performance.

### Actual interruption and cold recovery proof

ADB force-stopped the exact disposable package after the stage-created marker.
The stopped journal ended with the successful zero-frame native receipt
at monotonic ms 41282373; neither PROVISION_VERIFIED nor
PROVISIONED_NO_GAME_SAVE existed. The immediate post-stop device inventory
contained only the detached provisioning image among HEAD/SD-image paths,
with **no HEAD.0 or HEAD.1**. The process was not killed mid-sector; this
specifically proves the pre-verification/pre-publication interruption boundary.
The retained interrupted image SHA is
`dc60170ef51d56d7f75dfe93bfc565edbb196346c011cac9d906a8265a8630cc`.

Cold retry used a new stage and receipt, verified the seed and new image,
then published generation 1 at ms 41299441, counter 0. Independent archival
verification checked the original interrupted stage remains unreferenced and
that the sole input manifest and HEAD point at the new verified image,
not the interrupted image. Three unchanged closures retained exactly
`07ee2170782aabf529e3972697413e93e292a4a677d2b26bb939446539af1113`.
Only one successful initial publication per ROM; no duplicate HEAD.

Beta cold reopen read sequence 2/counter 1 and its exact image SHA. During
the gap between execution turns the phone returned to its launcher and the
uncommitted Beta session remained on disk. On re-entry the explicit
verified-save recovery choice was used: the abandoned working image was
quarantined and the prior authoritative image was reopened. The next close
used E4E's existing deliberately invalid **copy** of the genuine native
receipt. Native close itself succeeded; simulated writeFailures=1 caused
NOT_COMMITTED and RECOVERY_REQUIRED. Both newer Beta working images contain
valid counter 2 records, but neither is HEAD authority.

### Independent archived authority

| Fixture | Seq | Counter | Full image SHA-256 |
|---|---:|---:|---|
| Input | 1 | 0 | `07ee2170782aabf529e3972697413e93e292a4a677d2b26bb939446539af1113` |
| Alpha | 1 | 0 | `c30944d37e1eff672fbf98a07b5fac72f41ab5cd1910972e2efdb7bd4b5e9605` |
| Alpha | 2 | 1 | `99f487a458c6809712e12f2a019fb7b450c00a258661789a0893b7fe7360e062` |
| Beta | 1 | 0 | `8ada6fad1f8f2cf8e1e7c55cee02f84df828732626f7cc79cce8f87d223a3cce` |
| Beta | 2 | 1 | `edadf91fbac6f40538bf42f8b5e50125e8698c0e548696832bb98009871dbb35` |

Rejected Beta working counter 2 SHA
`b83559db1782f9f90e101b2f92af01728612e3a28495383ac3311d3bbb8d1680`;
abandoned Beta counter 2 SHA
`1f97788f51b1222fa529bd2654b8dd9df308b84957b6e065bf88d648c8254954`.
All nine images passed read-only fsck.fat; all five manifests and five HEAD
checksums, identities, links, sequence and parent relationships verified.
Independent PyFatFS inspection of the four provisioned images (including
the interrupted stage) found only plump-local.nds, exact patched content
and independently reconstructed byte differences from seed. Guest record
inspector verified both authoritative saved records and both Beta counter 2
records. All 30 private file hashes in the complete 72-member tar matched
fresh SHA-256 computed on the stopped phone. Seed byte identity unchanged.

## 4. Regression gate and reproducibility

- Offline Gradle: all 12 named flavors, 2,595 tests (219 E3interrupt;
  216 each of remaining eleven), 0 failures/errors/skips. Production,
  E4injection and E4provision debug builds successful; lint 0 errors
  (22/22/23 warnings respectively). Full gate 2m10s.
- `scripts/test-p4-e4h-provisioning.sh`: genuine frozen host core load/close
  without retro_run for all three fixtures, 260/516/516 internal sectors,
  zero guest I/O, FAT validation, real native flush and file-close fault
  cases with rejected receipts; seed SHA unchanged. Java integration probe
  uses actual native-produced image with synthetic receipt mutations to
  exercise wrong ROM, capacity denial before stage and before publication,
  bad close, guest write, wrong ROM bytes, unrelated sector, unexpected
  sidecar, cancellation, duplicate initialization, cold retry, and wrong
  expected publication SHA. Existing transactional tests remain intact.
- `scripts/test-p4-e4f-redundant-injection.sh`: genuine 180-frame unchanged
  comparison, unpatched control and same-name/different-content reinjection passed.
- `scripts/test-p4-e4f-native-failures.sh`: actual guest write, stream flush
  and file close faults reject newer generation; prior HEAD untouched.
- `VirtualSdRealCoreProbe`: real Alpha advancement to generation 3, immutable
  previous images and current authority checked. `VirtualSdE4FPortableInteropProbe`:
  provider ZIP write/readback, import, new branch restore, canonical unchanged.
  Exact host restored SHA
  `1bda4b818b3affa2b01c33ecdd3992a34963de448760c8622673ba6d9bf1c2f0`.
  ZIP SHA `deb201d50a4d8121c36f4114cd349daa3f03e8e525e9f3657eae7797cc22f672`.

The initial standalone Java probe lacked the Android SDK jar on its
classpath; rerun with that jar passed. The initial portable and archive
guest-inspector invocations used incorrect ignored test directories; their
existing guard refused them. Re-executed in fresh permitted directories,
with no guard/test weakening. Original refusal logs retained. Initial
exploratory read-only staging copy was also refused by the native core;
successful runs use an exclusively writable copy of the unchanged seed.

Re-run the JVM gate with Gradle --offline --no-daemon, tasks
test{Production,E3test,E3interrupt,E3close,E4slice,E4journey,E4history,E4export,
E4recover,E4clean,E4injection,E4provision}DebugUnitTest plus
assemble{Production,E4injection,E4provision}Debug and
lint{Production,E4injection,E4provision}Debug (each task prefixed :app:).
Run the E4H script after compilation with the pinned prebuilt artifacts and
Android SDK available. Do not install any package merely to repeat host tests.

## 5. Delivery, boundaries and recommendation

Private evidence: the private QA archive.
Exact APK and complete app-private tar retained; tar SHA
`3ff0e088bbbfefd4234fdc18583e9d71783b4e4d8c7fe9b7df257c66c8a2b6a9`.
Device journal, interruption snapshots, independent archive script and output,
device file digests, host logs, all 12 variants' XML, flags, lint, native export
audit, cleanup receipt and checksum manifests preserved in that private
directory. Archive audit completed before uninstall. Only the newly installed
disposable UID removed; no public SAF export generated in this E4H run.
Remove only own temporary UI dump; no previous public test file touched.
Post-cleanup package inventory: production alone; free /data 16,917,124 KiB.

Source changes: app/build.gradle, app/src/e4provision/AndroidManifest.xml,
nds_host.cpp, NativeDs.java, E4HProvisioning.java, E4SdBridge.java,
VirtualSdGenerationStore.java, DsActivity.java, E4JourneyEvidence.java,
E4JourneyStatus.java, E4NativeCloseReceiptTest.java,
E4HProvisioningHostProbe.java, tests/roms/verify-p4-e1-virtual-sd.py,
scripts/test-p4-e4h-provisioning.sh and this report. One coherent local main
commit; unrelated owner documents remain unstaged. No GitHub push,
production installation/update, writable DLDI activation, auto-pruning
or unrelated milestone. Existing private archives untouched. Shared source
and production build were regression-tested, not installed.

Limits: fixed seed geometry/three fixture allowlist and known patched ROM
hashes cannot be generalized silently to arbitrary homebrew or retail ROMs.
First-publication crash during store atomic rename/fsync is covered by
existing transaction regression cases, not a new physical power-loss test.
Actual Android interruption is one pre-publication process-stop point, not
every possible failure point. Actual native faults tested on host; Android
bad-close is a simulated receipt rejection, not an injected hardware fault.
Capacity denial/wrong identity/duplicate initialization are host tests.
No Android SAF export/import/branch restore repeated in E4H; portable
integration rerun on host. Retained abandoned detached stages consume
budget, and a post-publication cleanup failure may block opening until
retry; there is no auto-pruning or promotion of such evidence. No isolated
large-ROM comparison, device-wide performance or general compatibility proof.
No additional Codex/pstack workers used: direct bounded integration work;
local main account routing confirmed but no model invocation/downgrade.

**Recommendation:** accept E4H's verified experimental scope and retain
production activation as a separate mastermind-reviewed gate. Before
production integration, design a generalized proof of patched ROM identity
and permitted FAT mutations, explicitly handle retail/no-DLDI cases,
detached-stage recovery/retention, capacity and startup cost, and verify
broader Android lifecycle and representative licensed titles. Do not
automatically proceed to E4I or another milestone.
