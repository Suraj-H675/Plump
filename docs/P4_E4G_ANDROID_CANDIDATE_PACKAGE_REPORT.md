# P4-E4G — isolated Android ARM64 injection candidate: host preparation

**Status (2026-11-23, Asia/Kolkata):** **HOST PACKAGE BUILT AND VERIFIED; DEVICE VERIFICATION BLOCKED.** Not Android accepted. Submitted to the mastermind for this assignment's bounded review; no other milestone started.

## Source, Git, and data authority

- Reopened the local project instructions. These planning-era source files are supplemented by current code, accepted P4-E4F source/report, and observed native tests; the dated source pack itself is not evidence of current implementation.
- Checkout: `$PROJECT_ROOT`; `main`, accepted E4F input commit `3a02ebb6f465f318ad31bd19b25545f9a56ed2e0`; `origin https://github.com/Suraj-H675/Plump.git`. Preexisting modified `docs/P3_TECHNICAL_REPORT.md` and untracked `docs/P4_ENGINEERING_PLAN.md` were kept unchanged and unstaged. Existing private E3/E4 archives remain unchanged.
- Only one authorized new disposable package was **prepared, not installed**. No Android device was available in the single `adb devices -l` availability check. No existing app UID, phone data, personal ROM, native binary, or GitHub remote was touched.

## Exact prepared APK and isolation

| Boundary | Verified value |
|---|---|
| New flavor / package | `e4injection` / `dev.plump.emulator.e4injection` |
| Built APK | `app/build/outputs/apk/e4injection/debug/app-e4injection-debug.apk` |
| APK SHA-256 | `978809e5568d97e4b34e690101fee8d9fe8e9abcc9bf1273af40e689aacde6d6` |
| **E4F ARM64 candidate**, both source and APK-internal `libmelondsds_libretro.so` | `9846373535250be9aed51256c90d8312bde597d872194d7340f7de148e0983cd` |
| Existing E3F/E4E core, unchanged | `abedb9ee7c1fcdc91a6b4451d3fba7fc9679f922e8b665c745e07a589eab27ad` |
| Existing production melonDS core, unchanged | `83e7b9389083576d70c05466911f4796a8099bc1b43f5d56381c493c0d950c30` |
| Pinned melonDS / libretro frontend revisions | `16f127dbb587a73371827ce79689c5d237c4b59b` / `f394adbacb5722ee97c1b37c8064da9a25818310` |
| Android target | API min 26, target 35, ARM64; debug, not production/release |
| Package flags | `E4_SLICE`, `E4B_JOURNEY`, `E4C_HISTORY`, `E4D_PORTABLE`, `E4E_CLEAN_FINALIZE`, `E4G_INJECTION_CANDIDATE` all true; `E3_TEST` false |
| Native host flags | `PLUMP_E3_DLDI_TEST=1` for the disposable DS host only; production excluded |
| Fixture Alpha/Beta | `1dbbf7e6dea0068a4495b5d3fff5d20f61b099ba48bf9fc0dc0512b136c40588` / `e01a1934e49732c6266bef6b51e64ae74ae5d0d5a426d802cf311f29854823e5` |
| Compressed asset's decompressed seed SHA | `14788027f3601eafd227b15fd1ce50563f134d82ba47d3746b5f72d84539bd8e` (128 MiB FAT16) |

The SHA-locked candidate is staged only under `app/build/e4g-core/jniLibs/arm64-v8a/` and packaged only by `e4injection`. The accepted E4E app still stages `build/e4slice-core` and references the E3F hash. Production's `E4_SLICE` and `E4G_INJECTION_CANDIDATE` are both false and its `E4_CORE_SHA256` is empty. `aapt` established the exact package ID/version/debug identity. `unzip` independently extracted and SHA-verified the native lib and **all three** CC0/seed assets. Generated BuildConfig and CMake native compile flags were inspected, not inferred from the APK filename. Offline verifier: `scripts/verify-p4-e4g-disposable-apk.sh`.

## Provisioning ownership: safe decision, unproven Android migration

Trace of the **current** path: `E4SdBridge.prepare` calls `store.initializeTransaction(seed, ...)` and **publishes immutable baseline generation 1** before `DsActivity.loadE4Game` calls `NativeDs.initializeE3` / `NativeDs.load`. The pinned melonDS `CartHomebrew::SetupDirectBoot` subsequently invokes `FATStorage::InjectFile`. The accepted E4F **Linux** candidate showed an initial CC0 no-guest-write boot with **260 native sectors written, 0 guest DLDI write calls**, followed by a byte-identical ROM cold reopen with **0 native sectors written** and exact full 128 MiB identity. These are host results from E4F, **not Android E4G execution**.

**No current Android API path can honestly classify that first-boot mutation as occurring *before initial HEAD publication*.** Achieving it would require a distinct, not-yet-implemented provisioning transaction:

1. Exclusively create and allocate a **disposable pre-HEAD staging image** from a verified, immutable seed under this UID, within the established capacity budget. No canonical HEAD or game save exists yet.
2. Ask the same pinned native core to inject exactly the verified DLDI-patched homebrew ROM **without running any guest game writes**. Require a native error-free close receipt showing zero guest DLDI calls; internal provisioning sectors are allowed only in this detached stage.
3. Independently validate FAT16 integrity, the complete injected-ROM contents, expected file/tree/cluster changes, full image size/hash, and that the source seed remained untouched. A mere zero-write receipt, filename, timestamp, or precomputed host SHA is insufficient.
4. Initialize immutable generation 1 **from the verified provisioned image** with the established transactional file/hash/fsync/HEAD protocol. On any failure, do not publish HEAD and preserve diagnostic evidence without claiming game progress. Never preseed an old HEAD or already active branch.
5. Only then run normal gameplay against a new working generation copy, maintaining strict native receipt and per-ROM/branch identity checks. Requalify the whole path on a physical Android device, including interruptions, low-space refusal and cold restart.

This approach is technically plausible and reuses melonDS/FatFs, but **not approved, implemented or verified**. Shipping an unchecked preseed step would introduce a greater risk than the timestamp issue it aims to solve.

The prepared E4G package instead enforces a bounded **fail-closed classification**: a valid native receipt with **zero guest DLDI writes but positive internal sectors** cannot be called unchanged or a save; `E4SdBridge.requireE4gNoUnclassifiedInjection` refuses publication with `NOT_COMMITTED` and an explicit provisioning explanation. The initial baseline HEAD remains authoritative; the existing working/quarantine recovery path must be preserved. A valid native receipt with **zero guest writes and zero internal sectors** may use unchanged retirement with full previous-generation SHA/guest-record verification, **never E4E timestamp normalization**. Real positive guest DLDI writes continue through the existing guest counter advancement and normal transactional commit gate. An invalid/contradictory native receipt fails before either branch.

**Limitation:** A fresh image with no guest write still requires the separate provisioning protocol before it can be cleanly retired; E4G deliberately does **not** auto-promote its first injected-ROM working image. The guest-writing Alpha/Beta fixtures may create legitimate new-game generations, but that does not prove a safe generalized first-boot preseed.

## Host tests and safety observations

- `./gradlew --offline --no-daemon :app:assembleE4injectionDebug :app:testE4injectionDebugUnitTest :app:lintE4injectionDebug`: **BUILD SUCCESSFUL**, 215/215 E4G unit tests, 0 lint errors (22 warnings); generated APK and exact compiled flags checked.
- Offline eleven-variant regression: `testProductionDebugUnitTest`, `testE3testDebugUnitTest`, `testE3interruptDebugUnitTest`, `testE3closeDebugUnitTest`, `testE4sliceDebugUnitTest`, `testE4journeyDebugUnitTest`, `testE4historyDebugUnitTest`, `testE4exportDebugUnitTest`, `testE4recoverDebugUnitTest`, `testE4cleanDebugUnitTest`, `testE4injectionDebugUnitTest`; production/E4E/E4G APK assembly and lint: **BUILD SUCCESSFUL**, **2,368/2,368 JVM tests**, 0 failure/error/skip. Production/E4E/E4G lint: **0 errors**, respectively 22/23/22 warnings.
- After changing a misleading runtime error string to reference the *package-specific pinned core*, production/E4E/E4G unit/build/lint were rerun and passed again (**BUILD SUCCESSFUL, 40 seconds**). This final rebuild updated the debug APK hash from the earlier preparatory hash to the **final SHA** recorded above. No device was installed or tested.
- Added host tests for the E4G exact package allowlist and for all three close classifications: clean zero-sector unchanged, zero-guest-write positive native housekeeping **refused**, and positive genuine guest writes **not suppressed**. Also verified malformed native close refuses without claiming unchanged. Legacy E4E behavior is preserved.
- Native candidate ARM64 was **not rebuilt** or replaced; host evidence for the unchanged/reinjection/Alpha/Beta/error matrix remains the accepted E4F result, not a new E4G phone result.

## Startup comparison latency and device status

The E4G activity now records `E4G_NATIVE_LOAD_ELAPSED_MS` together with ROM byte count and prior generation in its **new package-local evidence file** `e4g-injection-evidence.log` and Android logcat. This measures the Java→JNI `NativeDs.load` interval. **It is not a direct, isolated C++ ROM comparison timing**, and any comparison occurring later during `retro_run` would not be counted. A device evaluation must additionally record time to first real rendered frame, distinguish fresh/matched/mismatched injections, and inspect frame pacing/ANRs. **Measured Android latency: NOT AVAILABLE — no connected phone.** No unsupported host timings are presented as Android metrics.

The single ADB check returned **no connected device**. Consequently none of the following is established for E4G: Android first-injection receipt, cold matched-ROM reopening, successful unchanged Save & Close, real Alpha/Beta in-game counters, cold-restore SHA, Android portable/branch operations, simulated bad-close device behavior, touch/audio/runtime performance, user storage free space, or uninstallation/cleanup. Existing E4E recordings are not reused as E4G proof.

## Bounded future device gate and mandatory post-test cleanup

Only if the phone is actually connected **in a new authorized device execution**: confirm the exact APK SHA/package and existing installations first; use the new `dev.plump.emulator.e4injection` UID only. Require the established `FREE_FLOOR = (2 GiB + 768 MiB)` after projected allocation and strict `MAX_IMAGES = 10` for 128 MiB images; avoid exhausting storage or touching existing E3/E4 UIDs. Run only packaged pinned CC0 homebrew and app-owned temporary images. Preserve the original baseline HEAD and previous generations. Exercise first-load receipt, matched native close, real guest saves/counter cold-readback, portable-restore into a new branch if capacity allows, injected bad-close copy, SHA/receipt/FAT/branch validations and lifecycle/latency. Abort rather than bypass any failed admission check.

**Cleanup is NOT YET APPLICABLE**, since the APK was never installed. Following actual device testing the next authorized procedure must **archive and checksum the exact installed APK**, complete private test-data directory, native receipts, per-generation HEAD/manifest/image SHA and relevant logcat, independently verify the archive, then uninstall **only this UID**. Remove only clearly proven E4G-owned external test files and verify package listings: the requirement that production Plump alone remains cannot be claimed without inspecting the device after test. Preserve private E3/E4 histories and any user data.

## Delivery scope

Source changes: `app/build.gradle`, `E4SdBridge.java`, `DsActivity.java`, `E4JourneyEvidence.java`, `E4NativeCloseReceiptTest.java`, `E4SdImageBudgetTest.java`, new `scripts/verify-p4-e4g-disposable-apk.sh` and this report. The exact **host-built, not-installed** APK, three build/lint configurations, eleven variants' complete JUnit XML, AAPT package identity and logs are retained in a private QA archive outside Git (~4.7 MiB, 300 files). Its verified `SHA256SUMS.txt` manifest itself hashes to `21e86b624e18a3af68345a66e2fbfa738616d90cdcbde14bb37e4a1213f91168`. No pruning, production DLDI activation, accepted native-core replacement, public APK distribution or GitHub push.

**Recommended single next acceptance gate:** bounded **physical Android first-boot provisioning-and-clean-reopen** acceptance using a fresh allowlisted installation, while keeping the current no-write/internal-write fail-closed rule until an independent pre-HEAD injection protocol is proven. Return to the mastermind; do not start further milestones.
