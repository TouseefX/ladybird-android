/*
 * Copyright (c) 2026, the Ladybird developers.
 *
 * SPDX-License-Identifier: BSD-2-Clause
 */

#include "HubConnection.h"
#include "AndroidApplication.h"
#include "RemoteViewAndroid.h"
#include <AK/Hex.h>
#include <LibCore/Environment.h>
#include <LibCore/Process.h>
#include <LibCore/System.h>
#include <LibIPC/Encoder.h>
#include <LibIPC/Transport.h>
#include <sys/socket.h>

namespace Ladybird {

static HubConnection* s_the;

HubConnection::HubConnection(NonnullOwnPtr<IPC::Transport> transport)
    : IPC::ConnectionToServer<HubClientEndpoint, HubServerEndpoint, HubClientDefaults>(*this, move(transport))
{
    s_the = this;
}

HubConnection::~HubConnection()
{
    if (s_the == this)
        s_the = nullptr;
}

HubConnection& HubConnection::the()
{
    VERIFY(s_the);
    return *s_the;
}

HubConnection* HubConnection::the_if_connected()
{
    return s_the;
}

static int s_isolated_launcher_channel = -1;

bool HubConnection::give_isolated_process_launcher(int fd)
{
    if (s_isolated_launcher_channel < 0) {
        (void)Core::System::close(fd);
        return false;
    }
    char byte = 0;
    iovec io { &byte, 1 };
    alignas(cmsghdr) char control[CMSG_SPACE(sizeof(int))] {};
    msghdr message {};
    message.msg_iov = &io;
    message.msg_iovlen = 1;
    message.msg_control = control;
    message.msg_controllen = sizeof(control);
    auto* cmsg = CMSG_FIRSTHDR(&message);
    cmsg->cmsg_level = SOL_SOCKET;
    cmsg->cmsg_type = SCM_RIGHTS;
    cmsg->cmsg_len = CMSG_LEN(sizeof(int));
    memcpy(CMSG_DATA(cmsg), &fd, sizeof(int));
    ssize_t sent;
    do {
        sent = sendmsg(s_isolated_launcher_channel, &message, MSG_NOSIGNAL);
    } while (sent < 0 && errno == EINTR);
    (void)Core::System::close(fd);
    return sent == 1;
}

ErrorOr<NonnullRefPtr<HubConnection>> HubConnection::launch(ByteString const& native_library_directory, Hub::UIInfo const& ui_info, Vector<ByteString> extra_arguments)
{
    auto hub_path = ByteString::formatted("{}/libladybird-hub.so", native_library_directory);

    IPC::MessageBuffer ui_info_buffer;
    IPC::Encoder encoder { ui_info_buffer };
    TRY(encoder.encode(ui_info));

    Vector<ByteString> arguments;
    arguments.append(ByteString::formatted("--ui-info={}", encode_hex(ui_info_buffer.data().span())));
    arguments.append(ByteString::formatted("--ui-pid={}", Core::System::getpid()));
    if (getenv("LADYBIRD_DISABLE_SANDBOX"))
        arguments.append("--disable-sandbox"sv);
    if (getenv("LADYBIRD_FORCE_CPU_PAINTING"))
        arguments.append("--force-cpu-painting"sv);
    arguments.extend(move(extra_arguments));

    Core::ProcessSpawnOptions spawn_options {
        .name = "ladybird-hub"sv,
        .executable = hub_path,
        .die_with_parent = true,
        .arguments = arguments,
    };

    // An app's standard output and error go nowhere, and Rust writes the message of a panic there. Keep what the Hub and
    // its helpers write in a log file in the cache directory instead (adb shell run-as <package> cat cache/ladybird.log).
    // Both append, so that the app can empty the file when it grows too big (LadybirdActivity.trimEngineLog()).
    if (auto const* cache_directory = getenv("XDG_CACHE_HOME")) {
        auto log_path = ByteString::formatted("{}/ladybird.log", cache_directory);
        spawn_options.file_actions.append(Core::FileAction::OpenFile { .path = log_path, .mode = Core::File::OpenMode::Write | Core::File::OpenMode::Truncate | Core::File::OpenMode::Append, .fd = STDOUT_FILENO });
        spawn_options.file_actions.append(Core::FileAction::OpenFile { .path = log_path, .mode = Core::File::OpenMode::Write | Core::File::OpenMode::Append, .fd = STDERR_FILENO });
    }

    auto sockets = TRY(Core::System::socketpair(AF_LOCAL, SOCK_STREAM | SOCK_CLOEXEC, 0));
    spawn_options.inherited_handles.append({ "ipc"sv, sockets[1] });

    // The connections to the isolated processes that the app keeps ready for the Hub's helpers (IsolatedHelperService.kt).
    Optional<Array<Core::SocketHandle, 2>> launcher_sockets;
    if (!getenv("LADYBIRD_DISABLE_SANDBOX")) {
        launcher_sockets = TRY(Core::System::socketpair(AF_LOCAL, SOCK_STREAM | SOCK_CLOEXEC, 0));
        auto launcher_fd = (*launcher_sockets)[1].fd();
        spawn_options.file_actions.append(Core::FileAction::DupFd { .write_fd = launcher_fd, .fd = launcher_fd });
        TRY(Core::Environment::set("LADYBIRD_ISOLATED_LAUNCHERS"sv, ByteString::number(launcher_fd), Core::Environment::Overwrite::Yes));
    }

    auto process = Core::Process::spawn(spawn_options);
    (void)Core::Environment::unset("LADYBIRD_ISOLATED_LAUNCHERS"sv);
    if (process.is_error())
        return process.release_error();
    sockets[1].close();
    if (launcher_sockets.has_value())
        s_isolated_launcher_channel = (*launcher_sockets)[0].release();

    auto transport = TRY(IPC::Transport::adopt_socket(move(sockets[0])));
    auto connection = adopt_ref(*new HubConnection(move(transport)));

    auto state = connection->try_initialize();
    if (state.is_error())
        return Error::from_string_literal("The Hub ended before it answered");
    connection->m_initial_state = state.release_value();
    connection->m_settings_json = connection->m_initial_state.settings_json;
    connection->m_did_initialize = true;
    connection->set_peer_owns_this_process(true);
    connection->async_ui_did_start();
    return connection;
}

void HubConnection::die()
{
    // Every tab lives in the Hub, so there's nothing to show without it. Android restarts the app when it's opened again.
    warnln("Lost the connection to the Hub");
    if (m_did_initialize)
        Core::Process::terminate_immediately(1);
}

void HubConnection::settings_changed(ByteString settings_json, u64)
{
    m_settings_json = move(settings_json);
}

void HubConnection::app_open_url_in_new_tab(URL::URL url, Web::HTML::ActivateTab activate_tab, Optional<u64>, WebView::IsPrivate is_private)
{
    AndroidApplication::open_url_in_new_tab(url.to_string(), activate_tab == Web::HTML::ActivateTab::Yes, is_private == WebView::IsPrivate::Yes);
}

void HubConnection::app_open_view_in_new_tab(u64 view_id, Optional<u64> source_view_id, WebView::IsPrivate, Web::HTML::ActivateTab activate_tab)
{
    if (source_view_id.has_value()) {
        if (auto* source = RemoteViewAndroid::find(*source_view_id)) {
            source->did_request_new_view(view_id, activate_tab);
            return;
        }
    }
    warnln("Hub asked for a tab for view {}, which no tab asked for", view_id);
}

void HubConnection::app_set_clipboard_text(String text, WebView::Application::ClipboardType)
{
    AndroidApplication::set_clipboard_text(text);
}

void HubConnection::app_read_clipboard_text(u64 request_id, WebView::Application::ClipboardType)
{
    async_answer_clipboard_text(request_id, Utf16String::from_utf8(AndroidApplication::clipboard_text()));
}

void HubConnection::app_read_clipboard_item(u64 request_id)
{
    Web::Clipboard::SystemClipboardItem item;
    if (auto text = AndroidApplication::clipboard_text(); !text.is_empty())
        item.system_clipboard_representations.append({ "text/plain"_string, text.to_byte_string() });
    async_answer_clipboard_item(request_id, move(item));
}

// Of what the browser copies, the UI only takes the images it asked for, which have a PNG.
void HubConnection::app_insert_clipboard_item(Web::Clipboard::SystemClipboardItem item)
{
    for (auto const& representation : item.system_clipboard_representations) {
        if (representation.name == "image/png"sv && representation.data.has<ByteString>()) {
            AndroidApplication::did_copy_image(representation.data.get<ByteString>().bytes());
            return;
        }
    }
}

void HubConnection::download_added(Hub::DownloadState download)
{
    AndroidApplication::download_changed(download);
}

void HubConnection::download_updated(Hub::DownloadState download)
{
    AndroidApplication::download_changed(download);
}

void HubConnection::did_upgrade_to_https(String host, bool is_private)
{
    AndroidApplication::did_upgrade_to_https(host, is_private);
}

void HubConnection::media_is_any_playing_change(bool is_any_playing)
{
    AndroidApplication::media_playing_changed(is_any_playing);
}

void HubConnection::media_session_update(Optional<Web::MediaSession::MediaSessionState> state)
{
    AndroidApplication::media_session_changed(state);
}

void HubConnection::translator_detect_language(u64 request_id, Web::TranslationLanguageSample sample)
{
    AndroidApplication::translator_detect_language(request_id, sample);
}

void HubConnection::translator_target_languages(u64 request_id, String source_language, Vector<String> candidates)
{
    AndroidApplication::translator_target_languages(request_id, source_language, candidates);
}

// NB: Android has one kind of model, so there's no higher quality to prefer.
void HubConnection::translator_create_session(u64 session_id, String source_language, String target_language, bool)
{
    AndroidApplication::translator_create_session(session_id, source_language, target_language);
}

void HubConnection::translator_close_session(u64 session_id)
{
    AndroidApplication::translator_close_session(session_id);
}

void HubConnection::translator_translate(u64 request_id, u64 session_id, Web::TranslationUnit unit)
{
    AndroidApplication::translator_translate(request_id, session_id, unit);
}

void HubConnection::translator_open_language_download_settings()
{
    AndroidApplication::translator_open_language_download_settings();
}

void HubConnection::platform_authenticator_verify_user(u64 verification_id, String action)
{
    AndroidApplication::platform_authenticator_verify_user(verification_id, action);
}

void HubConnection::platform_authenticator_cancel_user_verification(u64 verification_id)
{
    AndroidApplication::platform_authenticator_cancel_user_verification(verification_id);
}

void HubConnection::platform_authenticator_save_credentials(ByteString credentials_json)
{
    AndroidApplication::platform_authenticator_save_credentials(credentials_json);
}

void HubConnection::isolated_process_launcher_taken()
{
    AndroidApplication::isolated_process_launcher_taken();
}

void HubConnection::external_url_resolve_handler(u64 request_id, URL::URL url)
{
    AndroidApplication::resolve_external_url_handler(request_id, url.serialize());
}

void HubConnection::external_url_launch(u64 handler_id, u64 request_id, URL::URL url)
{
    AndroidApplication::launch_external_url(handler_id, request_id, url.serialize());
}

void HubConnection::external_url_release_handler(u64 handler_id)
{
    AndroidApplication::release_external_url_handler(handler_id);
}

void HubConnection::view_request_external_url_confirmation(u64 view_id, u64 answer_id, URL::URL url, URL::Origin initiator_origin, String application_name)
{
    auto* view = RemoteViewAndroid::find(view_id);
    if (!view) {
        async_view_answer(view_id, answer_id, false);
        return;
    }
    auto initiator = initiator_origin.is_opaque() ? String {} : initiator_origin.serialize();
    AndroidApplication::request_external_url_confirmation(view_id, answer_id, url.serialize(), initiator, application_name, view->is_private());
}

#define FOR_VIEW(view_id, action)                       \
    do {                                                \
        if (auto* view = RemoteViewAndroid::find(view_id)) \
            view->action;                               \
    } while (0)

void HubConnection::view_install_backing_stores(u64 view_id, u64 page_id, Vector<i32> bitmap_ids, Vector<Gfx::SharedImage> backing_stores)
{
    if (auto* view = RemoteViewAndroid::find(view_id)) {
        view->did_install_backing_stores(page_id, move(bitmap_ids), move(backing_stores));
        return;
    }
    // A view that's gone will never show these, so the front backing store goes straight back.
    if (!bitmap_ids.is_empty())
        async_release_backing_store(page_id, bitmap_ids[0]);
}

void HubConnection::view_add_backing_stores(u64 view_id, Vector<i32> bitmap_ids, Vector<Gfx::SharedImage> backing_stores)
{
    FOR_VIEW(view_id, did_add_backing_stores(move(bitmap_ids), move(backing_stores)));
}

void HubConnection::view_retire_backing_stores(u64 view_id, Vector<i32> bitmap_ids)
{
    FOR_VIEW(view_id, did_retire_backing_stores(move(bitmap_ids)));
}

void HubConnection::view_frame_acquire_fence(u64 view_id, u64 page_id, i32 bitmap_id, IPC::File fence)
{
    if (auto* view = RemoteViewAndroid::find(view_id))
        view->did_receive_frame_acquire_fence(page_id, bitmap_id, move(fence));
}

void HubConnection::view_present_backing_store(u64 view_id, u64 page_id, i32 bitmap_id, Gfx::IntSize size, double device_pixel_ratio)
{
    if (auto* view = RemoteViewAndroid::find(view_id)) {
        view->did_present_backing_store(page_id, bitmap_id, size, device_pixel_ratio);
        return;
    }
    async_release_backing_store(page_id, bitmap_id);
}

void HubConnection::view_accept_presented_backing_store(u64 view_id, i32, Gfx::IntRect)
{
    FOR_VIEW(view_id, did_accept_presented_backing_store());
}

void HubConnection::view_keep_front_backing_store_as_backup(u64 view_id)
{
    FOR_VIEW(view_id, keep_front_backing_store_as_backup());
}

void HubConnection::view_clear_backup_backing_store(u64 view_id)
{
    FOR_VIEW(view_id, clear_backup_backing_store());
}

void HubConnection::view_clear_backing_stores(u64 view_id)
{
    FOR_VIEW(view_id, clear_backing_stores());
}

void HubConnection::view_state_changed(u64 view_id, Hub::ViewState state)
{
    FOR_VIEW(view_id, did_change_state(move(state)));
}

void HubConnection::view_load_start(u64 view_id)
{
    FOR_VIEW(view_id, did_start_loading());
}

void HubConnection::view_load_finish(u64 view_id, URL::URL url)
{
    FOR_VIEW(view_id, did_finish_loading(url));
}

void HubConnection::view_title_change(u64 view_id, Utf16String title)
{
    FOR_VIEW(view_id, did_change_title(title));
}

void HubConnection::view_url_change(u64 view_id, URL::URL url)
{
    FOR_VIEW(view_id, did_change_url(url));
}

void HubConnection::view_loading_state_change(u64, bool)
{
    // view_load_start() and view_load_finish() say the same, with more detail.
}

// NB: The icon's URL and the redirects that led to the page are for a bookmark store that falls back to a site's
//     favicon, as Qt's does. Android's bookmarks keep the icon a page shows.
void HubConnection::view_favicon_change(u64 view_id, Optional<Gfx::ShareableBitmap> favicon, Optional<URL::URL>, Vector<URL::URL>)
{
    FOR_VIEW(view_id, did_change_favicon(favicon));
}

void HubConnection::view_theme_color_change(u64 view_id, Gfx::Color color)
{
    FOR_VIEW(view_id, did_change_theme_color(color));
}

void HubConnection::view_scrolled_to_top_change(u64 view_id, bool scrolled_to_top)
{
    FOR_VIEW(view_id, did_change_scrolled_to_top(scrolled_to_top));
}

void HubConnection::view_autofill_form_change(u64 view_id, Optional<WebView::AutofillFormOfSite> form)
{
    FOR_VIEW(view_id, did_change_autofill_form(form));
}

void HubConnection::view_autofill_form_submit(u64 view_id, WebView::AutofillFormOfSite form)
{
    FOR_VIEW(view_id, did_submit_autofill_form(form));
}

void HubConnection::view_input_method_state_change(u64 view_id)
{
    // The new state arrives in a view_state_changed() right before this.
    FOR_VIEW(view_id, did_change_input_method_state());
}

void HubConnection::view_open_new_view(u64 view_id, u64 new_view_id, Hub::ViewState, Web::HTML::ActivateTab activate_tab, Web::HTML::WebViewHints)
{
    if (auto* view = RemoteViewAndroid::find(view_id)) {
        view->did_request_new_view(new_view_id, activate_tab);
        return;
    }
    async_destroy_view(new_view_id);
}

void HubConnection::view_activate_tab(u64 view_id)
{
    FOR_VIEW(view_id, did_request_activation());
}

void HubConnection::view_close(u64 view_id)
{
    FOR_VIEW(view_id, did_request_close());
}

void HubConnection::view_request_context_menu(u64 view_id, WebView::ContextMenuRequest request)
{
    FOR_VIEW(view_id, did_request_context_menu(request));
}

void HubConnection::view_request_alert(u64 view_id, Utf16String message)
{
    FOR_VIEW(view_id, did_request_alert(message));
}

void HubConnection::view_request_confirm(u64 view_id, Utf16String message)
{
    FOR_VIEW(view_id, did_request_confirm(message));
}

void HubConnection::view_request_prompt(u64 view_id, Utf16String message, Utf16String default_value)
{
    FOR_VIEW(view_id, did_request_prompt(message, default_value));
}

void HubConnection::view_request_select_dropdown(u64 view_id, u64 request_id, Gfx::IntPoint, i32, Vector<Web::HTML::SelectItem> items)
{
    FOR_VIEW(view_id, did_request_select_dropdown(request_id, items));
}

void HubConnection::view_request_file_picker(u64 view_id, Web::HTML::FileFilter accepted_file_types, Web::HTML::AllowMultipleFiles allow_multiple_files)
{
    auto* view = RemoteViewAndroid::find(view_id);
    if (!view) {
        async_view_file_picker_closed(view_id, {});
        return;
    }
    view->did_request_file_picker(accepted_file_types, allow_multiple_files);
}

void HubConnection::view_request_color_picker(u64 view_id, Color current_color)
{
    auto* view = RemoteViewAndroid::find(view_id);
    if (!view) {
        async_view_color_picker_update(view_id, {}, Web::HTML::ColorPickerUpdateState::Closed);
        return;
    }
    view->did_request_color_picker(current_color);
}

void HubConnection::view_request_date_picker(u64 view_id, Utf16String input_type, Utf16String value, Utf16String minimum, Utf16String maximum)
{
    auto* view = RemoteViewAndroid::find(view_id);
    if (!view) {
        async_view_date_picker_closed(view_id, {});
        return;
    }
    view->did_request_date_picker(input_type, value, minimum, maximum);
}

void HubConnection::view_request_permission(u64 view_id, u64 answer_id, WebView::PermissionPromptRequest request)
{
    auto* view = RemoteViewAndroid::find(view_id);
    if (!view) {
        async_view_answer_permission_request(view_id, answer_id, Web::Permissions::PromptOutcome::Cancelled);
        return;
    }
    view->did_request_permission(answer_id, request);
}

void HubConnection::view_cancel_permission_prompt(u64 view_id, WebView::PermissionPromptRequest)
{
    FOR_VIEW(view_id, did_cancel_permission_prompt());
}

// Notifications are Android's, which LadybirdActivity.kt posts and reports on.
void HubConnection::notification_show(u64 id, u64, Optional<u64> replaces, Web::NotificationsAPI::NotificationData data, String attribution, Optional<Gfx::ShareableBitmap> icon)
{
    AndroidApplication::show_notification(id, replaces, data, attribution, icon);
}

void HubConnection::notification_close(u64 id)
{
    AndroidApplication::close_notification(id);
}

void HubConnection::app_focus_view_from_notification(u64 view_id)
{
    FOR_VIEW(view_id, did_request_activation());
}

void HubConnection::app_open_url_in_new_tab_from_notification(URL::URL url, Optional<u64>, WebView::IsPrivate is_private)
{
    AndroidApplication::open_url_in_new_tab(url.to_string(), true, is_private == WebView::IsPrivate::Yes);
}

// Asks the user to let the app use the microphone or the camera, once a site they allowed it starts to capture.
void HubConnection::capture_request_authorization(WebView::CaptureDevice device)
{
    AndroidApplication::request_capture_authorization(device);
}

// The settings page asks to make Ladybird the default browser, which Android's role of the browser decides.
void HubConnection::default_browser_make_default()
{
    AndroidApplication::make_default_browser();
}

// The location comes from Android's LocationManager, which LadybirdActivity.kt asks.
void HubConnection::geolocation_start()
{
    AndroidApplication::geolocation_request(AndroidApplication::GeolocationRequest::Start, 0);
}

void HubConnection::geolocation_request_position(u64 id)
{
    AndroidApplication::geolocation_request(AndroidApplication::GeolocationRequest::Position, id);
}

void HubConnection::geolocation_cancel_position_request(u64 id)
{
    AndroidApplication::geolocation_request(AndroidApplication::GeolocationRequest::CancelPosition, id);
}

void HubConnection::geolocation_start_watching(u64 id)
{
    AndroidApplication::geolocation_request(AndroidApplication::GeolocationRequest::Watch, id);
}

void HubConnection::geolocation_stop_watching(u64 id)
{
    AndroidApplication::geolocation_request(AndroidApplication::GeolocationRequest::StopWatching, id);
}

void HubConnection::view_request_passkey_choice(u64 view_id, u64 answer_id, WebView::PasskeyChoiceKind kind, String rp_id, Vector<Utf16String> options)
{
    auto* view = RemoteViewAndroid::find(view_id);
    if (!view) {
        async_view_answer_passkey_choice(view_id, answer_id, {});
        return;
    }
    view->did_request_passkey_choice(answer_id, kind, rp_id, options);
}

void HubConnection::view_dismiss_passkey_prompt(u64 view_id)
{
    FOR_VIEW(view_id, did_dismiss_passkey_prompt());
}

// The engine has no security keys or phones to sign in with on Android, and the passkeys that the app keeps are confirmed
// with the system's prompt, not a PIN, so these are not asked. Without an answer, the page would wait for one.

void HubConnection::view_request_security_key_prompt(u64 view_id, u64 answer_id, WebView::SecurityKeyPromptKind, String, ByteBuffer)
{
    async_view_answer(view_id, answer_id, false);
}

void HubConnection::view_request_pin(u64 view_id, u64 answer_id, WebView::PinPromptReason, String)
{
    async_view_answer_pin(view_id, answer_id, {});
}

void HubConnection::spell_checker_find_text_replacement(u64 request_id, i64, Utf16String)
{
    async_spell_checker_found_text_replacement(request_id, {});
}

void HubConnection::view_find_in_page(u64 view_id, size_t current_match_index, Optional<size_t> total_match_count)
{
    FOR_VIEW(view_id, did_find_in_page(current_match_index, total_match_count));
}

void HubConnection::view_discard(u64 view_id)
{
    FOR_VIEW(view_id, did_request_discard());
}

void HubConnection::view_web_content_crashed(u64 view_id, WebView::ViewImplementation::WebContentCrashReason)
{
    FOR_VIEW(view_id, did_crash());
}

void HubConnection::view_fullscreen_window(u64 view_id)
{
    FOR_VIEW(view_id, did_request_fullscreen_window());
}

void HubConnection::view_exit_fullscreen_window(u64 view_id)
{
    FOR_VIEW(view_id, did_exit_fullscreen_window());
}

void HubConnection::view_did_take_full_screenshot(u64 view_id, u64 request_id, Optional<ByteString> path)
{
    FOR_VIEW(view_id, did_take_full_screenshot(request_id, path));
}

void HubConnection::view_selected_text(u64 view_id, u64 request_id, Optional<ByteString> text)
{
    FOR_VIEW(view_id, did_receive_selected_text(request_id, text));
}

void HubConnection::view_page_content(u64 view_id, u64 request_id, Optional<URL::URL> url, Optional<URL::URL> manifest_url, String title, String html)
{
    FOR_VIEW(view_id, did_receive_page_content(request_id, url, manifest_url, title, html));
}

}
