# Helpers for the Linux core-build scripts. A supplied checkout is an input,
# never somewhere to repair the user's Git state. Only a new cache is populated.
plump_pinned_ndk=28.2.13676358
plump_pinned_mgba=d58ea8a86f30598fbf3958585de3d33028535072

plump_verify_android_ndk() {
    local dir=$1 revision
    if [[ ! -f "$dir/build/cmake/android.toolchain.cmake" || ! -r "$dir/source.properties" ]]; then
        printf 'Required Android NDK %s missing or incomplete at %s\n' "$plump_pinned_ndk" "$dir" >&2
        return 1
    fi
    revision=$(sed -nE '/^[[:blank:]]*Pkg\.Revision[[:blank:]]*=/ {
        s/^[^=]*=[[:blank:]]*//; s/[[:space:]]+$//; p
    }' "$dir/source.properties") || return 1
    if [[ "$revision" != "$plump_pinned_ndk" ]]; then
        printf 'Expected Android NDK Pkg.Revision %s at %s; select that exact NDK.\n' "$plump_pinned_ndk" "$dir" >&2
        return 1
    fi
}

plump_verify_checkout() {
    local name=$1 dir=$2 revision=$3 actual changes
    if [[ ! -e "$dir/.git" ]]; then
        printf '%s: expected a Git checkout at %s (revision %s)\n' "$name" "$dir" "$revision" >&2
        return 1
    fi
    actual=$(git -C "$dir" rev-parse --verify 'HEAD^{commit}') || return 1
    if [[ "$actual" != "$revision" ]]; then
        printf '%s: wrong revision in %s; expected %s, found %s. Checkout left unchanged.\n' \
            "$name" "$dir" "$revision" "$actual" >&2
        return 1
    fi
    changes=$(GIT_OPTIONAL_LOCKS=0 git -C "$dir" status --porcelain=v1 --ignore-submodules=none --untracked-files=normal) || return 1
    if [[ -n "$changes" ]]; then
        printf '%s: dirty checkout at %s; preserve your work and supply a clean pinned source.\n' \
            "$name" "$dir" >&2
        return 1
    fi
}

# Cache publication is atomic: a failed fetch never leaves an apparently
# usable cache. A concurrent successful publisher must verify, too.
plump_prepare_checkout() (
    set -euo pipefail
    local name=$1 dir=$2 revision=$3 url=$4 parent stage
    shift 4
    if [[ -e "$dir" || -L "$dir" ]]; then
        plump_verify_checkout "$name" "$dir" "$revision"
        return
    fi
    parent=$(dirname -- "$dir")
    mkdir -p -- "$parent"
    stage=$(mktemp -d -- "$parent/.plump-fetch.XXXXXXXX")
    trap 'rm -rf -- "$stage"' EXIT
    git -C "$stage" init --quiet
    # Git-derived version strings must not pick up a user's core.abbrev.
    git -C "$stage" config --local core.abbrev 7
    git -C "$stage" remote add origin "$url"
    if ! GIT_TERMINAL_PROMPT=0 git -C "$stage" fetch --no-tags --depth=1 origin "$revision"; then
        printf '%s: could not fetch pinned revision %s; supply a prepopulated clean checkout to build offline.\n' \
            "$name" "$revision" >&2
        return 1
    fi
    [[ $(git -C "$stage" rev-parse --verify 'FETCH_HEAD^{commit}') == "$revision" ]] || {
        printf '%s: fetched commit does not match %s\n' "$name" "$revision" >&2
        return 1
    }
    if (( $# )); then
        git -C "$stage" sparse-checkout set --cone -- "$@"
    fi
    git -C "$stage" checkout --quiet --detach "$revision"
    plump_verify_checkout "$name" "$stage" "$revision" || return 1
    mv -Tn -- "$stage" "$dir" || return 1
    plump_verify_checkout "$name" "$dir" "$revision"
)

# mGBA runs its Git version probe both at configure and in a separate build
# command. Give both probes the same detached, one-commit view. A supplied
# full checkout, branch or tag remains an untouched source of Git objects.
plump_prepare_mgba_build_source() {
    local donor=$1 dest=$2 revision=$3
    donor=$(cd -- "$donor" && pwd -P) || return 1
    plump_prepare_checkout 'mGBA build source' "$dest" "$revision" "$donor" src include res || return 1
    if git -C "$dest" symbolic-ref -q HEAD >/dev/null ||
       [[ $(git -C "$dest" rev-list --count HEAD) != 1 ||
          $(git -C "$dest" describe --always --abbrev=40 --dirty) != "$revision" ||
          $(git -C "$dest" describe --always --dirty) != "${revision:0:7}" ||
          -n $(git -C "$dest" tag --points-at HEAD) ||
          $(git -C "$dest" sparse-checkout list) != $'include\nres\nsrc' ]]; then
        printf 'mGBA: generated source metadata differs from the detached build profile in %s; preserve it and use a fresh build directory.\n' "$dest" >&2
        return 1
    fi
}

plump_verify_mgba_build_input() {
    local binary=$1 identity=$2 expected actual
    expected=$(sed -nE 's/^[[:space:]]*static final String MGBA_UNSTRIPPED_INPUT_SHA256 = "([0-9a-f]{64})";$/\1/p' "$identity") || return 1
    if [[ ! "$expected" =~ ^[0-9a-f]{64}$ ]]; then
        printf 'mGBA: missing or ambiguous pre-strip input SHA-256 in %s\n' "$identity" >&2
        return 1
    fi
    actual=$(sha256sum < "$binary") || return 1
    if [[ "${actual%% *}" != "$expected" ]]; then
        printf 'mGBA: build input SHA-256 mismatch: expected %s, actual %s. Candidate: %s. Production input left untouched.\n' \
            "$expected" "${actual%% *}" "$binary" >&2
        return 1
    fi
}

# The host tests use this same exported directory. Verify a cached tree against
# Git's export, including content, symlinks and executable bits, instead of
# accepting it merely because one CMake file happens to exist.
plump_export_checkout() (
    set -euo pipefail
    local name=$1 source=$2 revision=$3 dest=$4 parent stage
    parent=$(dirname -- "$dest")
    mkdir -p -- "$parent"
    stage=$(mktemp -d -- "$parent/.plump-export.XXXXXXXX")
    trap 'rm -rf -- "$stage"' EXIT
    git -C "$source" archive --format=tar "$revision" | tar -xf - -C "$stage" || return 1
    if [[ ! -e "$dest" && ! -L "$dest" ]]; then
        mv -Tn -- "$stage" "$dest" || return 1
        [[ -d "$stage" ]] || return 0
    fi
    if [[ -L "$dest" || ! -d "$dest" ]] || ! git -c core.fileMode=true diff --no-index --no-ext-diff --no-textconv --quiet -- "$stage" "$dest"; then
        printf '%s: generated source directory %s differs from pinned Git export %s; preserve it and use a clean build directory.\n' \
            "$name" "$dest" "$revision" >&2
        return 1
    fi
)

# DS JNI inputs are already stripped. Verify before touching production and
# recheck the copy before atomic publication on the target filesystem.
plump_publish_melonds_input() (
    set -euo pipefail
    local candidate=$1 identity=$2 target=$3 expected actual tmp
    expected=$(sed -nE 's/^[[:space:]]*static final String MELONDS_UNSTRIPPED_INPUT_SHA256 = "([0-9a-f]{64})";$/\1/p' "$identity") || return 1
    if [[ ! "$expected" =~ ^[0-9a-f]{64}$ ]]; then
        printf 'melonDS: missing or ambiguous JNI input pin.\n' >&2; return 1
    fi
    actual=$(sha256sum < "$candidate") || return 1
    if [[ ${actual%% *} != "$expected" ]]; then
        printf 'melonDS: JNI input SHA-256 mismatch: expected %s, actual %s. Production input left untouched.\n' "$expected" "${actual%% *}" >&2
        return 1
    fi
    mkdir -p -- "$(dirname -- "$target")" || return 1
    tmp=$(mktemp -- "$target.tmp.XXXXXXXX") || return 1
    trap 'rm -f -- "$tmp"' EXIT
    install -m 0644 -- "$candidate" "$tmp" || return 1
    actual=$(sha256sum < "$tmp") || return 1
    [[ ${actual%% *} == "$expected" ]] || return 1
    mv -fT -- "$tmp" "$target"
)
