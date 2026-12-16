#!/bin/sh
# Syntax-checks translation units for a 32-bit ARM target with zig's clang, which stands in for the NDK here:
#   Meta/SyntaxCheck/check.sh [file.cpp ...]
# The generated headers of a CMake build (AK/Debug.h, the per-library Export.h, LibGC's RustFFI.h from cbindgen) are
# stubbed into Build/syntax32 with every macro off or empty, or pattern-matched out of the sources; none of them change
# how a file parses for a target's word size.
# zig comes from `pip install ziglang`, or from $ZIG. Exit status is non-zero if any file had an error.
set -u
cd "$(dirname "$0")/../.."
ZIG=${ZIG:-$HOME/.local/lib/python3.11/site-packages/ziglang/zig}
TARGET=${TARGET:-arm-linux-musleabihf}

mkdir -p Build/syntax32/AK
sed 's/^# *cmakedefine01 \(.*\)$/#define \1 0/' AK/Debug.h.in > Build/syntax32/AK/Debug.h
sed 's/^# *cmakedefine01 \(.*\)$/#define \1 0/; s/^# *cmakedefine \(.*\)$/#define \1/' AK/Backtrace.h.in > Build/syntax32/AK/Backtrace.h
# Every <dir>/Export.h the sources include, with every export macro empty and every feature macro off.
grep -rhoE "#include <[^>]*Export\.h>" --include="*.h" --include="*.cpp" AK/ Libraries/ Services/ UI/ 2>/dev/null \
    | sed 's/^#include <//; s/>$//' | sort -u | while read -r header; do
        mkdir -p "Build/syntax32/$(dirname "$header")"
        { echo "#pragma once"
          grep -rhoE "\b[A-Z][A-Z0-9_]*_API\b" --include="*.h" --include="*.cpp" AK/ Libraries/ Services/ UI/ 2>/dev/null | sort -u | sed 's/^/#define /; s/$/ /'
        } > "Build/syntax32/$header"
    done
# LibGC's RustFFI.h, which cbindgen makes where cargo runs.
python3 Meta/SyntaxCheck/gen_rustffi.py
# LibJS's Embedding/ABI.h, which cbindgen makes from the embedding module. Only the vocabulary types the C++ facade
# converts to and from are stubbed here; the js_* declarations are for code outside LibJS, which these checks don't
# reach. Layout.h, which the rest of LibJS includes, describes the Rust runtime's field offsets and is left to the
# builds of a real target.
mkdir -p Build/syntax32/LibJS/Embedding
cat > Build/syntax32/LibJS/Embedding/ABI.h <<'EOF'
/* Stub of the generated LibJS/Embedding/ABI.h for the local syntax checks; see Meta/SyntaxCheck/check.sh. */
#ifndef LIBJS_EMBEDDING_ABI_H
#define LIBJS_EMBEDDING_ABI_H
#include <LibGC/CAPI.h>
#include <LibJS/HostObjectABI.h>
#include <stddef.h>
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif
typedef size_t JSOwnedUtf16String;
typedef struct JSUtf16View {
    void const* data;
    size_t length_in_code_units;
    bool has_latin1_storage;
    bool is_ascii;
} JSUtf16View;
#ifdef __cplusplus
}
#endif
#endif
EOF

FLAGS="-target $TARGET -std=c++23 -fforce-enable-int128 -fsyntax-only -w \
    -I Build/syntax32 -I . -I Libraries -I Services"
[ $# -gt 0 ] || set -- Libraries/LibGC/*.cpp
bad=0
total=0
for file in "$@"; do
    total=$((total + 1))
    out=$("$ZIG" c++ $FLAGS "$file" 2>&1)
    # zig occasionally fails to move its object into the cache after a clean compile; diagnostics are what count.
    errors=$(printf '%s' "$out" | grep "error:" | grep -v "failed to rename")
    if [ -n "$errors" ]; then
        bad=$((bad + 1))
        printf '%s\n' "$errors" | sed "s|^|$file: |" | head -20
    fi
done
echo "checked $total files for $TARGET, $bad with errors"
[ "$bad" -eq 0 ]
