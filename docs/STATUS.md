# Plump development status

## Current source milestone: bounded Game Boy and Color support

The ordinary Android app posted 160×144 frames for two original, no-clock
GBX v1 MBC1 fixtures in an offline Android emulator. After explicitly
creating a fresh save library, an invalid choice left the running Game
Boy fixture active. Both 8 KiB journals reopened in a fresh app process
and their counters advanced from 1 to 2. The virtual device was x86-64
with ARM64 native translation; this is not equivalent to native handset
acceptance. The exact same build was not distributed.

Host-native mGBA checks separately verified button-driven pixel changes,
a zero-battery ROM-only fixture, both native surface sizes, and the GBA
checkpoint round-trip. Each Android production build variant passed 333
unit tests in the combined source qualification. Raw GB/GBC files, other cartridge mappers and RTC remain
unsupported here. On-device sound, system picker interaction, broader
game coverage, and physical performance were not tested for this milestone.
Prior GBA-labeled records are not migrated into the GB/GBC save identities.

## Current DS milestone: asynchronous autosave

Periodic DS cartridge-save writes moved off the gameplay loop in
[`a58fda4`](https://github.com/Suraj-H675/Plump/commit/a58fda47bed7019fe0bf15d579626e332f614e7f).
Both production variants passed the
[hosted Android build and tests](https://github.com/Suraj-H675/Plump/actions/runs/49148790928).
That workflow did not run the production APK on a phone.

One matched A/B run on an ARM64 iQOO running Android 14 used separate
instrumented QA apps and an original synthetic DS cartridge with 8 KiB
EEPROM. Both apps restored the exact second save in a fresh app process.
With matched, deliberately induced save-write holds of about 740 ms each,
the maximum gap between completed emulation frames in the measurement
window fell from 885 ms in the synchronous arm to 24 ms in the asynchronous
arm. During the holds, the synchronous arm completed no frames and the
asynchronous arm completed 44.

This measures core progress under one controlled storage delay, not
displayed frame rate, sustained performance, or latency across games and
devices. It neither verifies strict offline isolation of the phone nor
proves legacy-save migration. Save Backup is still disabled.

## Earlier DS milestone: Android 15 virtual-device save and reopen

The ordinary DS activity handled a supplied file-picker result on a fresh
offline Android 15 x86-64 virtual device with ARM64 native translation.
Both native display surfaces successfully posted more than 110 frames with
zero rejected posts in each run. An input sent through JNI advanced an
original homebrew fixture's 8 KiB EEPROM counter to 1. Pausing committed the
exact native bytes. A second app process reopened the same save, observed
counter 1, and committed counter 2.

The private test package added instrumentation but carried byte-identical
app code and native libraries from the qualified production build. The
system picker, touch and on-screen controls, audio, physical-device
performance and general DS title compatibility were not tested. The earlier
Android 11 translated-emulator load crash was not diagnosed or fixed by
this Android 15 result.

## Historical P2 and P3 records

Last documented: 2026-11-13 (P2 accepted; P3 phone dual-screen/input/audio/save verified at fixture level; local version-6 layout/performance preparation and state-safety proof; mastermind acceptance pending).

| Area | Status |
|---|---|
| Product scope and five discovery rounds | User decisions recorded in local source pack |
| Home/library concept | Provisional user approval; local OpenPencil editable design |
| GBA and DS portrait concept | GBA sketch implementation device-tested in P2; DS dual-screen portrait layout, controls flanking lower panel, and enlargement visually verified on phone with one licensed test ROM |
| Emulator core selections | P1 mGBA Libretro accepted; P3 uses pinned melonDS DS Libretro software renderer as a testable candidate, not a final architecture decision |
| Android build/APK | ARM64 `0.2.0-p3-ds-spike` (code 5) installed on iQOO Neo 6 (Android 14), all eight existing P2 save/recovery files preserved. Distinct local **version-6** portrait-fit/performance APK compiles, **not installed or authorized for phone update** |
| Real game execution | Owner verified real `hello.gba` and `sram.gba` in P2; in P3, genuine GPL NDS memory-test game displayed both screens with expected START shutdown. Owner verified interactive CC0 touch/drag, A+B+stylus and audible PSG on phone; synthetic DS EEPROM diagnostic was also executed on phone |
| Actual phone performance | Installed P3 v5 screenshot: 1,443/1,443 frames posted, zero rejected, short interval 8-ms average/17-ms maximum core time. Local v6 adds measured target FPS, p95/p99 core timings and AudioTrack underrun counts; read-only device benchmark helper is tested but sustained phone sampling remains unmeasured |
| Save and recovery integrity | P2 GBA 32-KiB SRAM cold restore and one-corrupted-generation fallback device-verified. P3 synthetic DS 8-KiB EEPROM recorded two SHA-256-valid generations, survived Plump-only force-stop and cold launch, was byte-verified in melonDS as generation 2, and genuinely displayed restored in-game counter 1; DS engine change/other chip types untested |
| Offline operation | Manifest declares no Internet permission and excludes platform backups; runtime offline behavior still unverified |
| GitHub remote | Existing public Suraj-H675/Plump; accepted P2 batch pushed at `d1cef15`; P3 local only |
| Local development | P2 GBA accepted; pinned melonDS DS Android/host core built. Owner confirmed CC0 DS touch+chord+PSG tests on phone and synthetic DS EEPROM cold restart. Local DS sizing tests cover five cases; 24 JVM tests pass. Host state rollback reproduction proves an older serialized DS state can erase newer in-memory EEPROM; all DS state UI remains intentionally disabled pending durable native-save protection. Engine-update workflow not yet verified |

The owner authorized initial installation of APK SHA-256
`93b3fa9e4fbe2dd398f388c0bc72c9b2f96e652d8460a6217ee73825c72da612`
and copying two specified MIT fixtures to `/sdcard/Plump-P2-Test`.
Both transfers and startup passed, but **the first on-device `hello.gba` display
remained black**. Local source changes convert mGBA RGB565 into an Android
RGBA8888 window, expose received/posted/pixel counters, and have a separate
host-side pixel/stride unit test. This is a candidate diagnosis, not a proven
device fix. The owner subsequently authorized routine Plump-only P2 test
updates, and `0.1.1-p2-render` was installed preserving app data. Android
reported more than 1,200 emulator frames and nearly as many successfully
posted, with 209 non-black pixels in the source buffer, but the owner-provided
screenshot still showed an entirely black gameplay region. The likely cause
is the solid black View background on the SurfaceView, drawn over the native
surface through Android's window composition. That background was removed in
`0.1.2-p2-surface`; owner confirmed visible “Hello world!” and successfully
tested pause/resume, Android Home and Recent Apps return. The licensed
`sram.gba` displayed “All tests passed”; two 32,768-byte native SRAM saves in
the app sandbox were independently verified for correct magic, game identity,
generation, SHA-256 envelope and ROM-written markers. To avoid mistaking a
freshly initialized SRAM for restored bytes, `0.1.3-p2-sram-verify` adds a
full SRAM readback comparison and Plump-only diagnostic before executing frames.
On November 13, the installed `0.1.3-p2-sram-verify` passed a Plump-only
`am force-stop` and fresh launch. After the owner opened the same test ROM,
Plump logged `Native SRAM restore readback VERIFIED: generation=2 bytes=32768`,
and rendered frames continued. The complete generated save matched in-memory
SRAM before the first new emulation frame; this constitutes GBA-06 evidence
for the tested fixture, not for arbitrary commercial cartridges.
An original GBA ARM7TDMI test fixture now exercises real KEYINPUT-controlled
framebuffer colors and PSG audio: host mGBA showed distinct key colors,
yellow simultaneous A+B and nonzero A-pressed audio peaks. On the actual
phone the owner confirmed **all** mapped controls (including L/R and Start/Select),
A+B multitouch, and audible PSG tone on A with silence on release.

In a disposable diagnostic game only, generation 5 was deliberately made
checksum-invalid after preserving two exact backup copies. The subsequent
cold app launch and game load logged `Native SRAM restore readback VERIFIED:
generation=4 bytes=131072`, while game frames and all remaining button tests
worked. Subsequent generations 6 and 7 had valid checksums. The original two
pre-test generations were restored byte-for-byte after stopping Plump; another
game's SRAM files retained their original SHA-256 hashes. Full evidence and
remaining limitations are in [P2_DEVICE_TEST_REPORT.md](P2_DEVICE_TEST_REPORT.md).

**The mastermind accepted P2 at `d1cef15b73c490eb2aa3e7a2c66a2e25ed8004a4`.** Extended
performance and audio synchronization measurement, power-loss/dual-corrupt-save
testing, and many future product guarantees remain unverified. The P2 APK is a
diagnostic vertical slice, not a product release or replacement for the owner's
provisional OpenPencil UI.

## P3 technical slice — host and bounded device validation (acceptance pending)

The pinned melonDS DS Libretro source (revision `f394adba`) and pinned native
dependencies compile to a real Android ARM64 software core. A second native
build executed its GPL-covered `tests_sys_mem_regions.nds` homebrew on the host
for 100 real frames. Both native 256×192 display regions contained pixel data;
only the lower screen changed in that particular test. The Libretro callback
reported 54,705 audio sample frames and 100 input polls. These are **host**
results, not phone or audible-audio proof. `DsActivity`, `NativeDs`, JNI
surface split, touchscreen mapper, D-pad and A/B/X/Y/L/R/Start/Select side
controls, lower enlargement, audio and native SRAM persistence plumbing are
implemented. P2 GBA code and GBA save directory were kept intact.

The version 5 (`0.2.0-p3-ds-spike`) debug APK compiles and passed lint,
16 JVM tests and native pixel assertions. It was installed on the owner's
phone after preserving all existing P2 diagnostic saves. The owner verified
dual-screen output, lower enlargement, pause/lifecycle, stylus drag,
simultaneous A+B+touch, audible PSG and **synthetic 8-KiB EEPROM cold-save
recovery**. P3 still requires the DS save engine-change workflow, safe-area/
layout cases and sustained performance; virtual SD data remains outside the
cartridge-save journal. DSi mode is disabled and requires separately lawful
firmware/NAND and its own save integrity process; DSi savestates and camera
are unavailable in this core.
See [P3 technical report](P3_TECHNICAL_REPORT.md) and the source ledger.
