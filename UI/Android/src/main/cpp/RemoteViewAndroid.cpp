/*
 * Copyright (c) 2026, the Ladybird developers.
 *
 * SPDX-License-Identifier: BSD-2-Clause
 */

#include "RemoteViewAndroid.h"
#include "HubConnection.h"
#include "HardwareBufferReader.h"
#include "JNIHelpers.h"
#include <AK/HashMap.h>
#include <LibCore/Resource.h>
#include <LibGfx/Bitmap.h>
#include <LibGfx/SharedImageBuffer.h>
#include <LibGfx/SystemTheme.h>
#include <LibURL/Parser.h>
#include <LibWebView/URL.h>
#include <android/native_window.h>
#include <string.h>
#include <sys/system_properties.h>
#include <stdarg.h>

namespace Ladybird {

static HashMap<u64, RemoteViewAndroid*> s_views;

static struct {
    jmethodID invalidate_layout;
    jmethodID on_load_start;
    jmethodID on_load_finish;
    jmethodID on_url_change;
    jmethodID on_title_change;
    jmethodID on_favicon_change;
    jmethodID on_navigation_buttons_state_changed;
    jmethodID on_theme_color_change;
    jmethodID on_scrolled_to_top_change;
    jmethodID on_focused_editable_change;
    jmethodID on_autofill_form;
    jmethodID on_no_autofill_form;
    jmethodID on_new_web_view;
    jmethodID on_close;
    jmethodID on_activate_tab;
    jmethodID on_context_menu;
    jmethodID on_request_alert;
    jmethodID on_request_confirm;
    jmethodID on_request_prompt;
    jmethodID on_request_select_dropdown;
    jmethodID on_request_file_picker;
    jmethodID on_request_color_picker;
    jmethodID on_request_date_picker;
    jmethodID on_request_permission;
    jmethodID on_cancel_permission_prompt;
    jmethodID on_request_passkey_choice;
    jmethodID on_dismiss_passkey_prompt;
    jmethodID on_web_content_crashed;
    jmethodID on_discard_requested;
    jmethodID on_find_in_page;
    jmethodID on_fullscreen_window;
    jmethodID on_full_screenshot;
    jmethodID on_selected_text;
    jmethodID on_page_content;
    jmethodID on_translation_state_change;
} s_methods;

void RemoteViewAndroid::cache_java_methods(JNIEnv* env, jclass clazz)
{
    auto get = [&](char const* name, char const* signature) {
        auto method = env->GetMethodID(clazz, name, signature);
        if (!method) {
            warnln("WebViewImplementation: missing Java method {} {}", name, signature);
            VERIFY_NOT_REACHED();
        }
        return method;
    };

    s_methods.invalidate_layout = get("invalidateLayout", "()V");
    s_methods.on_load_start = get("onLoadStart", "(Ljava/lang/String;Z)V");
    s_methods.on_load_finish = get("onLoadFinish", "(Ljava/lang/String;Z)V");
    s_methods.on_url_change = get("onUrlChange", "(Ljava/lang/String;)V");
    s_methods.on_title_change = get("onTitleChange", "(Ljava/lang/String;)V");
    s_methods.on_favicon_change = get("onFaviconChange", "([III)V");
    s_methods.on_navigation_buttons_state_changed = get("onNavigationButtonsStateChanged", "(ZZ)V");
    s_methods.on_theme_color_change = get("onThemeColorChange", "(I)V");
    s_methods.on_scrolled_to_top_change = get("onScrolledToTopChange", "(Z)V");
    s_methods.on_focused_editable_change = get("onFocusedEditableChange", "(ZLjava/lang/String;)V");
    s_methods.on_autofill_form = get("onAutofillForm", "(JJLjava/lang/String;Ljava/lang/String;[J[Ljava/lang/String;[IIZ)V");
    s_methods.on_no_autofill_form = get("onNoAutofillForm", "()V");
    s_methods.on_new_web_view = get("onNewWebView", "(ZJ)Ljava/lang/String;");
    s_methods.on_close = get("onClose", "()V");
    s_methods.on_activate_tab = get("onActivateTab", "()V");
    s_methods.on_context_menu = get("onContextMenu", "(ILjava/lang/String;IIZ)V");
    s_methods.on_request_alert = get("onRequestAlert", "(Ljava/lang/String;)V");
    s_methods.on_request_confirm = get("onRequestConfirm", "(Ljava/lang/String;)V");
    s_methods.on_request_prompt = get("onRequestPrompt", "(Ljava/lang/String;Ljava/lang/String;)V");
    s_methods.on_request_select_dropdown = get("onRequestSelectDropdown", "([Ljava/lang/String;[I[ZI)V");
    s_methods.on_request_file_picker = get("onRequestFilePicker", "([Ljava/lang/String;Z)V");
    s_methods.on_request_color_picker = get("onRequestColorPicker", "(I)V");
    s_methods.on_request_date_picker = get("onRequestDatePicker", "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V");
    s_methods.on_request_permission = get("onRequestPermission", "(JILjava/lang/String;Z)V");
    s_methods.on_cancel_permission_prompt = get("onCancelPermissionPrompt", "()V");
    s_methods.on_request_passkey_choice = get("onRequestPasskeyChoice", "(JILjava/lang/String;[Ljava/lang/String;)V");
    s_methods.on_dismiss_passkey_prompt = get("onDismissPasskeyPrompt", "()V");
    s_methods.on_web_content_crashed = get("onWebContentCrashed", "()V");
    s_methods.on_discard_requested = get("onDiscardRequested", "()V");
    s_methods.on_find_in_page = get("onFindInPageResult", "(II)V");
    s_methods.on_fullscreen_window = get("onFullscreenWindow", "(Z)V");
    s_methods.on_full_screenshot = get("onFullScreenshot", "(JLjava/lang/String;)V");
    s_methods.on_selected_text = get("onSelectedText", "(JLjava/lang/String;)V");
    s_methods.on_translation_state_change = get("onTranslationStateChange", "(ZZ[Ljava/lang/String;[Z[ZLjava/lang/String;)V");
    s_methods.on_page_content = get("onPageContent", "(JLjava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V");
}

RemoteViewAndroid* RemoteViewAndroid::find(u64 view_id)
{
    return s_views.get(view_id).value_or(nullptr);
}

// Whether pages get the dark system colors and prefers-color-scheme, which follows the app's own dark mode.
static bool s_websites_prefer_dark { false };

static Core::AnonymousBuffer load_system_theme()
{
    auto theme_ini = Core::Resource::load_from_uri(s_websites_prefer_dark ? "resource://themes/Dark.ini"sv : "resource://themes/Default.ini"sv);
    if (theme_ini.is_error()) {
        warnln("Unable to load the system theme: {}", theme_ini.error());
        return {};
    }
    auto theme = Gfx::load_system_theme(theme_ini.value()->filesystem_path().to_byte_string());
    if (theme.is_error()) {
        warnln("Unable to load the system theme: {}", theme.error());
        return {};
    }
    return theme.release_value();
}

void RemoteViewAndroid::set_websites_prefer_dark(bool prefer_dark)
{
    if (s_websites_prefer_dark == prefer_dark)
        return;
    s_websites_prefer_dark = prefer_dark;
    auto* hub = HubConnection::the_if_connected();
    if (!hub)
        return;
    for (auto view_id : s_views.keys()) {
        hub->async_view_set_system_theme(view_id, load_system_theme());
        hub->async_view_set_page_background_color_to_system_canvas(view_id, prefer_dark);
        hub->async_view_update_interface_color_scheme(view_id);
    }
}

// NB: Setting debug.ladybird.frames to "copied" has every frame copied into the window, to compare the two.
static bool presents_hardware_buffers()
{
    static bool const presents = [] {
        char value[PROP_VALUE_MAX] {};
        __system_property_get("debug.ladybird.frames", value);
        return StringView { value, strlen(value) } != "copied"sv;
    }();
    return presents;
}

RemoteViewAndroid::RemoteViewAndroid(jobject java_instance, WebView::IsPrivate is_private, Optional<u64> existing_view_id, double device_pixel_ratio, double refresh_rate)
    : m_java_instance(java_instance)
    , m_is_private(is_private)
    , m_device_pixel_ratio(device_pixel_ratio)
    , m_surface_control_presenter([this](auto buffer) { did_stop_showing(buffer); })
{
    auto& hub = HubConnection::the();
    if (existing_view_id.has_value()) {
        m_view_id = *existing_view_id;
        m_state = hub.view_description(m_view_id);
    } else {
        auto view = hub.create_view({
            .is_private = is_private,
            .device_pixel_ratio = device_pixel_ratio,
            .maximum_frames_per_second = refresh_rate,
            .display_id = {},
            .high_dynamic_range_headroom = {},
            .system_theme = load_system_theme(),
            .screen_rects = {},
            .owner_view_id = {},
            .websites_prefer_dark = s_websites_prefer_dark,
            .is_tab = true,
        });
        m_view_id = view.view_id();
        m_state = view.take_state();
    }
    s_views.set(m_view_id, this);

    // Frames that the GPU paints are shown in the GPU's memory, as the Compositor shares them. Others are copied out of
    // shared memory into the tab's Surface.
    hub.async_view_set_presents_from_cpu_memory(m_view_id, !presents_hardware_buffers());
    hub.async_view_set_current_tab_of_window(m_view_id, true);
}

RemoteViewAndroid::~RemoteViewAndroid()
{
    s_views.remove(m_view_id);
    if (m_window)
        ANativeWindow_release(m_window);
    if (auto* hub = HubConnection::the_if_connected())
        hub->async_destroy_view(m_view_id);
    JavaEnvironment env(global_vm);
    env.get()->DeleteGlobalRef(m_java_instance);
}

void RemoteViewAndroid::call_java(jmethodID method, ...) const
{
    JavaEnvironment env(global_vm);
    va_list arguments;
    va_start(arguments, method);
    env.get()->CallVoidMethodV(m_java_instance, method, arguments);
    va_end(arguments);
}

void RemoteViewAndroid::call_java_with_string(jmethodID method, StringView string) const
{
    JavaEnvironment env(global_vm);
    auto jstr = env.jstring_from_ak_string(String::from_utf8_with_replacement_character(string));
    env.get()->CallVoidMethod(m_java_instance, method, jstr);
    env.get()->DeleteLocalRef(jstr);
}

// Kotlin -> Hub

void RemoteViewAndroid::load(StringView url_string)
{
    auto url = URL::Parser::basic_parse(url_string);
    if (!url.has_value()) {
        warnln("Not a URL: {}", url_string);
        return;
    }
    HubConnection::the().async_view_load(m_view_id, *url, Web::Bindings::NavigationHistoryBehavior::Auto);
}

void RemoteViewAndroid::load_html(String const& html)
{
    HubConnection::the().async_view_load_html(m_view_id, html.to_byte_string());
}

void RemoteViewAndroid::reload()
{
    HubConnection::the().async_view_reload(m_view_id, WebView::BypassCache::No);
}

void RemoteViewAndroid::stop_loading()
{
    HubConnection::the().async_view_stop_loading(m_view_id);
}

void RemoteViewAndroid::traverse_history(int delta)
{
    HubConnection::the().async_view_traverse_the_history_by_delta(m_view_id, delta);
}

void RemoteViewAndroid::zoom(int direction)
{
    auto& hub = HubConnection::the();
    if (direction > 0)
        hub.async_view_zoom_in(m_view_id);
    else if (direction < 0)
        hub.async_view_zoom_out(m_view_id);
    else
        hub.async_view_reset_zoom(m_view_id);
}

void RemoteViewAndroid::pinch(float focus_x, float focus_y, float scale_delta, bool continues_gesture)
{
    Web::PinchEvent event {
        .position = Gfx::IntPoint { static_cast<int>(focus_x), static_cast<int>(focus_y) }.to_type<Web::DevicePixels>(),
        .scale_delta = scale_delta,
        .continues_gesture = continues_gesture,
    };
    HubConnection::the().async_view_enqueue_pinch_event(m_view_id, event);
}

void RemoteViewAndroid::find_in_page(Utf16String const& query)
{
    HubConnection::the().async_view_find_in_page(m_view_id, query, CaseSensitivity::CaseInsensitive);
}

void RemoteViewAndroid::find_in_page_next()
{
    HubConnection::the().async_view_find_in_page_next_match(m_view_id);
}

void RemoteViewAndroid::find_in_page_previous()
{
    HubConnection::the().async_view_find_in_page_previous_match(m_view_id);
}

void RemoteViewAndroid::find_in_page_end()
{
    HubConnection::the().async_view_find_in_page_end(m_view_id);
}

void RemoteViewAndroid::set_is_fullscreen(bool is_fullscreen)
{
    HubConnection::the().async_view_set_is_fullscreen(m_view_id, is_fullscreen ? Web::ViewportIsFullscreen::Yes : Web::ViewportIsFullscreen::No);
}

void RemoteViewAndroid::deny_fullscreen_window()
{
    HubConnection::the().async_view_deny_fullscreen_window(m_view_id);
}

void RemoteViewAndroid::exit_fullscreen()
{
    HubConnection::the().async_view_exit_fullscreen(m_view_id);
}

void RemoteViewAndroid::take_full_screenshot(u64 request_id)
{
    HubConnection::the().async_view_take_full_screenshot(m_view_id, request_id);
}

void RemoteViewAndroid::request_selected_text(u64 request_id)
{
    HubConnection::the().async_view_request_selected_text(m_view_id, request_id);
}

void RemoteViewAndroid::alert_closed()
{
    HubConnection::the().async_view_alert_closed(m_view_id);
}

void RemoteViewAndroid::confirm_closed(bool accepted)
{
    HubConnection::the().async_view_confirm_closed(m_view_id, accepted);
}

void RemoteViewAndroid::prompt_closed(Optional<Utf16String> response)
{
    HubConnection::the().async_view_prompt_closed(m_view_id, move(response));
}

void RemoteViewAndroid::select_dropdown_closed(Optional<u32> item_id)
{
    HubConnection::the().async_view_select_dropdown_closed(m_view_id, m_select_dropdown_request_id, item_id);
}

void RemoteViewAndroid::file_picker_closed(Vector<Web::HTML::SelectedFile> files)
{
    HubConnection::the().async_view_file_picker_closed(m_view_id, move(files));
}

void RemoteViewAndroid::color_picker_update(Color color)
{
    HubConnection::the().async_view_color_picker_update(m_view_id, color, Web::HTML::ColorPickerUpdateState::Update);
}

void RemoteViewAndroid::color_picker_closed(Optional<Color> color)
{
    HubConnection::the().async_view_color_picker_update(m_view_id, color, Web::HTML::ColorPickerUpdateState::Closed);
}

void RemoteViewAndroid::date_picker_closed(Optional<Utf16String> value)
{
    HubConnection::the().async_view_date_picker_closed(m_view_id, move(value));
}

void RemoteViewAndroid::answer_passkey_choice(u64 answer_id, Optional<u32> index)
{
    HubConnection::the().async_view_answer_passkey_choice(m_view_id, answer_id, index);
}

void RemoteViewAndroid::answer_permission_request(u64 answer_id, Web::Permissions::PromptOutcome outcome)
{
    HubConnection::the().async_view_answer_permission_request(m_view_id, answer_id, outcome);
}

void RemoteViewAndroid::commit_text(Utf16String const& text)
{
    HubConnection::the().async_view_commit_text_from_input_method(m_view_id, text, 0, 0);
}

void RemoteViewAndroid::paste()
{
    HubConnection::the().async_view_paste(m_view_id, Web::Clipboard::PasteMode::AllMimeTypes);
}

void RemoteViewAndroid::select_all()
{
    HubConnection::the().async_view_select_all(m_view_id);
}

void RemoteViewAndroid::allow_host_without_https(String host)
{
    HubConnection::the().async_view_allow_host_without_https(m_view_id, move(host));
}

void RemoteViewAndroid::autofill(Web::HTML::CrossProcessId document_id, Vector<Web::HTML::AutofillValue> values)
{
    HubConnection::the().async_view_autofill(m_view_id, document_id, move(values));
}

void RemoteViewAndroid::set_surface(ANativeWindow* window)
{
    m_presenter.set_window(window);
    m_surface_control_presenter.set_window(window);
    if (m_window)
        ANativeWindow_release(m_window);
    m_window = window;
    m_window_buffer_size = {};
    present();
}

void RemoteViewAndroid::set_presentation_paused(bool paused)
{
    m_presentation_paused = paused;
    if (!paused)
        present();
}

void RemoteViewAndroid::set_viewport_size(int width, int height)
{
    if (width <= 0 || height <= 0)
        return;
    m_viewport_size = { width, height };
    HubConnection::the().async_view_set_viewport(m_view_id, Web::DevicePixelSize { width, height }, m_device_pixel_ratio);
}

void RemoteViewAndroid::set_device_pixel_ratio(double device_pixel_ratio)
{
    m_device_pixel_ratio = device_pixel_ratio;
    if (!m_viewport_size.is_empty())
        HubConnection::the().async_view_set_viewport(m_view_id, Web::DevicePixelSize { m_viewport_size.width(), m_viewport_size.height() }, m_device_pixel_ratio);
}

void RemoteViewAndroid::set_screen_size(int width, int height)
{
    if (width <= 0 || height <= 0 || m_screen_size == Gfx::IntSize { width, height })
        return;
    m_screen_size = { width, height };
    // The app shares the phone's one display with the system's bars, and like Chrome on Android, pages are told that
    // all of it is available. Some reject a screen with no room, such as iDEAL's payment page.
    Web::DevicePixelRect screen { 0, 0, width, height };
    HubConnection::the().async_view_set_screen_rects(m_view_id, { .rects = { screen }, .available_rects = { screen }, .main_screen_index = 0 });
}

void RemoteViewAndroid::set_has_focus(bool has_focus)
{
    HubConnection::the().async_view_set_has_system_focus(m_view_id, has_focus);
}

void RemoteViewAndroid::set_visible(bool visible)
{
    auto& hub = HubConnection::the();
    hub.async_view_set_system_visibility_state(m_view_id, visible ? Web::HTML::VisibilityState::Visible : Web::HTML::VisibilityState::Hidden);
    hub.async_view_set_current_tab_of_window(m_view_id, visible);
    if (visible)
        hub.async_active_view_changed(m_view_id);
}

void RemoteViewAndroid::mouse_event(Web::MouseEvent::Type type, float x, float y, float screen_x, float screen_y, Web::UIEvents::MouseButton button, int wheel_delta_x, int wheel_delta_y, bool is_touch, int click_count)
{
    auto buttons = Web::UIEvents::MouseButton::None;
    if (type == Web::MouseEvent::Type::MouseDown || (type == Web::MouseEvent::Type::MouseMove && button != Web::UIEvents::MouseButton::None))
        buttons = button;

    Web::MouseEvent event {
        .type = type,
        .position = Gfx::IntPoint { static_cast<int>(x), static_cast<int>(y) }.to_type<Web::DevicePixels>(),
        .screen_position = Gfx::IntPoint { static_cast<int>(screen_x), static_cast<int>(screen_y) }.to_type<Web::DevicePixels>(),
        .button = button,
        .buttons = buttons,
    };
    if (type == Web::MouseEvent::Type::MouseWheel) {
        event.wheel_delta_x = wheel_delta_x;
        event.wheel_delta_y = wheel_delta_y;
        event.wheel_delta_precision = Web::WheelDeltaPrecision::Precise;
        event.wheel_tick_120ths_x = Web::wheel_tick_120ths_from_pixel_delta(wheel_delta_x, Web::WheelDeltaPrecision::Precise);
        event.wheel_tick_120ths_y = Web::wheel_tick_120ths_from_pixel_delta(wheel_delta_y, Web::WheelDeltaPrecision::Precise);
    }
    if (type == Web::MouseEvent::Type::MouseDown || type == Web::MouseEvent::Type::MouseUp)
        event.click_count = click_count;
    if (is_touch) {
        // NB: Pointer id 0 is the mouse's, and LibWeb drops touch input that claims it. Like WebDriver, a touch takes the
        //     first id after the mouse's and the pen's. Without a pressure sensor, a pointer that's down has the pressure
        //     0.5 (https://w3c.github.io/pointerevents/#dom-pointerevent-pressure).
        event.pointer_data = Web::PointerInputData { Web::PointerProperties {
            .pointer_id = 2,
            .pointer_type = Web::PointerType::Touch,
            .pressure = buttons != Web::UIEvents::MouseButton::None ? 0.5 : 0.0,
        } };
    }

    HubConnection::the().async_view_enqueue_mouse_event(m_view_id, m_next_input_id++, event);
}

void RemoteViewAndroid::scroll_gesture(Web::ScrollGesturePhase phase, float x, float y, float screen_x, float screen_y, double delta_x, double delta_y)
{
    Web::MouseEvent event {
        .type = Web::MouseEvent::Type::MouseWheel,
        .position = Gfx::IntPoint { static_cast<int>(x), static_cast<int>(y) }.to_type<Web::DevicePixels>(),
        .screen_position = Gfx::IntPoint { static_cast<int>(screen_x), static_cast<int>(screen_y) }.to_type<Web::DevicePixels>(),
        .wheel_delta_x = delta_x,
        .wheel_delta_y = delta_y,
        .wheel_tick_120ths_x = Web::wheel_tick_120ths_from_pixel_delta(delta_x, Web::WheelDeltaPrecision::Precise),
        .wheel_tick_120ths_y = Web::wheel_tick_120ths_from_pixel_delta(delta_y, Web::WheelDeltaPrecision::Precise),
        .wheel_delta_precision = Web::WheelDeltaPrecision::Precise,
        .scroll_gesture_phase = phase,
    };
    HubConnection::the().async_view_enqueue_mouse_event(m_view_id, m_next_input_id++, event);
}

void RemoteViewAndroid::key_event(Web::KeyEvent::Type type, Web::UIEvents::KeyCode key, Web::UIEvents::KeyModifier modifiers, u32 code_point)
{
    Web::KeyEvent event {
        .type = type,
        .key = key,
        .modifiers = modifiers,
        .code_point = code_point,
        .should_insert_text = type == Web::KeyEvent::Type::KeyDown && code_point != 0,
    };
    HubConnection::the().async_view_enqueue_key_event(m_view_id, m_next_input_id++, event);
}

// Frames

void RemoteViewAndroid::release_backing_store_once_not_shown(u64 page_id, i32 bitmap_id)
{
    if (bitmap_id < 0)
        return;
    if (m_surface_control_presenter.may_read({ page_id, bitmap_id })) {
        m_backing_stores_to_release_once_not_shown.append({ page_id, bitmap_id });
        return;
    }
    if (auto* hub = HubConnection::the_if_connected())
        hub->async_release_backing_store(page_id, bitmap_id);
}

void RemoteViewAndroid::did_stop_showing(SurfaceControlPresenter::BufferID buffer)
{
    if (!m_backing_stores_to_release_once_not_shown.remove_first_matching([&](auto const& candidate) { return candidate == buffer; }))
        return;
    if (auto* hub = HubConnection::the_if_connected())
        hub->async_release_backing_store(buffer.page_id, buffer.bitmap_id);
}

void RemoteViewAndroid::did_install_backing_stores(u64 page_id, Vector<i32> bitmap_ids, Vector<Gfx::SharedImage> backing_stores)
{
    // NB: Fences of frames in the backing stores these replace are for frames that will never be shown.
    m_acquire_fences.clear();
    auto front_bitmap_id = bitmap_ids.first();
    if (auto result = m_backing_stores.install(move(bitmap_ids), move(backing_stores)); result.is_error()) {
        warnln("Could not install backing stores for page {}: {}", page_id, result.error());
        if (auto* hub = HubConnection::the_if_connected())
            hub->async_release_backing_store(page_id, front_bitmap_id);
        return;
    }
    m_backing_stores_page_id = page_id;
}

void RemoteViewAndroid::did_add_backing_stores(Vector<i32> bitmap_ids, Vector<Gfx::SharedImage> backing_stores)
{
    if (auto result = m_backing_stores.add(move(bitmap_ids), move(backing_stores)); result.is_error())
        warnln("Could not add backing stores: {}", result.error());
}

void RemoteViewAndroid::did_retire_backing_stores(Vector<i32> bitmap_ids)
{
    m_backing_stores.retire(bitmap_ids);
}

void RemoteViewAndroid::did_receive_frame_acquire_fence(u64 page_id, i32 bitmap_id, IPC::File fence)
{
    SurfaceControlPresenter::BufferID buffer { page_id, bitmap_id };
    if (auto index = m_acquire_fences.find_first_index_if([&](auto const& entry) { return entry.buffer == buffer; }); index.has_value())
        m_acquire_fences[*index].fence = move(fence);
    else
        m_acquire_fences.append({ buffer, move(fence) });
}

void RemoteViewAndroid::did_present_backing_store(u64 page_id, i32 bitmap_id, Gfx::IntSize size, double device_pixel_ratio)
{
    // A frame that was copied out of the backing store this frame replaced is no longer read, so the Compositor may paint
    // into it again right away. One that the system's compositor shows goes back once it is done with it. The frame
    // itself is shown once the Hub accepts it.
    auto result = m_backing_stores.present(bitmap_id, size, device_pixel_ratio);
    release_backing_store_once_not_shown(page_id, result.bitmap_id_to_release);
}

void RemoteViewAndroid::did_accept_presented_backing_store()
{
    present();
    call_java(s_methods.invalidate_layout);
}

// Has fill_row write the frame's opaque pixels into the first `columns` of each of its first `rows`, and makes the rest
// white.
template<typename FillRow>
static void fill_rgba_rows(u8* destination, size_t destination_pitch, int width, int height, int rows, int columns, FillRow fill_row)
{
    for (int y = 0; y < height; ++y) {
        auto* out = reinterpret_cast<u32*>(destination + y * destination_pitch);
        int x = 0;
        if (y < rows) {
            fill_row(out, y);
            x = columns;
        }
        for (; x < width; ++x)
            out[x] = 0xFFFFFFFFu;
    }
}

bool RemoteViewAndroid::copy_frame_to_rgba(u8* destination, size_t destination_pitch, int width, int height) const
{
    auto frame = m_backing_stores.displayed_frame();
    RefPtr<Gfx::Bitmap> bitmap;
    Gfx::IntSize frame_size;
    if (frame.has_value() && frame->shared_image_buffer) {
        bitmap = frame->shared_image_buffer->bitmap_if_present();
        frame_size = frame->size;
        // A frame that the GPU painted is only in the GPU's memory, so the GPU copies it, and the rest is filled in here.
        if (auto const* hardware_buffer = frame->shared_image_buffer->android_hardware_buffer()) {
            auto rows = min(height, min(frame_size.height(), hardware_buffer->size().height()));
            auto columns = min(width, min(frame_size.width(), hardware_buffer->size().width()));
            if (!read_hardware_buffer(hardware_buffer->buffer(), { columns, rows }, destination, destination_pitch))
                rows = columns = 0;
            fill_rgba_rows(destination, destination_pitch, width, height, rows, columns, [columns](u32* out, int) {
                for (int x = 0; x < columns; ++x)
                    out[x] |= 0xFF000000u;
            });
            return rows > 0;
        }
    }

    int rows = 0;
    int columns = 0;
    bool swap_red_and_blue = true;
    if (bitmap) {
        rows = min(height, min(frame_size.height(), bitmap->height()));
        columns = min(width, min(frame_size.width(), bitmap->width()));
        swap_red_and_blue = bitmap->format() == Gfx::BitmapFormat::BGRA8888 || bitmap->format() == Gfx::BitmapFormat::BGRx8888;
    }

    fill_rgba_rows(destination, destination_pitch, width, height, rows, columns, [&](u32* out, int y) {
        auto const* in = reinterpret_cast<u32 const*>(bitmap->scanline_u8(y));
        if (swap_red_and_blue) {
            // BGRA in memory is 0xAARRGGBB as a little-endian u32; RGBA is 0xAABBGGRR.
            for (int x = 0; x < columns; ++x) {
                u32 pixel = in[x];
                out[x] = 0xFF000000u | (pixel & 0x0000FF00u) | ((pixel >> 16) & 0xFFu) | ((pixel & 0xFFu) << 16);
            }
        } else {
            for (int x = 0; x < columns; ++x)
                out[x] = in[x] | 0xFF000000u;
        }
    });
    return bitmap != nullptr;
}

// Shows the frame on display in its backing store, if the GPU painted it, or else copies it out of the backing store for
// the presenter to put into the tab's window.
void RemoteViewAndroid::present()
{
    if (!m_window || m_presentation_paused || m_viewport_size.is_empty())
        return;
    auto frame = m_backing_stores.displayed_frame();
    if (frame.has_value() && frame->shared_image_buffer) {
        if (auto const* hardware_buffer = frame->shared_image_buffer->android_hardware_buffer()) {
            auto visible_size = Gfx::IntSize {
                min(min(frame->size.width(), hardware_buffer->size().width()), m_viewport_size.width()),
                min(min(frame->size.height(), hardware_buffer->size().height()), m_viewport_size.height()),
            };
            SurfaceControlPresenter::BufferID buffer { m_backing_stores_page_id.value_or(0), frame->bitmap_id.value_or(-1) };
            // NB: The system's compositor waits for the GPU to finish painting the frame, rather than the frame waiting.
            IPC::File acquire_fence;
            if (auto index = m_acquire_fences.find_first_index_if([&](auto const& entry) { return entry.buffer == buffer; }); index.has_value())
                acquire_fence = m_acquire_fences.take(*index).fence;
            // NB: The system's compositor scales a window whose own buffer is of another size than the window to fit it,
            //     and the layer of the frame on top with it, as when the window shrinks to picture-in-picture. So the
            //     window gets a buffer of its new size, under the frame.
            if (m_window_buffer_size != m_viewport_size)
                copy_frame_into_window();
            m_surface_control_presenter.show(buffer, hardware_buffer->buffer(), visible_size, move(acquire_fence));
            return;
        }
    }
    m_surface_control_presenter.hide();
    copy_frame_into_window();
}

void RemoteViewAndroid::copy_frame_into_window()
{
    auto* pixels = m_presenter.begin_frame(m_viewport_size);
    copy_frame_to_rgba(reinterpret_cast<u8*>(pixels), m_viewport_size.width() * sizeof(u32), m_viewport_size.width(), m_viewport_size.height());
    m_presenter.submit_frame();
    m_window_buffer_size = m_viewport_size;
}

// Hub -> Kotlin

void RemoteViewAndroid::did_change_state(Hub::ViewState state)
{
    auto previous = exchange(m_state, move(state));
    if (previous.can_navigate_back != m_state.can_navigate_back || previous.can_navigate_forward != m_state.can_navigate_forward)
        call_java(s_methods.on_navigation_buttons_state_changed, m_state.can_navigate_back, m_state.can_navigate_forward);
    if (previous.input_method_state.is_enabled != m_state.input_method_state.is_enabled || previous.input_method_state.input_type != m_state.input_method_state.input_type)
        did_change_input_method_state();
    auto targets_changed = previous.translation_targets.size() != m_state.translation_targets.size();
    for (size_t i = 0; !targets_changed && i < m_state.translation_targets.size(); ++i) {
        auto const& a = previous.translation_targets[i];
        auto const& b = m_state.translation_targets[i];
        targets_changed = a.language != b.language || a.needs_download != b.needs_download || a.downloading != b.downloading;
    }
    if (targets_changed || previous.translation_offered != m_state.translation_offered || previous.is_translated != m_state.is_translated || previous.translation_target_language != m_state.translation_target_language)
        did_change_translation_state();
}

void RemoteViewAndroid::did_change_translation_state()
{
    JavaEnvironment env(global_vm);
    auto* jni = env.get();
    auto const& targets = m_state.translation_targets;
    auto count = static_cast<jsize>(targets.size());
    auto string_class = jni->FindClass("java/lang/String");
    auto languages = jni->NewObjectArray(count, string_class, nullptr);
    auto needs_download = jni->NewBooleanArray(count);
    auto downloading = jni->NewBooleanArray(count);
    for (jsize i = 0; i < count; ++i) {
        auto language = env.jstring_from_ak_string(targets[i].language);
        jni->SetObjectArrayElement(languages, i, language);
        jni->DeleteLocalRef(language);
        jboolean needs = targets[i].needs_download;
        jboolean busy = targets[i].downloading;
        jni->SetBooleanArrayRegion(needs_download, i, 1, &needs);
        jni->SetBooleanArrayRegion(downloading, i, 1, &busy);
    }
    auto target = m_state.translation_target_language.has_value() ? env.jstring_from_ak_string(*m_state.translation_target_language) : nullptr;
    call_java(s_methods.on_translation_state_change, static_cast<jboolean>(m_state.translation_offered), static_cast<jboolean>(m_state.is_translated), languages, needs_download, downloading, target);
    for (jobject ref : { static_cast<jobject>(string_class), static_cast<jobject>(languages), static_cast<jobject>(needs_download), static_cast<jobject>(downloading), static_cast<jobject>(target) }) {
        if (ref)
            jni->DeleteLocalRef(ref);
    }
}

void RemoteViewAndroid::translate_to(String const& language)
{
    HubConnection::the().async_view_translate_to(m_view_id, language);
}

void RemoteViewAndroid::show_original()
{
    HubConnection::the().async_view_show_original(m_view_id);
}

void RemoteViewAndroid::download_translation_languages(String const& language)
{
    HubConnection::the().async_view_download_translation_languages(m_view_id, language);
}

void RemoteViewAndroid::did_start_loading()
{
    // Kotlin forgets the focused input of the old document, which won't say that it lost focus. So do we, or an input
    // of the same type focused in the new document would look like no change and bring up no keyboard.
    m_input_method_enabled = false;
    m_input_method_type = {};
    JavaEnvironment env(global_vm);
    auto url = env.jstring_from_ak_string(m_state.url.to_string());
    env.get()->CallVoidMethod(m_java_instance, s_methods.on_load_start, url, false);
    env.get()->DeleteLocalRef(url);
}

void RemoteViewAndroid::did_finish_loading(URL::URL const& url)
{
    JavaEnvironment env(global_vm);
    auto jurl = env.jstring_from_ak_string(url.to_string());
    env.get()->CallVoidMethod(m_java_instance, s_methods.on_load_finish, jurl, static_cast<jboolean>(m_state.shows_error_page));
    env.get()->DeleteLocalRef(jurl);
}

void RemoteViewAndroid::did_change_title(Utf16String const& title)
{
    call_java_with_string(s_methods.on_title_change, title.to_utf8());
}

void RemoteViewAndroid::did_change_url(URL::URL const& url)
{
    call_java_with_string(s_methods.on_url_change, url.to_string());
}

void RemoteViewAndroid::did_change_favicon(Optional<Gfx::ShareableBitmap> const& favicon)
{
    if (!favicon.has_value() || !favicon->is_valid())
        return;
    auto const* bitmap = favicon->bitmap();
    auto width = bitmap->width();
    auto height = bitmap->height();
    // A page picks the size of its icon, which is never shown larger than this.
    static constexpr int maximum_favicon_size = 1024;
    if (width <= 0 || height <= 0 || width > maximum_favicon_size || height > maximum_favicon_size)
        return;

    JavaEnvironment env(global_vm);
    auto pixels = env.get()->NewIntArray(width * height);
    auto* data = env.get()->GetIntArrayElements(pixels, nullptr);
    for (int y = 0; y < height; ++y) {
        for (int x = 0; x < width; ++x)
            data[y * width + x] = static_cast<jint>(bitmap->get_pixel(x, y).value());
    }
    env.get()->ReleaseIntArrayElements(pixels, data, 0);
    env.get()->CallVoidMethod(m_java_instance, s_methods.on_favicon_change, pixels, width, height);
    env.get()->DeleteLocalRef(pixels);
}

void RemoteViewAndroid::did_change_scrolled_to_top(bool scrolled_to_top)
{
    call_java(s_methods.on_scrolled_to_top_change, static_cast<jboolean>(scrolled_to_top));
}

void RemoteViewAndroid::did_change_theme_color(Gfx::Color color)
{
    call_java(s_methods.on_theme_color_change, static_cast<jint>(color.value()));
}

void RemoteViewAndroid::did_change_input_method_state()
{
    auto enabled = m_state.input_method_state.is_enabled;
    auto const& type = m_state.input_method_state.input_type;
    if (enabled == m_input_method_enabled && type == m_input_method_type)
        return;
    m_input_method_enabled = enabled;
    m_input_method_type = type;

    JavaEnvironment env(global_vm);
    auto jtype = env.jstring_from_ak_string(type.to_utf8());
    env.get()->CallVoidMethod(m_java_instance, s_methods.on_focused_editable_change, static_cast<jboolean>(enabled), jtype);
    env.get()->DeleteLocalRef(jtype);
}

// NB: JNI's UTF-8 functions take Java's own form of it, which a password with an emoji would come out of broken.
static jstring jstring_from_utf16_string(JNIEnv* env, Utf16String const& string)
{
    auto view = string.utf16_view();
    Vector<jchar> code_units;
    code_units.ensure_capacity(view.length_in_code_units());
    for (size_t i = 0; i < view.length_in_code_units(); ++i)
        code_units.unchecked_append(view.code_unit_at(i));
    return env->NewString(code_units.data(), static_cast<jsize>(code_units.size()));
}

void RemoteViewAndroid::call_java_with_autofill_form(WebView::AutofillFormOfSite const& form_of_site, bool is_submitted) const
{
    auto const& fields = form_of_site.form.fields;
    JavaEnvironment java_environment(global_vm);
    auto* env = java_environment.get();
    auto count = static_cast<jsize>(fields.size());

    // Every field has one ID, six strings and four sides, in the order that WebViewImplementation.kt reads them in.
    auto string_class = env->FindClass("java/lang/String");
    auto jstrings = env->NewObjectArray(count * 6, string_class, nullptr);
    Vector<jlong> ids;
    Vector<jint> rects;
    jint focused_index = -1;
    for (jsize i = 0; i < count; ++i) {
        auto const& field = fields[i];
        ids.append(field.id.value());
        for (auto side : { field.rect.left(), field.rect.top(), field.rect.right(), field.rect.bottom() })
            rects.append(static_cast<jint>(side.value()));
        if (field.is_focused)
            focused_index = i;
        jsize index = i * 6;
        for (auto const* string : { &field.type, &field.name, &field.html_id, &field.autocomplete, &field.placeholder, &field.value }) {
            auto jtext = jstring_from_utf16_string(env, *string);
            env->SetObjectArrayElement(jstrings, index++, jtext);
            env->DeleteLocalRef(jtext);
        }
    }
    auto jids = env->NewLongArray(count);
    env->SetLongArrayRegion(jids, 0, count, ids.data());
    auto jrects = env->NewIntArray(count * 4);
    env->SetIntArrayRegion(jrects, 0, count * 4, rects.data());
    auto jscheme = java_environment.jstring_from_ak_string(form_of_site.scheme);
    auto jhost = java_environment.jstring_from_ak_string(form_of_site.host);

    auto const& document_id = form_of_site.form.document_id;
    env->CallVoidMethod(m_java_instance, s_methods.on_autofill_form, static_cast<jlong>(document_id.namespace_id), static_cast<jlong>(document_id.local_id),
        jscheme, jhost, jids, jstrings, jrects, focused_index, static_cast<jboolean>(is_submitted));

    for (jobject reference : { static_cast<jobject>(string_class), static_cast<jobject>(jstrings), static_cast<jobject>(jids), static_cast<jobject>(jrects), static_cast<jobject>(jscheme), static_cast<jobject>(jhost) })
        env->DeleteLocalRef(reference);
}

void RemoteViewAndroid::did_change_autofill_form(Optional<WebView::AutofillFormOfSite> const& form)
{
    if (form.has_value())
        call_java_with_autofill_form(*form, false);
    else
        call_java(s_methods.on_no_autofill_form);
}

void RemoteViewAndroid::did_submit_autofill_form(WebView::AutofillFormOfSite const& form)
{
    call_java_with_autofill_form(form, true);
}

String RemoteViewAndroid::did_request_new_view(u64 new_view_id, Web::HTML::ActivateTab activate_tab)
{
    JavaEnvironment env(global_vm);
    auto handle = static_cast<jstring>(env.get()->CallObjectMethod(m_java_instance, s_methods.on_new_web_view, activate_tab == Web::HTML::ActivateTab::Yes, static_cast<jlong>(new_view_id)));
    if (!handle)
        return {};
    char const* raw = env.get()->GetStringUTFChars(handle, nullptr);
    auto result = String::from_utf8_with_replacement_character(StringView { raw, strlen(raw) });
    env.get()->ReleaseStringUTFChars(handle, raw);
    env.get()->DeleteLocalRef(handle);
    return result;
}

void RemoteViewAndroid::did_request_activation()
{
    call_java(s_methods.on_activate_tab);
}

void RemoteViewAndroid::did_request_close()
{
    call_java(s_methods.on_close);
}

// Context menu kinds, mirrored in WebViewImplementation.kt. Editable text has its selected text in place of a URL.
void RemoteViewAndroid::did_request_context_menu(WebView::ContextMenuRequest const& request)
{
    int kind = 0;
    Optional<URL::URL> url;
    if (request.kind == WebView::ContextMenuKind::Image && request.navigation.has_value()) {
        kind = 2;
        url = request.navigation->url;
    } else if (request.link_navigation.has_value()) {
        kind = 1;
        url = request.link_navigation->url;
    } else if (request.is_editable) {
        kind = 3;
    }
    auto has_image = kind == 2 && request.image_can_be_copied;

    JavaEnvironment env(global_vm);
    jstring url_string = nullptr;
    if (url.has_value())
        url_string = env.jstring_from_ak_string(url->to_string());
    else if (kind == 3 && request.selected_text.has_value())
        url_string = env.jstring_from_ak_string(*request.selected_text);
    env.get()->CallVoidMethod(m_java_instance, s_methods.on_context_menu, kind, url_string, request.widget_position.x(), request.widget_position.y(), static_cast<jboolean>(has_image));
    if (url_string)
        env.get()->DeleteLocalRef(url_string);
}

void RemoteViewAndroid::request_context_menu_image()
{
    HubConnection::the().async_view_copy_context_menu_image(m_view_id);
}

void RemoteViewAndroid::did_request_alert(Utf16String const& message)
{
    call_java_with_string(s_methods.on_request_alert, message.to_utf8());
}

void RemoteViewAndroid::did_request_confirm(Utf16String const& message)
{
    call_java_with_string(s_methods.on_request_confirm, message.to_utf8());
}

void RemoteViewAndroid::did_request_prompt(Utf16String const& message, Utf16String const& default_value)
{
    JavaEnvironment env(global_vm);
    auto jmessage = env.jstring_from_ak_string(message.to_utf8());
    auto jdefault = env.jstring_from_ak_string(default_value.to_utf8());
    env.get()->CallVoidMethod(m_java_instance, s_methods.on_request_prompt, jmessage, jdefault);
    env.get()->DeleteLocalRef(jmessage);
    env.get()->DeleteLocalRef(jdefault);
}

void RemoteViewAndroid::did_request_select_dropdown(u64 request_id, Vector<Web::HTML::SelectItem> const& items)
{
    // The Hub tells a closed dropdown by its request, and the activity shows one dropdown at a time.
    m_select_dropdown_request_id = request_id;
    // Option groups are flattened into one list, where group labels become disabled entries.
    Vector<String> labels;
    Vector<jint> ids;
    Vector<jboolean> enabled;
    jint selected_index = -1;

    auto add_option = [&](Web::HTML::SelectItemOption const& option, bool indent) {
        if (option.selected)
            selected_index = static_cast<jint>(labels.size());
        auto label = option.label.to_utf8();
        labels.append(indent ? MUST(String::formatted("    {}", label)) : label);
        ids.append(static_cast<jint>(option.id));
        enabled.append(!option.disabled);
    };

    for (auto const& item : items) {
        item.visit(
            [&](Web::HTML::SelectItemOption const& option) { add_option(option, false); },
            [&](Web::HTML::SelectItemOptionGroup const& group) {
                labels.append(group.label.to_utf8());
                ids.append(-1);
                enabled.append(false);
                for (auto const& option : group.items)
                    add_option(option, true);
            },
            [&](Web::HTML::SelectItemSeparator const&) {});
    }

    JavaEnvironment env(global_vm);
    auto* jenv = env.get();
    auto string_class = jenv->FindClass("java/lang/String");
    auto jlabels = jenv->NewObjectArray(labels.size(), string_class, nullptr);
    for (size_t i = 0; i < labels.size(); ++i) {
        auto jlabel = env.jstring_from_ak_string(labels[i]);
        jenv->SetObjectArrayElement(jlabels, i, jlabel);
        jenv->DeleteLocalRef(jlabel);
    }
    auto jids = jenv->NewIntArray(ids.size());
    jenv->SetIntArrayRegion(jids, 0, ids.size(), ids.data());
    auto jenabled = jenv->NewBooleanArray(enabled.size());
    jenv->SetBooleanArrayRegion(jenabled, 0, enabled.size(), enabled.data());

    jenv->CallVoidMethod(m_java_instance, s_methods.on_request_select_dropdown, jlabels, jids, jenabled, selected_index);

    jenv->DeleteLocalRef(jlabels);
    jenv->DeleteLocalRef(jids);
    jenv->DeleteLocalRef(jenabled);
    jenv->DeleteLocalRef(string_class);
}

static jobjectArray java_string_array(JavaEnvironment& env, Vector<String> const& strings)
{
    auto* jenv = env.get();
    auto string_class = jenv->FindClass("java/lang/String");
    auto array = jenv->NewObjectArray(strings.size(), string_class, nullptr);
    for (size_t i = 0; i < strings.size(); ++i) {
        auto jstring = env.jstring_from_ak_string(strings[i]);
        jenv->SetObjectArrayElement(array, i, jstring);
        jenv->DeleteLocalRef(jstring);
    }
    jenv->DeleteLocalRef(string_class);
    return array;
}

void RemoteViewAndroid::did_request_file_picker(Web::HTML::FileFilter const& accepted_file_types, Web::HTML::AllowMultipleFiles allow_multiple_files)
{
    // MIME types as Android's pickers take them. Kotlin turns the extensions, which start with a dot, into MIME types.
    Vector<String> types;
    for (auto const& filter : accepted_file_types.filters) {
        filter.visit(
            [&](Web::HTML::FileFilter::FileType type) {
                switch (type) {
                case Web::HTML::FileFilter::FileType::Audio:
                    types.append("audio/*"_string);
                    break;
                case Web::HTML::FileFilter::FileType::Image:
                    types.append("image/*"_string);
                    break;
                case Web::HTML::FileFilter::FileType::Video:
                    types.append("video/*"_string);
                    break;
                }
            },
            [&](Web::HTML::FileFilter::MimeType const& mime_type) { types.append(mime_type.value.to_utf8()); },
            [&](Web::HTML::FileFilter::Extension const& extension) { types.append(MUST(String::formatted(".{}", extension.value))); });
    }

    JavaEnvironment env(global_vm);
    auto jtypes = java_string_array(env, types);
    env.get()->CallVoidMethod(m_java_instance, s_methods.on_request_file_picker, jtypes, static_cast<jboolean>(allow_multiple_files == Web::HTML::AllowMultipleFiles::Yes));
    env.get()->DeleteLocalRef(jtypes);
}

void RemoteViewAndroid::did_request_color_picker(Color current_color)
{
    call_java(s_methods.on_request_color_picker, static_cast<jint>(current_color.with_alpha(255).value()));
}

void RemoteViewAndroid::did_request_date_picker(Utf16String const& input_type, Utf16String const& value, Utf16String const& minimum, Utf16String const& maximum)
{
    JavaEnvironment env(global_vm);
    jstring strings[] = {
        env.jstring_from_ak_string(input_type.to_utf8()),
        env.jstring_from_ak_string(value.to_utf8()),
        env.jstring_from_ak_string(minimum.to_utf8()),
        env.jstring_from_ak_string(maximum.to_utf8()),
    };
    env.get()->CallVoidMethod(m_java_instance, s_methods.on_request_date_picker, strings[0], strings[1], strings[2], strings[3]);
    for (auto string : strings)
        env.get()->DeleteLocalRef(string);
}

// Permission names, mirrored in LadybirdActivity.kt.
void RemoteViewAndroid::did_request_permission(u64 answer_id, WebView::PermissionPromptRequest const& request)
{
    auto origin = request.is_file ? "file"_string : request.top_level_origin.serialize();
    JavaEnvironment env(global_vm);
    auto jorigin = env.jstring_from_ak_string(origin);
    env.get()->CallVoidMethod(m_java_instance, s_methods.on_request_permission, static_cast<jlong>(answer_id), static_cast<jint>(request.name), jorigin,
        static_cast<jboolean>(request.kind == WebView::PermissionPromptKind::SystemDeniedNotice));
    env.get()->DeleteLocalRef(jorigin);
}

void RemoteViewAndroid::did_cancel_permission_prompt()
{
    call_java(s_methods.on_cancel_permission_prompt);
}

// Kinds of passkey choice, mirrored in LadybirdActivity.kt.
void RemoteViewAndroid::did_request_passkey_choice(u64 answer_id, WebView::PasskeyChoiceKind kind, String const& rp_id, Vector<Utf16String> const& options)
{
    JavaEnvironment env(global_vm);
    auto* jni = env.get();
    auto jrp_id = env.jstring_from_ak_string(rp_id);
    auto string_class = jni->FindClass("java/lang/String");
    auto joptions = jni->NewObjectArray(static_cast<jsize>(options.size()), string_class, nullptr);
    for (size_t i = 0; i < options.size(); ++i) {
        auto view = options[i].utf16_view();
        Vector<jchar> code_units;
        code_units.ensure_capacity(view.length_in_code_units());
        for (size_t j = 0; j < view.length_in_code_units(); ++j)
            code_units.unchecked_append(view.code_unit_at(j));
        auto element = jni->NewString(code_units.data(), static_cast<jsize>(code_units.size()));
        jni->SetObjectArrayElement(joptions, static_cast<jsize>(i), element);
        jni->DeleteLocalRef(element);
    }
    jni->CallVoidMethod(m_java_instance, s_methods.on_request_passkey_choice, static_cast<jlong>(answer_id), static_cast<jint>(kind), jrp_id, joptions);
    jni->DeleteLocalRef(joptions);
    jni->DeleteLocalRef(string_class);
    jni->DeleteLocalRef(jrp_id);
}

void RemoteViewAndroid::did_dismiss_passkey_prompt()
{
    call_java(s_methods.on_dismiss_passkey_prompt);
}

void RemoteViewAndroid::did_find_in_page(size_t current_match_index, Optional<size_t> total_match_count)
{
    jint total = total_match_count.has_value() ? static_cast<jint>(*total_match_count) : -1;
    call_java(s_methods.on_find_in_page, static_cast<jint>(current_match_index), total);
}

void RemoteViewAndroid::did_crash()
{
    call_java(s_methods.on_web_content_crashed);
}

void RemoteViewAndroid::did_request_fullscreen_window()
{
    call_java(s_methods.on_fullscreen_window, JNI_TRUE);
}

void RemoteViewAndroid::did_exit_fullscreen_window()
{
    call_java(s_methods.on_fullscreen_window, JNI_FALSE);
}

void RemoteViewAndroid::did_take_full_screenshot(u64 request_id, Optional<ByteString> const& path)
{
    JavaEnvironment env(global_vm);
    auto jpath = path.has_value() ? env.get()->NewStringUTF(path->characters()) : nullptr;
    call_java(s_methods.on_full_screenshot, static_cast<jlong>(request_id), jpath);
    if (jpath)
        env.get()->DeleteLocalRef(jpath);
}

void RemoteViewAndroid::did_receive_selected_text(u64 request_id, Optional<ByteString> const& text)
{
    JavaEnvironment env(global_vm);
    // NB: JNI's UTF-8 functions take Java's own form of it, which an emoji would come out of broken.
    auto jtext = text.has_value() ? env.jstring_from_ak_string(String::from_utf8_with_replacement_character(*text)) : nullptr;
    call_java(s_methods.on_selected_text, static_cast<jlong>(request_id), jtext);
    if (jtext)
        env.get()->DeleteLocalRef(jtext);
}

void RemoteViewAndroid::request_page_content(u64 request_id)
{
    if (auto* hub = HubConnection::the_if_connected())
        hub->async_view_request_page_content(view_id(), request_id);
}

void RemoteViewAndroid::did_receive_page_content(u64 request_id, Optional<URL::URL> const& url, Optional<URL::URL> const& manifest_url, String const& title, String const& html)
{
    JavaEnvironment env(global_vm);
    // NB: Without a document, the page has no address and the app gets none of this.
    jstring jurl = url.has_value() ? env.jstring_from_ak_string(url->serialize()) : nullptr;
    jstring jmanifest = url.has_value() && manifest_url.has_value() ? env.jstring_from_ak_string(manifest_url->serialize()) : nullptr;
    jstring jtitle = url.has_value() ? env.jstring_from_ak_string(title) : nullptr;
    jstring jhtml = url.has_value() ? env.jstring_from_ak_string(html) : nullptr;
    call_java(s_methods.on_page_content, static_cast<jlong>(request_id), jurl, jmanifest, jtitle, jhtml);
    for (auto ref : { jurl, jmanifest, jtitle, jhtml }) {
        if (ref)
            env.get()->DeleteLocalRef(ref);
    }
}

void RemoteViewAndroid::did_request_discard()
{
    call_java(s_methods.on_discard_requested);
}

Optional<u64> RemoteViewAndroid::keep_state_for_discarding()
{
    auto* hub = HubConnection::the_if_connected();
    if (!hub)
        return {};
    return hub->view_keep_state_for_discarding(m_view_id);
}

void RemoteViewAndroid::restore_state_of_discarded_tab(u64 state_id)
{
    if (auto* hub = HubConnection::the_if_connected())
        hub->async_view_restore_state_of_discarded_tab(m_view_id, state_id);
}

void RemoteViewAndroid::decline_discard()
{
    if (auto* hub = HubConnection::the_if_connected())
        hub->async_view_decline_discard(m_view_id);
}

}
