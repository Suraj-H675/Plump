#!/usr/bin/env bash
# P4-E4G offline gate: inspect the exact throwaway APK; never install it.
# The accepted E3F/E4E and production native inputs must remain unchanged.
set -euo pipefail
repo="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$repo"
stage="app/build/p4-e4g-host"
apk="app/build/outputs/apk/e4injection/debug/app-e4injection-debug.apk"
core="app/build/p4-e4f-candidate/libmelondsds_libretro_e4f.so"
original="app/build/p4-e3f-close-core/libmelondsds_libretro.so"
production="app/src/main/jniLibs/arm64-v8a/libmelondsds_libretro.so"
e4e="app/build/e4slice-core/jniLibs/arm64-v8a/libmelondsds_libretro.so"
e4g="app/build/e4g-core/jniLibs/arm64-v8a/libmelondsds_libretro.so"
config="app/build/generated/source/buildConfig/e4injection/debug/dev/plump/emulator/BuildConfig.java"
sdk="${ANDROID_HOME:-$HOME/Android/Sdk}"
aapt="$sdk/build-tools/35.0.0/aapt"
e4g_sha=9846373535250be9aed51256c90d8312bde597d872194d7340f7de148e0983cd
e4e_sha=abedb9ee7c1fcdc91a6b4451d3fba7fc9679f922e8b665c745e07a589eab27ad
prod_sha=83e7b9389083576d70c05466911f4796a8099bc1b43f5d56381c493c0d950c30
alpha_sha=1dbbf7e6dea0068a4495b5d3fff5d20f61b099ba48bf9fc0dc0512b136c40588
beta_sha=e01a1934e49732c6266bef6b51e64ae74ae5d0d5a426d802cf311f29854823e5
seed_sha=14788027f3601eafd227b15fd1ce50563f134d82ba47d3746b5f72d84539bd8e

test "$(git branch --show-current)" = main
test -f "$apk" && test -f "$config" && test -x "$aapt"
for path in "$core" "$e4g"; do
    test "$(sha256sum "$path" | cut -d' ' -f1)" = "$e4g_sha"
done
for path in "$original" "$e4e"; do
    test "$(sha256sum "$path" | cut -d' ' -f1)" = "$e4e_sha"
done
test "$(sha256sum "$production" | cut -d' ' -f1)" = "$prod_sha"
test ! -L "$stage"
mkdir -p "$stage"
badging="$stage/aapt-badging.txt"
"$aapt" dump badging "$apk" > "$badging"
grep -F "package: name='dev.plump.emulator.e4injection'" "$badging" >/dev/null
grep -F "versionName='0.2.3-p4br-ds-reload-e4g-injection-candidate'" "$badging" >/dev/null
grep -Fx "sdkVersion:'26'" "$badging" >/dev/null
grep -Fx "targetSdkVersion:'35'" "$badging" >/dev/null
grep -Fx 'application-debuggable' "$badging" >/dev/null
test "$(unzip -Z1 "$apk" | grep -Fxc 'lib/arm64-v8a/libmelondsds_libretro.so')" = 1
test "$(unzip -Z1 "$apk" | grep -Fxc 'lib/arm64-v8a/libmgba_libretro.so')" = 1
test "$(unzip -Z1 "$apk" | grep -Fxc 'lib/arm64-v8a/libplump_ds_host.so')" = 1
test "$(unzip -Z1 "$apk" | grep -Fxc 'lib/arm64-v8a/libplump_host.so')" = 1
test "$(unzip -Z1 "$apk" | grep -Fxc 'assets/e4-dldi-alpha.nds')" = 1
test "$(unzip -Z1 "$apk" | grep -Fxc 'assets/e4-dldi-beta.nds')" = 1
test "$(unzip -Z1 "$apk" | grep -Fxc 'assets/e4-fat16-baseline.e4seed')" = 1
test "$(unzip -Z1 "$apk" | grep -cE '^(lib/|assets/)')" = 7
test "$(unzip -p "$apk" lib/arm64-v8a/libmelondsds_libretro.so | sha256sum | cut -d' ' -f1)" = "$e4g_sha"
test "$(unzip -p "$apk" assets/e4-dldi-alpha.nds | sha256sum | cut -d' ' -f1)" = "$alpha_sha"
test "$(unzip -p "$apk" assets/e4-dldi-beta.nds | sha256sum | cut -d' ' -f1)" = "$beta_sha"
test "$(unzip -p "$apk" assets/e4-fat16-baseline.e4seed | gzip -dc | sha256sum | cut -d' ' -f1)" = "$seed_sha"

grep -Fqx '  public static final String APPLICATION_ID = "dev.plump.emulator.e4injection";' "$config"
grep -Fqx '  public static final boolean E4G_INJECTION_CANDIDATE = true;' "$config"
grep -Fqx '  public static final boolean E4E_CLEAN_FINALIZE = true;' "$config"
grep -Fqx '  public static final boolean E4D_PORTABLE = true;' "$config"
grep -Fqx '  public static final boolean E4C_HISTORY = true;' "$config"
grep -Fqx '  public static final boolean E4B_JOURNEY = true;' "$config"
grep -Fqx '  public static final boolean E4_SLICE = true;' "$config"
grep -Fqx '  public static final boolean E3_TEST = false;' "$config"
grep -Fqx "  public static final String E4_CORE_SHA256 = \"$e4g_sha\";" "$config"
grep -Fqx '  public static final String E4_EXPECTED_PACKAGE = "dev.plump.emulator.e4injection";' "$config"
prod_config="app/build/generated/source/buildConfig/production/debug/dev/plump/emulator/BuildConfig.java"
test -f "$prod_config"
grep -Fqx '  public static final boolean E4_SLICE = false;' "$prod_config"
grep -Fqx '  public static final boolean E4G_INJECTION_CANDIDATE = false;' "$prod_config"
grep -Fqx '  public static final String E4_CORE_SHA256 = "";' "$prod_config"

echo "PASS_E4G_APK_IDENTITY=dev.plump.emulator.e4injection"
echo "PASS_E4G_CANDIDATE_ARM64_SHA256=$e4g_sha"
echo "PASS_E4G_CC0_ALPHA_SHA256=$alpha_sha"
echo "PASS_E4G_CC0_BETA_SHA256=$beta_sha"
echo "PASS_E4G_128M_FAT16_SEED_SHA256=$seed_sha"
echo "PASS_E4G_PRODUCTION_AND_E4E_BINARIES_UNCHANGED"
echo "E4G_HOST_BUILT_APK_SHA256=$(sha256sum "$apk" | cut -d' ' -f1)"
echo 'E4G_APK_HOST_PREP_ONLY=TRUE; DEVICE_EXECUTION=NOT_VERIFIED'
