/*
 * Copyright (c) 2026-present, the Ladybird developers.
 *
 * SPDX-License-Identifier: BSD-2-Clause
 */

#include <AK/String.h>
#include <Compositor/Sandbox.h>
#include <Compositor/SandboxPolicy.h>
#include <LibSandbox/Sandbox.h>
#include <LibSandbox/Seccomp.h>

#if defined(USE_FONTCONFIG)
#    include <LibGfx/Font/GlobalFontConfig.h>
#endif

namespace Compositor {

ErrorOr<void> restrict_filesystem(StringView resource_root)
{
    TRY(Sandbox::install_no_new_privileges());
    TRY(Sandbox::configure_runtime());

#if defined(USE_FONTCONFIG)
    // We ask fontconfig how to hint each font that we draw. It reads its configuration files when it starts, and they
    // can be anywhere, so it has to start before the sandbox is in place.
    (void)Gfx::GlobalFontConfig::the();
#endif

    Vector<Sandbox::PathRule> paths;
    auto shared_policy = sandbox_policy(resource_root);
    for (auto const& path : shared_policy.paths)
        TRY(Sandbox::add_path_if_exists(paths, path.path, path.access));
    TRY(Sandbox::add_gpu_driver_paths(paths));

    TRY(Sandbox::restrict_filesystem(paths.span()));
    return {};
}

ErrorOr<void> apply_sandbox(StringView, StringView, [[maybe_unused]] StringView resource_root)
{
#if defined(AK_OS_ANDROID)
    // The file broker covers every thread, so the file system is restricted here, once the GPU's driver has started.
    // The driver and the system's graphics allocator and display service are reached through device files and Binder.
    TRY(Sandbox::install_no_new_privileges());
    TRY(Sandbox::configure_runtime());
    // The graphics allocator of an older phone is reached through HIDL, over /dev/hwbinder, which the first graphics
    // buffer opens. Binder only maps a device into the process that opened it, and once the sandbox is in place the file
    // broker opens files for us, so HIDL then fails to map it and ends the process. Allocate one here to open it first.
    Sandbox::prepare_android_graphics_buffers();
    Sandbox::open_android_binder();
    Vector<Sandbox::PathRule> paths;
    TRY(Sandbox::add_path_if_exists(paths, resource_root, Sandbox::PathRule::Access::ReadOnly));
    TRY(Sandbox::restrict_filesystem_to_android_system(move(paths)));
#endif

    Sandbox::SeccompPolicy policy;
#if defined(AK_OS_ANDROID)
    policy.allow_android_device_operations();
#endif
    policy.allow_readonly_file_opens();
    policy.allow_filesystem_metadata_queries();
    policy.allow_filesystem_writes();
    policy.allow_file_descriptor_operations();
    policy.allow_ipc();
    policy.allow_socket_pairs();
    policy.allow_gpu_device_operations();
    policy.allow_common_runtime();
    policy.allow_executable_memory_mappings();
#if defined(AK_OS_ANDROID)
    // Memory that is writable and executable at once would make code that got into the Compositor easy to run. Android's
    // GPU drivers compile shaders into the GPU's own memory and need none, but one that asked for it, maybe only to start
    // WebGL, gets an error rather than ending the process, which would come back with every page that uses the GPU.
    policy.refuse_writable_executable_memory_mappings();
#else
    // Some GPU drivers allocate writable executable code heaps lazily after
    // context creation, including while handling WebGL commands.
    policy.allow_writable_executable_memory_mappings();
#endif
    TRY(policy.install());

    return {};
}

}
