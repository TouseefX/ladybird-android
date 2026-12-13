/*
 * Copyright (c) 2026, the Ladybird developers.
 *
 * SPDX-License-Identifier: BSD-2-Clause
 */

#include <AK/HashMap.h>
#include <AK/ScopeGuard.h>
#include <AK/Time.h>
#include <AK/Vector.h>
#include <LibCore/Notifier.h>
#include <LibCore/System.h>
#include <LibWebView/IsolatedProcessesAndroid.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <sys/socket.h>
#include <sys/wait.h>
#include <unistd.h>

extern char** environ;

namespace WebView::IsolatedProcesses {

// What goes over a launcher's connection, mirrored in UI/Android/src/main/cpp/IsolatedLauncher.cpp. Each message is a
// header and then its payload. A string is its length as a u32 and then its bytes.
enum MessageType : u32 {
    // Hub to launcher: the executable, the arguments, the environment and the descriptor numbers that the helper gets the
    // descriptors that come with the message as, in their order.
    Spawn = 1,
    // Hub to launcher: an i32 signal for the helper.
    Signal = 2,
    // Launcher to Hub: the helper's i32 PID, or a negative errno.
    Spawned = 3,
    // Launcher to Hub: the helper's i32 wait status.
    Exited = 4,
};

struct [[gnu::packed]] MessageHeader {
    u32 type;
    u32 length;
};

static constexpr size_t maximum_descriptors = 64;
static constexpr int spawn_timeout_ms = 10'000;

struct RunningHelper {
    int fd { -1 };
    RefPtr<Core::Notifier> notifier;
};

static Vector<int>& spare_launchers()
{
    static auto* launchers = new Vector<int>;
    return *launchers;
}

static HashMap<pid_t, RunningHelper>& running_helpers()
{
    static auto* helpers = new HashMap<pid_t, RunningHelper>;
    return *helpers;
}

static Function<void()>& launcher_taken_handler()
{
    static auto* handler = new Function<void()>;
    return *handler;
}

static Function<void(pid_t, int)>& exit_handler()
{
    static auto* handler = new Function<void(pid_t, int)>;
    return *handler;
}

static Optional<ErrorOr<void>> terminate(pid_t pid, Core::Process::TerminationMode mode)
{
    auto helper = running_helpers().get(pid);
    if (!helper.has_value())
        return {};
    struct [[gnu::packed]] {
        MessageHeader header;
        i32 signal;
    } message { { Signal, sizeof(i32) }, mode == Core::Process::TerminationMode::Graceful ? SIGTERM : SIGKILL };
    if (::send(helper->fd, &message, sizeof(message), MSG_NOSIGNAL) != static_cast<ssize_t>(sizeof(message)))
        return ErrorOr<void> { Error::from_errno(ESRCH) };
    return ErrorOr<void> {};
}

// A helper that finds no process ready isn't started, so this allows for a phone that is slow to start them, such as
// while the tabs of the last session open.
static constexpr int launcher_wait_ms = 10'000;

// The UI's channel for the connections to the launchers, or -1 when it has none or closed it.
static int channel()
{
    static int s_channel = [] {
        auto const* value = getenv(channel_environment_variable);
        if (!value)
            return -1;
        auto fd = StringView { value, strlen(value) }.to_number<int>();
        (void)unsetenv(channel_environment_variable);
        if (!fd.has_value() || *fd < 0)
            return -1;
        (void)::fcntl(*fd, F_SETFD, FD_CLOEXEC);
        Core::Process::set_terminator_for_processes_started_elsewhere(terminate);
        return *fd;
    }();
    return s_channel;
}

// Takes the connections that the UI sent, waiting for one up to the time.
static void receive_launchers(int timeout_ms)
{
    static bool s_channel_closed = false;
    while (!s_channel_closed) {
        pollfd poll_fd { channel(), POLLIN, 0 };
        auto ready = ::poll(&poll_fd, 1, spare_launchers().is_empty() ? timeout_ms : 0);
        if (ready < 0 && errno == EINTR)
            continue;
        if (ready <= 0)
            return;
        char byte = 0;
        iovec io { &byte, 1 };
        alignas(cmsghdr) char control[CMSG_SPACE(sizeof(int) * 8)] {};
        msghdr message {};
        message.msg_iov = &io;
        message.msg_iovlen = 1;
        message.msg_control = control;
        message.msg_controllen = sizeof(control);
        auto received = ::recvmsg(channel(), &message, MSG_CMSG_CLOEXEC | MSG_DONTWAIT);
        if (received < 0 && (errno == EINTR || errno == EAGAIN))
            continue;
        if (received <= 0) {
            s_channel_closed = true;
            return;
        }
        for (auto* cmsg = CMSG_FIRSTHDR(&message); cmsg; cmsg = CMSG_NXTHDR(&message, cmsg)) {
            if (cmsg->cmsg_level != SOL_SOCKET || cmsg->cmsg_type != SCM_RIGHTS)
                continue;
            auto count = (cmsg->cmsg_len - CMSG_LEN(0)) / sizeof(int);
            auto* fds = reinterpret_cast<int*>(CMSG_DATA(cmsg));
            for (size_t i = 0; i < count; ++i)
                spare_launchers().append(fds[i]);
        }
    }
}

bool are_available()
{
    return channel() >= 0;
}

void set_launcher_taken_handler(Function<void()> handler)
{
    launcher_taken_handler() = move(handler);
}

void set_exit_handler(Function<void(pid_t, int)> handler)
{
    exit_handler() = move(handler);
}

static ErrorOr<void> read_exactly(int fd, void* buffer, size_t size)
{
    auto* bytes = static_cast<u8*>(buffer);
    while (size > 0) {
        pollfd poll_fd { fd, POLLIN, 0 };
        auto ready = ::poll(&poll_fd, 1, spawn_timeout_ms);
        if (ready < 0 && errno == EINTR)
            continue;
        if (ready <= 0)
            return Error::from_errno(ready == 0 ? ETIMEDOUT : errno);
        auto received = ::read(fd, bytes, size);
        if (received < 0 && errno == EINTR)
            continue;
        if (received <= 0)
            return Error::from_errno(received == 0 ? ECONNRESET : errno);
        bytes += received;
        size -= received;
    }
    return {};
}

static void append_u32(ByteBuffer& buffer, u32 value)
{
    buffer.append(&value, sizeof(value));
}

static void append_string(ByteBuffer& buffer, StringView string)
{
    append_u32(buffer, string.length());
    buffer.append(string.bytes());
}

static void helper_ended(pid_t pid, int wait_status)
{
    auto helper = running_helpers().take(pid);
    if (!helper.has_value())
        return;
    helper->notifier->set_enabled(false);
    ::close(helper->fd);
    if (exit_handler())
        exit_handler()(pid, wait_status);
}

static void read_from_launcher(pid_t pid, int fd)
{
    MessageHeader header {};
    auto received = ::recv(fd, &header, sizeof(header), MSG_DONTWAIT | MSG_PEEK);
    if (received < 0 && (errno == EAGAIN || errno == EINTR))
        return;
    // NB: A launcher that went away took its helper with it.
    if (received <= 0) {
        helper_ended(pid, SIGKILL);
        return;
    }
    if (received < static_cast<ssize_t>(sizeof(header)))
        return;
    i32 status = SIGKILL;
    if (read_exactly(fd, &header, sizeof(header)).is_error() || header.type != Exited || header.length != sizeof(i32) || read_exactly(fd, &status, sizeof(status)).is_error()) {
        helper_ended(pid, SIGKILL);
        return;
    }
    helper_ended(pid, status);
}

// A launcher says nothing until it is asked to start a helper, so one that can be read from has ended, as its process
// did. Android ends the isolated processes that wait to be used to free memory, such as while the app is in the
// background.
static bool launcher_has_ended(int fd)
{
    pollfd poll_fd { fd, POLLIN, 0 };
    int ready;
    do {
        ready = ::poll(&poll_fd, 1, 0);
    } while (ready < 0 && errno == EINTR);
    return ready != 0;
}

// Takes the first launcher whose process still runs. The UI makes another process ready for each that is taken, ended
// or not.
static ErrorOr<int> take_live_launcher()
{
    auto deadline = MonotonicTime::now() + AK::Duration::from_milliseconds(launcher_wait_ms);
    while (true) {
        // This waits for one only while there's none, and gives up early once the UI has closed its channel.
        receive_launchers(static_cast<int>(max<i64>(0, (deadline - MonotonicTime::now()).to_milliseconds())));
        if (spare_launchers().is_empty())
            return Error::from_string_literal("No isolated process became ready in time");
        while (!spare_launchers().is_empty()) {
            auto fd = spare_launchers().take_first();
            if (launcher_taken_handler())
                launcher_taken_handler()();
            if (!launcher_has_ended(fd))
                return fd;
            ::close(fd);
        }
        if (MonotonicTime::now() >= deadline)
            return Error::from_string_literal("No isolated process became ready in time");
    }
}

ErrorOr<Core::Process> spawn(Core::ProcessSpawnOptions const& options)
{
    if (channel() < 0)
        return Error::from_errno(ENOSYS);
    auto fd = TRY(take_live_launcher());
    ArmedScopeGuard close_launcher { [&] { ::close(fd); } };

    // The descriptors the helper gets, and the numbers it gets them as.
    Vector<int> descriptors;
    Vector<i32> targets;
    Vector<int> opened;
    ScopeGuard close_opened { [&] {
        for (auto descriptor : opened)
            ::close(descriptor);
    } };
    // As Core::Process::spawn() does: the standard streams that were given, the handles that the helper inherits by name,
    // as the same numbers, and then the file actions.
    auto add_standard_stream = [&](Core::StandardStream const& stream, int target, int null_device_flags) -> ErrorOr<void> {
        switch (stream.kind()) {
        case Core::StandardStream::Kind::Inherited:
            return {};
        case Core::StandardStream::Kind::NullDevice: {
            auto descriptor = TRY(Core::System::open("/dev/null"sv, null_device_flags | O_CLOEXEC));
            opened.append(descriptor);
            descriptors.append(descriptor);
            targets.append(target);
            return {};
        }
        case Core::StandardStream::Kind::Handle:
            descriptors.append(stream.given_handle().fd());
            targets.append(target);
            return {};
        }
        VERIFY_NOT_REACHED();
    };
    TRY(add_standard_stream(options.standard_input, STDIN_FILENO, O_RDONLY));
    TRY(add_standard_stream(options.standard_output, STDOUT_FILENO, O_WRONLY));
    TRY(add_standard_stream(options.standard_error, STDERR_FILENO, O_WRONLY));
    for (auto const& inherited_handle : options.inherited_handles) {
        auto descriptor = inherited_handle.handle().visit([](auto const& handle) { return handle->fd(); });
        descriptors.append(descriptor);
        targets.append(descriptor);
    }
    for (auto const& action : options.file_actions) {
        TRY(action.visit(
            [&](Core::FileAction::DupFd const& dup) -> ErrorOr<void> {
                descriptors.append(dup.write_fd);
                targets.append(dup.fd);
                return {};
            },
            [&](Core::FileAction::OpenFile const& open) -> ErrorOr<void> {
                int flags = O_CLOEXEC;
                if (has_flag(open.mode, Core::File::OpenMode::ReadWrite))
                    flags |= O_RDWR;
                else if (has_flag(open.mode, Core::File::OpenMode::Write))
                    flags |= O_WRONLY;
                auto descriptor = TRY(Core::System::open(open.path, flags, open.permissions));
                opened.append(descriptor);
                descriptors.append(descriptor);
                targets.append(open.fd);
                return {};
            },
            [&](Core::FileAction::CloseFile const&) -> ErrorOr<void> {
                // NB: The launcher gives the helper no descriptor that is not asked for.
                return {};
            }));
    }
    // The helper writes where the Hub writes, as it would if the Hub had started it.
    for (int standard : { STDOUT_FILENO, STDERR_FILENO }) {
        if (!targets.contains_slow(standard)) {
            descriptors.append(standard);
            targets.append(standard);
        }
    }
    if (descriptors.size() > maximum_descriptors)
        return Error::from_errno(EMFILE);

    ByteBuffer payload;
    append_string(payload, options.executable);
    append_u32(payload, options.arguments.size() + 1);
    append_string(payload, options.executable);
    for (auto const& argument : options.arguments)
        append_string(payload, argument);
    // The helper finds its inherited handles through the environment, which names them in place of any table there.
    Vector<StringView> environment;
    if (options.environment.has_value()) {
        for (auto const& variable : *options.environment)
            environment.append(variable);
    } else {
        for (auto** variable = environ; *variable; ++variable)
            environment.append(StringView { *variable, strlen(*variable) });
    }
    Optional<ByteString> inherited_handles_entry;
    if (!options.inherited_handles.is_empty()) {
        environment.remove_all_matching([](auto variable) { return Core::is_inherited_handles_environment_entry(variable); });
        inherited_handles_entry = TRY(Core::inherited_handles_environment_entry(options.inherited_handles));
        environment.append(*inherited_handles_entry);
    }
    append_u32(payload, environment.size());
    for (auto variable : environment)
        append_string(payload, variable);
    append_u32(payload, targets.size());
    for (auto target : targets)
        payload.append(&target, sizeof(target));

    MessageHeader header { Spawn, static_cast<u32>(payload.size()) };
    ByteBuffer message;
    message.append(&header, sizeof(header));
    message.append(payload.bytes());

    iovec io { message.data(), message.size() };
    alignas(cmsghdr) char control[CMSG_SPACE(sizeof(int) * maximum_descriptors)] {};
    msghdr msg {};
    msg.msg_iov = &io;
    msg.msg_iovlen = 1;
    msg.msg_control = control;
    msg.msg_controllen = CMSG_SPACE(sizeof(int) * descriptors.size());
    auto* cmsg = CMSG_FIRSTHDR(&msg);
    cmsg->cmsg_level = SOL_SOCKET;
    cmsg->cmsg_type = SCM_RIGHTS;
    cmsg->cmsg_len = CMSG_LEN(sizeof(int) * descriptors.size());
    memcpy(CMSG_DATA(cmsg), descriptors.data(), sizeof(int) * descriptors.size());

    // NB: The descriptors go with the first byte, so the rest can follow in later writes.
    size_t sent_total = 0;
    while (sent_total < message.size()) {
        ssize_t sent;
        if (sent_total == 0) {
            sent = ::sendmsg(fd, &msg, MSG_NOSIGNAL);
        } else {
            sent = ::send(fd, message.data() + sent_total, message.size() - sent_total, MSG_NOSIGNAL);
        }
        if (sent < 0 && errno == EINTR)
            continue;
        if (sent < 0)
            return Error::from_syscall("sendmsg"sv, errno);
        sent_total += sent;
    }

    MessageHeader reply {};
    i32 pid_or_error = 0;
    TRY(read_exactly(fd, &reply, sizeof(reply)));
    if (reply.type != Spawned || reply.length != sizeof(i32))
        return Error::from_string_literal("The launcher of an isolated process answered with something else");
    TRY(read_exactly(fd, &pid_or_error, sizeof(pid_or_error)));
    if (pid_or_error <= 0)
        return Error::from_errno(pid_or_error < 0 ? -pid_or_error : EINVAL);

    pid_t pid = pid_or_error;
    close_launcher.disarm();
    auto notifier = Core::Notifier::construct(fd, Core::Notifier::Type::Read);
    notifier->on_activation = [pid, fd] { read_from_launcher(pid, fd); };
    running_helpers().set(pid, RunningHelper { fd, move(notifier) });
    return Core::Process::adopt_started_elsewhere(pid);
}

}
