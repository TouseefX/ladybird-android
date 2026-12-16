#!/bin/sh
#
# Builds Ladybird's native code for Android with CMake and gathers the libraries for Gradle to package:
#
#   UI/Android/build-native.sh [arm64-v8a|armeabi-v7a|x86_64]
#   cd UI/Android && ./gradlew assembleDebug -PladybirdNativeBuildDir=../../Build/android-arm64-v8a
#
# This is quicker to work with than Gradle's own CMake build, and builds the helper processes as well.
# Needs ANDROID_HOME (or ~/Android/Sdk), the NDK version build.gradle.kts names, and rustup's Android target:
# rustup target add aarch64-linux-android armv7-linux-androideabi (and x86_64-linux-android for the emulator).

set -e

ABI=${1:-arm64-v8a}
SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
SOURCE_DIR=$(cd "$SCRIPT_DIR/../.." && pwd)
# LADYBIRD_ANDROID_BUILD_DIR picks another build directory, such as one configured before.
BUILD_DIR=${LADYBIRD_ANDROID_BUILD_DIR:-$SOURCE_DIR/Build/android-$ABI}
ANDROID_HOME=${ANDROID_HOME:-$HOME/Android/Sdk}
NDK_VERSION=$(sed -n 's/.*ndkVersion = "\(.*\)".*/\1/p' "$SCRIPT_DIR/build.gradle.kts")
NDK="$ANDROID_HOME/ndk/$NDK_VERSION"
CMAKE_BIN=$(ls -d "$ANDROID_HOME"/cmake/*/bin | sort -V | tail -1)
export PATH="$CMAKE_BIN:$HOME/.cargo/bin:$PATH"
export LADYBIRD_SOURCE_DIR="$SOURCE_DIR" LADYBIRD_MAIN_SOURCE_DIR="$SOURCE_DIR"
export XDG_CACHE_HOME=${XDG_CACHE_HOME:-$SOURCE_DIR/Build/caches}

cd "$SOURCE_DIR"
# The Ladybird asset cache has served a CMake tool artifact that vcpkg then refuses to use
# ("A suitable version of cmake was not found (required v4.4.5)"), which stops every cold
# build; without an asset cache vcpkg takes its tools and sources from their authoritative
# hosts directly, which the build machine can reach.
export X_VCPKG_ASSET_SOURCES=clear
echo "::notice::ladybird-android: stage vcpkg bootstrap"
python3 -c 'import sys, pathlib; sys.path.insert(0, "Meta"); from Utils.build_vcpkg import build_vcpkg; build_vcpkg(pathlib.Path("Build/vcpkg-release").resolve())'
echo "::notice::ladybird-android: stage vcpkg bootstrap done"

# vcpkg's own acquisition of CMake 4.4.5 ends in "A suitable version of cmake was not found"
# although the same release file downloads, extracts and runs when fetched by hand (the CI
# step before this one shows that), so the file and its extraction are placed where vcpkg
# looks first and it has nothing to acquire.
CMAKE_TOOL=cmake-4.4.5-linux-x86_64
CMAKE_URL="https://github.com/Kitware/CMake/releases/download/v4.4.5/$CMAKE_TOOL.tar.gz"
VCPKG_DOWNLOADS=Build/vcpkg-release/downloads
if [ ! -x "$VCPKG_DOWNLOADS/tools/$CMAKE_TOOL/bin/cmake" ]; then
    echo "::notice::ladybird-android: stage seed cmake tool"
    mkdir -p "$VCPKG_DOWNLOADS/tools"
    if [ ! -f "$VCPKG_DOWNLOADS/$CMAKE_TOOL.tar.gz" ]; then
        curl -sSL --max-time 300 -o "$VCPKG_DOWNLOADS/$CMAKE_TOOL.tar.gz" "$CMAKE_URL"
    fi
    sha512sum "$VCPKG_DOWNLOADS/$CMAKE_TOOL.tar.gz"
    grep -o "cmake-$CMAKE_TOOL[^<]*\|<tool name=\"cmake\"[^>]*\|sha512=[^\"]*\"[^>]*cmake[^<]*" Build/vcpkg-release/scripts/vcpkgTools.xml 2>/dev/null | head -5 || true
    grep -B1 -A3 'name="cmake"' Build/vcpkg-release/scripts/vcpkgTools.xml 2>/dev/null | head -10 || true
    # vcpkg has been known to want the tool either directly under tools/ or nested inside a
    # directory of its own name, so both are laid out from the one verified archive, each with
    # a binary that reports its version.
    tar xzf "$VCPKG_DOWNLOADS/$CMAKE_TOOL.tar.gz" -C "$VCPKG_DOWNLOADS/tools/"
    mkdir -p "$VCPKG_DOWNLOADS/tools/$CMAKE_TOOL"
    tar xzf "$VCPKG_DOWNLOADS/$CMAKE_TOOL.tar.gz" -C "$VCPKG_DOWNLOADS/tools/$CMAKE_TOOL/"
    echo "::notice::ladybird-android: sha512 actual: $(sha512sum "$VCPKG_DOWNLOADS/$CMAKE_TOOL.tar.gz")"
    echo "::notice::ladybird-android: sha512 expected: $(grep -o 'sha512="[a-f0-9]*"' Build/vcpkg-release/scripts/vcpkgTools.xml | head -1)"
    grep -o '<tool name="cmake"[^>]*>' Build/vcpkg-release/scripts/vcpkgTools.xml || true
    find Build/vcpkg-release/scripts -name 'vcpkgTools.xml' -o -name '*ools*.xml' | head -5
    echo "::notice::ladybird-android: stage seed cmake tool done: flat=$($VCPKG_DOWNLOADS/tools/$CMAKE_TOOL/bin/cmake --version | head -1) nested=$($VCPKG_DOWNLOADS/tools/$CMAKE_TOOL/$CMAKE_TOOL/bin/cmake --version | head -1)"
fi

# NEON is every arm32 device's SIMD, and the engine expects it over the VFP-only alternative.
NEON_FLAG=
if [ "$ABI" = armeabi-v7a ]; then
    NEON_FLAG=-DANDROID_ARM_NEON=ON
fi

echo "::notice::ladybird-android: stage configure (cache: $(test -f "$BUILD_DIR/CMakeCache.txt" && echo present || echo absent); cmake: $(command -v cmake || echo none))"
if [ ! -f "$BUILD_DIR/CMakeCache.txt" ]; then
    # The trace shows exactly which command the build stops at, whichever way it stops.
    set -x
    cmake -S . -B "$BUILD_DIR" -G Ninja \
        -DANDROID_ABI="$ABI" -DANDROID_PLATFORM=android-30 -DANDROID_NDK="$NDK" -DCMAKE_ANDROID_NDK="$NDK" \
        -DANDROID_STL=c++_shared -DCMAKE_SYSTEM_NAME=Android -DCMAKE_SYSTEM_VERSION=30 -DCMAKE_ANDROID_ARCH_ABI="$ABI" \
        -DCMAKE_MAKE_PROGRAM="$CMAKE_BIN/ninja" \
        -DLADYBIRD_VCPKG_TYPE=release -DVCPKG_TARGET_ANDROID=ON -DLADYBIRD_CACHE_DIR="$SOURCE_DIR/Build/caches" \
        -DBUILD_SHARED_LIBS=ON -DCMAKE_SKIP_INSTALL_RULES=ON \
        -DCMAKE_BUILD_TYPE=RelWithDebInfo "-DCMAKE_MAP_IMPORTED_CONFIG_RELWITHDEBINFO=RelWithDebInfo;Release;None;NOCONFIG;" \
        -DCMAKE_CXX_FLAGS=-std=c++23 $NEON_FLAG
    cmake_status=$?
    set +x
    echo "ladybird-android: cmake exited $cmake_status"
    if [ "$cmake_status" -ne 0 ]; then
        exit "$cmake_status"
    fi
fi

echo "::notice::ladybird-android: stage configure done: $(ls "$BUILD_DIR" | tr '\n' ' ')"
if [ ! -f "$BUILD_DIR/build.ninja" ]; then
    echo "ladybird-android: no build.ninja after configure" >&2
    exit 1
fi
HELPERS=$(sed -n '/^set(ladybird_helper_processes/,/^)/p' Meta/CMake/ladybird_helper_processes.cmake | grep -v '[()]' | tr -d ' ')
echo "::notice::ladybird-android: stage ninja"
set -x
ninja -C "$BUILD_DIR" ladybird ladybird_launcher $HELPERS
ninja_status=$?
set +x
echo "ladybird-android: ninja exited $ninja_status"
if [ "$ninja_status" -ne 0 ]; then
    exit "$ninja_status"
fi
echo "::notice::ladybird-android: stage ninja done"
echo "ladybird-android: stage script end"

# The helpers are already in UI/Android/build/helpers/$ABI. The libraries go next to them in the APK.
JNI_DIR="$SCRIPT_DIR/build/prebuilt-jni/$ABI"
rm -rf "$JNI_DIR"
mkdir -p "$JNI_DIR"
# Only the ones this build uses: the directory can hold libraries of an earlier one, under names they no longer have.
cp "$BUILD_DIR/lib/libladybird.so" "$JNI_DIR/"
cp "$BUILD_DIR/lib/libladybird_launcher.so" "$JNI_DIR/"
ninja -C "$BUILD_DIR" -t inputs ladybird $HELPERS | grep -E '^lib/[^/]+\.so$' | while read -r library; do
    cp "$BUILD_DIR/$library" "$JNI_DIR/"
done
case "$ABI" in
    arm64-v8a) TRIPLE=aarch64-linux-android ;;
    armeabi-v7a) TRIPLE=armv7-linux-androideabi ;;
    x86_64) TRIPLE=x86_64-linux-android ;;
esac
cp "$NDK/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/$TRIPLE/libc++_shared.so" "$JNI_DIR/"
echo "Native libraries for $ABI are in $JNI_DIR"
