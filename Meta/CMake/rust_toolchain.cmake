include_guard(GLOBAL)

include("${CMAKE_CURRENT_LIST_DIR}/vcpkg/base-triplets/lld-version.cmake")

# Detect the Rust toolchain.
find_program(RUST_CARGO cargo REQUIRED)
find_program(RUST_RUSTC rustc REQUIRED)

if (NOT DEFINED RUSTC_WRAPPER)
    set(RUSTC_WRAPPER "$ENV{RUSTC_WRAPPER}" CACHE FILEPATH "Path to a rustc wrapper program, e.g. sccache")
endif()
if (NOT RUSTC_WRAPPER)
    find_program(SCCACHE_PROGRAM sccache)
    if (SCCACHE_PROGRAM)
        set(RUSTC_WRAPPER "${SCCACHE_PROGRAM}" CACHE FILEPATH "Path to a rustc wrapper program, e.g. sccache" FORCE)
    endif()
endif()

if (ANDROID)
    # Android is always cross-compiled, so the crates are built for the ABI the NDK targets rather than for the host.
    if (ANDROID_ABI STREQUAL "arm64-v8a")
        set(android_rust_triple "aarch64-linux-android")
    elseif (ANDROID_ABI STREQUAL "x86_64")
        set(android_rust_triple "x86_64-linux-android")
    elseif (ANDROID_ABI STREQUAL "armeabi-v7a")
        set(android_rust_triple "armv7-linux-androideabi")
    elseif (ANDROID_ABI STREQUAL "x86")
        set(android_rust_triple "i686-linux-android")
    else()
        message(FATAL_ERROR "No Rust target triple is known for the Android ABI '${ANDROID_ABI}'")
    endif()
    set(RUST_TARGET_TRIPLE "${android_rust_triple}" CACHE INTERNAL "Rust target triple")

    # The NDK's clang only targets Android when it is given --target, which CMake keeps in its flags rather than in
    # CMAKE_C_COMPILER. Cargo and the cc crate use the compiler as a plain program, so give them the NDK's wrappers
    # that carry the target and API level themselves.
    if (ANDROID_PLATFORM_LEVEL)
        set(android_api_level "${ANDROID_PLATFORM_LEVEL}")
    else()
        set(android_api_level "${CMAKE_SYSTEM_VERSION}")
    endif()
    string(REPLACE "armv7-linux-androideabi" "armv7a-linux-androideabi" android_clang_prefix "${android_rust_triple}")
    set(RUST_ANDROID_C_COMPILER "${ANDROID_TOOLCHAIN_ROOT}/bin/${android_clang_prefix}${android_api_level}-clang")
    set(RUST_ANDROID_CXX_COMPILER "${ANDROID_TOOLCHAIN_ROOT}/bin/${android_clang_prefix}${android_api_level}-clang++")
    if (NOT EXISTS "${RUST_ANDROID_C_COMPILER}")
        message(FATAL_ERROR "The NDK has no compiler wrapper at ${RUST_ANDROID_C_COMPILER}")
    endif()
elseif (NOT DEFINED CACHE{RUST_TARGET_TRIPLE})
    execute_process(COMMAND "${RUST_RUSTC}" -vV OUTPUT_VARIABLE rustc_verbose)
    string(REGEX MATCH "host: ([^\n]+)" _ "${rustc_verbose}")
    string(STRIP "${CMAKE_MATCH_1}" host_triple)
    set(RUST_TARGET_TRIPLE "${host_triple}" CACHE INTERNAL "Rust target triple")
endif()

function(rust_check_linker_plugin_lto result_var reason_var)
    set(${result_var} FALSE PARENT_SCOPE)

    execute_process(
        COMMAND "${RUST_RUSTC}" -vV
        OUTPUT_VARIABLE rustc_verbose
        WORKING_DIRECTORY "${CMAKE_BINARY_DIR}"
    )
    if (NOT rustc_verbose MATCHES "LLVM version: ([0-9]+)")
        set(${reason_var} "rustc does not name its LLVM version" PARENT_SCOPE)
        return()
    endif()
    set(rustc_llvm_version "${CMAKE_MATCH_1}")

    # CMake identifies the linker once for a build directory, so this asks the compiler about the one selected now.
    set(linker_option "")
    if (LAGOM_USE_LINKER)
        set(linker_option "-fuse-ld=${LAGOM_USE_LINKER}")
    endif()
    ladybird_lld_version("${CMAKE_CXX_COMPILER}" "${linker_option}" lld_version)
    if (NOT lld_version)
        set(${reason_var} "the linker is not LLD" PARENT_SCOPE)
        return()
    endif()
    if (lld_version VERSION_LESS rustc_llvm_version)
        set(${reason_var}
            "LLD ${lld_version} is older than LLVM ${rustc_llvm_version}, which rustc is built on"
            PARENT_SCOPE)
        return()
    endif()

    set(${result_var} TRUE PARENT_SCOPE)
endfunction()
