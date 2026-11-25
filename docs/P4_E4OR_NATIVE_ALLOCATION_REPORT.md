# P4-E4O-R — bounded native allocation correction

2026-11-25. Baseline: accepted E4O `85fa93fb9d594850eb0910cf50216afd1248367c`. Recommendation: accept the corrected experimental baseline for checkpoint development subject to independent mastermind review. Production remains NO-GO. No checkpoint, production activation, migration, pruning, release or push.

## Reachable call graph and ownership

The actual Libretro path uses DS/direct boot, builtin firmware, software rendering, one 256x384 top-bottom layout, no JIT, no threaded renderer, no network, no DSi SD, and no host folder sync. Admission remains 64 MiB. E4O's GameInfo/CopyToUnique/PadToPowerOf2 fixes and bytewise DLDI alignment patch remain unchanged. Audited the retained upstream source and upstream implementation; no suitable drop-in allocation/ownership fix was established.

* retro_init -> environment/task initialization -> placement CoreState -> network state/packet dispatcher. Constructor exceptions contained; CoreConstructed distinguishes unconstructed state from a valid object. Failed init is followed by false load and safe unload/deinit; callback rebinding and retry tested. Packet queue allocated before acquiring the dispatcher lock. No adapter discovery needed for disabled networking. Initial ENABLE_NETWORKING=OFF build exposed upstream unguarded include, so retained the accepted build option and explicitly skip network discovery using PLUMP_E4OR_OFFLINE_ONLY. This is not a general network-disabled upstream build or a new network feature.
* retro_load_game -> CoreState::LoadGame -> RegisterCoreOptions / ParseConfig -> paths, directory enumeration, string copies, MAC parser, firmware selection -> ApplyConfig / software renderer. Allow allocating paths to reach existing exception barrier; avoid regex allocation for absent/non-17-byte MAC values. Diagnostic formatting cannot itself terminate load/retirement. Existing fixed main screen pixel buffer preallocated during controlled construction, not first frame. No layout change.
* CreateConsole -> NDS construction -> SPU, SPIHost, GPU::SetRenderer -> SoftRenderer and SoftRenderer3D. Framebuffers, SPI devices and three semaphores held by local RAII owners until success. Throwing constructor boundaries allow unwinding. Audio resampler and output malloc null returns checked; first resampler/mutex released if second fails; output replacement allocated before releasing existing buffer and unlocks on failure.
* DLDI configuration -> FATStorage construction/Load -> open image -> index-path allocation; exception closes image handle. FatFs mount/callback registration protected by exceptional unmount/close guard while FATFS storage remains alive, including InjectFile on direct boot. Direct boot slot no longer traps bad_alloc. Identical-ROM injection preserved.
* CoreState load -> firmware task construction -> task queue -> StartConsole. Partial TaskSpec frees its C task on callback/string/title allocation failure without invoking successful-load cleanup. Firmware task flush only enabled once load completes. Failed state retired by actual unload/deinit; no success receipt after failure.

The corrective patches are `patches/p4-e4or/{melonds-allocation,frontend-allocation}.patch`. Dry-run both against untouched E4O sources passed. The build script uses separate Android/host dependency trees and pins previous E4O binaries as inputs; exact changed source bytes match between trees. No accepted core overwritten. Not a clean-checkout fetcher; relies on the retained E4O source snapshots and established licensed fixtures.

## Actual allocation failures

Host glibc-only LD_PRELOAD stack-site/ordinal new/new[] interposer and selected malloc null injection. No fault hooks in Android binaries. The final 27 independent processes comprise 17 cartridge cases and 10 writable SD cases, including two copies of the corrected fourth SD generation. Every process reached the selected site, returned false from load (including failed void init), retained previous authority bytes, produced no failed-load success receipt, retired, re-registered callbacks, initialized, then ran 240 actual frames. Every cartridge retry produced the expected 8192-byte generation-2 payload; every SD retry executed 38 guest writes and successful close. Each process reported original fd/thread counts (4/1), zero tracked live C++ allocations after retirement, and no tracker overflow. Two C allocation sites (second blip resampler and first audio output malloc) tested on each route. This tracks C++ new/new[] allocations, not all C heap allocations; source cleanup plus retry and FD/thread counts support the C-path correction, not a general C-heap leak proof.

| Site | Cases | Evidence |
|---|---:|---|
| Init mutex/dispatcher queue | 3 | includes persistent queue fault |
| Options, dirent, save path, pixel buffer | 4 | stack-selected scalar allocations |
| GPU renderer, 4th framebuffer, 3D renderer | 3 | actual partial construction |
| Semaphore 3 | 3 | cart, SD fresh and existing |
| SPI device 3, SPU mutex | 2 | actual partial initialization |
| TaskSpec callback allocations | 3 | cart, SD, persistent cart |
| FAT OpenFile wrapper, index path | 2 | SD image handle failure / after open |
| InjectFile | 3 | fresh, persistent fresh, existing |
| C malloc resampler/output | 4 | cart and SD |
| Total | 27 | all controlled, real same-process retry |

The 20 preliminary C++ cases also passed, but are not added to the final count. Three persistent policies stayed armed through retirement and had one hit each: no later intercepted allocation was needed after first failure. They do not establish arbitrary persistent heap exhaustion tolerance, malloc-wide persistent failure, or LMK immunity. OS process kill is a separate prior accepted E4O experiment, not repeated. Initial fault test harness had static regex cache allocations during tracing; corrected absent-address path and repeated matrix against final core. No suppression of actual failures.

Actual Java E4H provisioning used a native child with injected ROM-injection allocation fault, exit 42 only after false load and resource checks; no receipt, no HEAD. A valid bootstrap followed. A separate established-generation working image failed the same actual allocation, was retired/quarantined by existing abort path, and previous HEAD id and image hash remained unchanged. Subsequent valid cold loads committed real writes (38/4/9 sectors) and no-write closes. Independent read-only FAT/fsck/manifest/HEAD/payload check passed all 4 host generations. Additional fault-and-retry tests verify both HEAD files and immutable fourth-generation bytes before/after. No authority redesign. Full native source patch includes normal no-folder-sync close receipts and provisioning instrumentation unchanged.

## Frozen identity and proof regression

Frontend `f394adbacb5722ee97c1b37c8064da9a25818310`, melonDS `16f127dbb587a73371827ce79689c5d237c4b59b`; prior E2/E3F/E4F/E4O patches inherited. Dependency pins in build script; CMake caches and exact changed-source hashes archived. GCC 16.2.1, Android NDK 28.2.13676358 Clang 19.0.1, Release, Android arm64-v8a/API26, separate build trees, no JIT/OpenGL/compute/threaded renderer. Fresh runtime UID `dev.plump.emulator.e4alloc`; no relabeling of earlier authority.

| Artifact | SHA-256 |
|---|---|
| Host core | `80bd1ae5891c39915bfc79b5fea23ff8ff737215819e6a8e82745a47ffa1512c` |
| ARM64 core | `49b428ed25528a1c67f8ade80097ba4cae217233a3da8beef98c6b77e08e4bbd` |
| Runtime JNI host | `3f9a9550d8d318f1e4071e2108d3278faa1848ad65d8bd5ecb4ceb0ced0d5578` |
| ARM64 proof adapter | `63432c878ddff5174c9aa8da2bb158836321d744dade3a1926613bca59e1dc5e` |
| Exact APK (all three copies) | `cf64f2fbf1c899fc49813b7ac236883c55f4f9c27fc90356b1273d4b50688639` |

Proof header closure pinned to exact candidate, including FATStorage.h and NDSCart.h. Strict ASan/UBSan including alignment: 4104 mutations, 1705 admitted, 2399 rejected, 1295 patched, zero proof rejections. Adapter plus six upstream translation units instrumented, remaining linked core uninstrumented, leak detection disabled. Three byte-identical E4O patched outputs: painter `f5ee95ac41a7f82432c4d5b3545611d441281193c7d3a7c298acc332147c8d71`, directory `a920983a4da7d0c1ffca1d406ed76590eca69792f938095d4087fef5f834f51e`, nested 64 MiB `09565568e1cd0dff0241051110b0cb4adbad782610606b90448d4ffe9aad4056`.

## Focused Android smoke and complete gate

One physical API34 iQOO installation, licensed test fixtures only. Actual cartridge gameplay, generation 1 restored byte-verified on recreation, generation 2 committed; independently checked both PLSV payload hashes (identical to E4O). Actual 64 MiB nested proof matched host, initial provision with zero guest frames; 38 genuine guest sectors committed to generation 2, recreation cold-recovered generation 2 and final no-write close retained it. Both device SD generations independently verified. Real 180+ frames with posted count equal to frames, audio track/PCM and zero reported underruns; observed near 59.83 fps. Native SD load 1783/1741 ms, first complete stage 11030 ms, observed process HWM 419156 KiB; not universal bounds. Two handoff restorations only; entire E4O lifecycle matrix not repeated. Host-first; actual Android allocation injection not performed.

Complete 16-variant Gradle gate: 4067 tests, zero failures/errors/skips, three assemblies and three lints successful (3m59s). The installed APK matches final assembled APK. Initial host Java classpath was missing android.jar; reran in fresh owned root retaining first evidence. Initial Android unit compile rejected Files.readString for platform API; replaced with existing readAllBytes/UTF-8 pattern, final full gate passed. Initial networking-off build and formatter API compile issues corrected before final candidate. Standard unified patch context whitespace is intentional. Poteto/pstack not found; direct engineering.

## Archive, cleanup, residual risk

Archive the private QA archive: 819 SHA256SUMS entries, all verified; manifest SHA `d800c8fb27f34f116ccd1e49638ed798d951a9d1eb398d25369e29414d192379`. Three exact APK copies and complete private tar captured, independent extract compared to stable device inventories before uninstall: 20 files, 21 directories, no symlinks; tar SHA `cc089ad6465afc44f822a1a392518271896f1768c88ce009b53cfd8e0fefab16`. Six authoritative SD generations total across host/device and two device EEPROM payloads. Logs, final fault copies, host generations, patched proofs, binaries, compiler config, source checksums, test XMLs archived. Only explicitly created shared input files removed after hash check; only production package remains. Previous archives retained; accepted production/E4F/E4O binary hashes and unrelated owner documents reverified unchanged.

Known load-time allocation termination paths in supported route corrected and tested at representative actual sites, not exhaustive fail-every-allocation proof. Remaining C library/task-queue/VFS/FatFs failure cases, dynamic option changes (PixelBuffer::SetSize noexcept), unsupported external firmware/DSi/Slot2 special routes, folder-sync index/close, JIT/GL/threaded rendering, and arbitrary global exhaustion not qualified; those unsupported configurations are not enabled by current pinned experimental host. Full-core sanitization and C heap leak tracing not performed. Explicit MAC address parsing now propagates exceptions but not tested with non-default address. Init's failure guard applies to load/unload/deinit, not arbitrary API misuse after failed init. User's Android LMK remains an OS process-death/recovery concern, not an exception. E4O handoff limitations remain (e.g. indefinitely blocked providers). Exact checkpoint/save-state coherence, broader compatibility and production rollout are not accepted by this milestone. Recommend mastermind review of this focused corrected baseline, then P4-E4P only when explicitly assigned. Stop here.
