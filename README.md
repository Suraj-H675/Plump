# Plump

Plump is an offline Android handheld emulator in development. Its native cores run games locally. There is no account, online game library, telemetry or multiplayer. No game images or system firmware are bundled, and there is no public APK release.

## What's working

| System | Verified | Still open |
| --- | --- | --- |
| Game Boy Advance | Real mGBA gameplay, on-screen controls and audio on a bounded test set; a synthetic game’s 32 KiB cartridge save survives a cold restart. | Broader game, controller, sustained performance and upgrade coverage. |
| Nintendo DS | Dual-screen rendering, stylus, simultaneous buttons, audio and an 8 KiB synthetic cartridge save have worked on a specific Android/core combination. | A fresh-install ARM64 build under an x86 Android emulator stopped during DS ROM load. That emulator route is not verified. |
| GB/GBC, DSi and 3DS/New 3DS | Product targets, not supported gameplay claims. | Verified native integration, appropriate layouts, controls, persistence and acceptance for each. |

A passing build or a passing save test does not establish whole-app compatibility. See [scope](docs/OVERVIEW.md), [milestone evidence](docs/STATUS.md) and [upstream sources and licenses](docs/UPSTREAM_SOURCES.md).

## Build the ordinary Android app

Use a Linux x86-64 host with Git, Bash, Python 3, a full JDK 17, and these Android SDK components:

- Android SDK Platform 35 and Build Tools 35.0.0
- NDK 28.2.13676358 and SDK CMake 3.22.1 (including Ninja)

Set `JAVA_HOME` to the JDK and `ANDROID_HOME` to your SDK; put `$JAVA_HOME/bin` on `PATH`. The first build needs internet access to fetch public sources and build dependencies. Gameplay stays offline. Run these commands from the repository root:

```sh
./scripts/build-mgba-arm64.sh
./scripts/build-melonds-ds-arm64.sh
./gradlew :app:assembleProductionDebug :app:assembleProductionRelease \
  :app:testProductionDebugUnitTest :app:testProductionReleaseUnitTest \
  :app:lintProductionDebug
python3 scripts/test-p4-c-packaged-core-identity.py --negative-test
```

The two APKs are under `app/build/outputs/apk/production/{debug,release}/`. The supported target of this build is Android ARM64, API 26 or later. Use the **production** Gradle tasks: aggregate `assembleDebug` also builds disposable engineering flavors that require extra test-only inputs. Private planning files, game images and release keys are not build inputs. Android's normal debug signing is for local development; the release variant is unsigned unless you explicitly configure otherwise. Do not install a debug build over the only copy of an existing game library.

## Save libraries and upgrades

This development build introduces a separate, app-private library for newly created saves. On a fresh install, opening either emulator asks you to create the library. Declining creates no library. The app does not copy, delete or adopt saves from an older build or from a restored directory. If it cannot verify the library or its core identity, it refuses to open it instead of guessing.

**Do not install this build as an upgrade over an existing library.** An older install without the new library marker is refused even when the prior save folder is empty. There is no supported in-place migration in this build. Retain the older build and a verified, separate copy of your saves; do not uninstall, clear app data or replace the only copy to get around the warning. A marker is not evidence that an individual save or machine state is compatible.

The build checks pinned native source and binary identities. If a check fails, retain the actual and expected digests and stop. Do not update a pin merely to make the build pass. Rebuilding a core can change its ability to read machine states: neither a familiar filename nor a matching version number proves compatibility. Old and ambiguous saves must remain intact; an unverified transfer of ownership is never recovery.

## Development evidence

The GBA and DS tests use original synthetic or appropriately licensed homebrew fixtures. They do not require a commercial ROM. Native input/audio, save and rendering probes are documented in the [P2 device report](docs/P2_DEVICE_TEST_REPORT.md) and [P3 technical report](docs/P3_TECHNICAL_REPORT.md). The design target includes local game selection, per-game progress, offline export and restore, and console-specific touch layouts. Those are not promises of features that have not been tested.

Plump is not affiliated with Nintendo or the upstream emulator projects. Source visibility is not approval to redistribute an APK, bundled assets or a third-party emulator core.
