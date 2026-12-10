#!/usr/bin/env bash
# Ninja passes Clang an absolute source path. It survives -ffile-prefix-map in
# LLVM's module identity, so ThinLTO makes a different build ID in each checkout.
# Replace only the TU operand. Do not chdir or rewrite include, depfile or output flags.
set -euo pipefail
fail() { printf 'melonDS: unsupported compiler input: %s\n' "$1" >&2; exit 1; }
(( $# >= 6 )) || fail 'expected profile roots and a compile command'
build=$1 frontend=$2 deps=$3
shift 3
argv=("$@")
n=${#argv[@]}
[[ ${argv[n-2]} == -c && . -ef "$build" ]] || fail 'expected Ninja compile from the build root'
input=${argv[n-1]}
case "$input" in
    "$frontend"/*) root=$frontend ;;
    "$deps"/*)     root=$deps ;;
    "$build"/*)    root=$build ;;
    *) fail 'source is outside the pinned frontend, dependencies and generated tree' ;;
esac
tail=${input#"$root/"}
case "/$tail/" in */../*|*/./*|*//*) fail 'noncanonical source spelling' ;; esac
if [[ $root == "$build" ]]; then
    relative="./$tail"
else
    [[ ${root%/*} == "${build%/*}" ]] || fail 'compiler roots must be siblings'
    relative="../${root##*/}/$tail"
fi
# Preserve the source's lexical include parent as well as the underlying inode.
# Reject symlinks below a known root; a guessed remapping is not reproducible.
[[ -f "$input" && "$relative" -ef "$input" &&
    $(realpath -e -- "$input") == "$(realpath -e -- "$root")/$tail" ]] ||
    fail 'source identity or lexical parent changed'
argv[n-1]=$relative
exec "${argv[@]}"
