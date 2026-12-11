#!/usr/bin/env bash
# No ROM, emulator, Android SDK, or Android device is needed.
set -euo pipefail
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
java_home="${JAVA_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")}"
work="$(mktemp -d "${TMPDIR:-/tmp}/plump-ds-family.XXXXXXXX")"
trap 'rm -r -- "$work"' EXIT
"${CXX:-g++}" -std=c++17 -O2 -Wall -Wextra -Werror \
    -I"$root/tests/native/android-host-stubs" \
    -I"$java_home/include" -I"$java_home/include/linux" \
    "$root/tests/native/nds_cartridge_family_test.cpp" \
    -L"$java_home/lib/server" -Wl,-rpath,"$java_home/lib/server" -Wl,--export-dynamic \
    -ldl -pthread -ljvm -o "$work/test-ds-family"
"$work/test-ds-family" "$root/app/src/test/resources/ds-cartridge-families.tsv"
