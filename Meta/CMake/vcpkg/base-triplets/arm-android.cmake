include(${CMAKE_CURRENT_LIST_DIR}/base.cmake)

set(VCPKG_TARGET_ARCHITECTURE arm)
set(VCPKG_CRT_LINKAGE dynamic)
set(VCPKG_LIBRARY_LINKAGE static)
set(VCPKG_CMAKE_SYSTEM_NAME Android)
set(VCPKG_CMAKE_SYSTEM_VERSION 30)
set(VCPKG_MAKE_BUILD_TRIPLET "--host=arm-linux-androideabi")
# NEON is every arm32 device's SIMD; without it the NDK targets the VFP-only alternative.
set(VCPKG_CMAKE_CONFIGURE_OPTIONS -DANDROID_ABI=armeabi-v7a -DANDROID_ARM_NEON=ON)
