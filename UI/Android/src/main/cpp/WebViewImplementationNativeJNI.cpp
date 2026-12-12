/*
 * Copyright (c) 2023, Andrew Kaster <akaster@serenityos.org>
 * Copyright (c) 2026, the Ladybird developers.
 *
 * SPDX-License-Identifier: BSD-2-Clause
 */

#include "HubConnection.h"
#include "JNIHelpers.h"
#include "RemoteViewAndroid.h"
#include <AK/AllOf.h>
#include <AK/CharacterTypes.h>
#include <LibIPC/File.h>
#include <LibURL/Parser.h>
#include <LibURL/PublicSuffixData.h>
#include <LibURL/URL.h>
#include <LibWebCommon/Loader/UserAgent.h>
#include <LibWebView/SearchEngine.h>
#include <LibWebView/URL.h>
#include <LibWebView/UserAgent.h>
#include <android/bitmap.h>
#include <android/native_window_jni.h>
#include <jni.h>

using namespace Ladybird;

static RemoteViewAndroid& view_from(jlong instance)
{
    return *reinterpret_cast<RemoteViewAndroid*>(instance);
}

// NB: JNI's UTF-8 functions give Java's own form of it, in which an emoji would come out broken.
static String string_from_jstring(JNIEnv* env, jstring string)
{
    auto length = env->GetStringLength(string);
    jchar const* characters = env->GetStringChars(string, nullptr);
    auto result = Utf16View { reinterpret_cast<char16_t const*>(characters), static_cast<size_t>(length) }.to_utf8_but_should_be_ported_to_utf16();
    env->ReleaseStringChars(string, characters);
    return result;
}

static Optional<WebView::SearchEngine> find_search_engine(StringView name)
{
    for (auto const& engine : WebView::builtin_search_engines()) {
        if (engine.name == name)
            return engine;
    }
    return {};
}

#define LADYBIRD_JNI(return_type, name, ...)                                                                               \
    extern "C" JNIEXPORT return_type JNICALL Java_org_serenityos_ladybird_WebViewImplementation_##name(__VA_ARGS__); \
    extern "C" JNIEXPORT return_type JNICALL Java_org_serenityos_ladybird_WebViewImplementation_##name(__VA_ARGS__)

#define LADYBIRD_JNI_STATIC(return_type, name, ...)                                                                                  \
    extern "C" JNIEXPORT return_type JNICALL Java_org_serenityos_ladybird_WebViewImplementation_00024Companion_##name(__VA_ARGS__); \
    extern "C" JNIEXPORT return_type JNICALL Java_org_serenityos_ladybird_WebViewImplementation_00024Companion_##name(__VA_ARGS__)

LADYBIRD_JNI_STATIC(void, nativeClassInit, JNIEnv* env, jobject)
{
    auto local_class = env->FindClass("org/serenityos/ladybird/WebViewImplementation");
    VERIFY(local_class);
    RemoteViewAndroid::cache_java_methods(env, local_class);
    env->DeleteLocalRef(local_class);
}

// The search engine's URL for the text, whatever the text looks like.
LADYBIRD_JNI_STATIC(jstring, nativeSearchURL, JNIEnv* env, jobject, jstring text, jstring search_engine_name)
{
    auto query = string_from_jstring(env, text);
    auto engine = find_search_engine(string_from_jstring(env, search_engine_name));
    auto trimmed = query.bytes_as_string_view().trim_whitespace();
    if (trimmed.is_empty() || !engine.has_value())
        return nullptr;
    auto url = URL::Parser::basic_parse(engine->format_search_query_for_navigation(trimmed));
    if (!url.has_value())
        return nullptr;
    JavaEnvironment jenv(global_vm);
    return jenv.jstring_from_ak_string(url->to_string());
}

// Turns omnibox text into a URL to load: a URL as-is, a host name with https:// added, or a search query.
LADYBIRD_JNI_STATIC(jstring, nativeSanitizeURL, JNIEnv* env, jobject, jstring text, jstring search_engine_name)
{
    auto location = string_from_jstring(env, text);
    auto engine = find_search_engine(string_from_jstring(env, search_engine_name));

    auto trimmed = location.bytes_as_string_view().trim_whitespace();
    if (trimmed.is_empty())
        return nullptr;

    JavaEnvironment jenv(global_vm);
    auto search = [&]() -> jstring {
        if (!engine.has_value())
            return nullptr;
        auto url = URL::Parser::basic_parse(engine->format_search_query_for_navigation(trimmed));
        return url.has_value() ? jenv.jstring_from_ak_string(url->to_string()) : nullptr;
    };

    // Text with spaces is always a search.
    if (trimmed.contains(' '))
        return search();

    // Text with a scheme (https://..., about:..., data:...) goes to the regular URL logic.
    bool has_scheme = trimmed.contains("://"sv) || trimmed.starts_with("about:"sv) || trimmed.starts_with("data:"sv) || trimmed.starts_with("file:"sv);
    if (!has_scheme) {
        // Otherwise it's an address only if it starts with a host that has a real public suffix ("example.com/path"),
        // or is localhost or an IP address. Anything else is searched for, as in Chrome.
        auto host_part = trimmed.find_first_split_view('/');
        auto host = host_part.find_first_split_view(':');
        bool is_ip = !host.is_empty() && all_of(host, [](char c) { return is_ascii_digit(c) || c == '.'; }) && host.contains('.');
        bool is_localhost = host.equals_ignoring_ascii_case("localhost"sv);
        bool has_public_suffix = false;
        if (auto last_dot = host.find_last('.'); last_dot.has_value() && *last_dot > 0 && *last_dot + 1 < host.length()) {
            auto top_level_domain = host.substring_view(*last_dot + 1).to_ascii_lowercase_string();
            has_public_suffix = URL::PublicSuffixData::is_matching_public_suffix(top_level_domain.bytes_as_string_view(), URL::PublicSuffixData::IncludeStarRule::Yes);
        }
        if (!is_ip && !is_localhost && !has_public_suffix)
            return search();
        auto scheme = (is_ip || is_localhost) ? "http"sv : "https"sv;
        auto url = URL::Parser::basic_parse(ByteString::formatted("{}://{}", scheme, trimmed));
        if (url.has_value())
            return jenv.jstring_from_ak_string(url->to_string());
        return search();
    }

    auto url = WebView::sanitize_url(trimmed, engine);
    if (!url.has_value())
        return search();
    return jenv.jstring_from_ak_string(url->to_string());
}

LADYBIRD_JNI_STATIC(jobjectArray, nativeSearchEngineNames, JNIEnv* env, jobject)
{
    auto engines = WebView::builtin_search_engines();
    auto string_class = env->FindClass("java/lang/String");
    auto result = env->NewObjectArray(engines.size(), string_class, nullptr);
    JavaEnvironment jenv(global_vm);
    for (size_t i = 0; i < engines.size(); ++i) {
        auto name = jenv.jstring_from_ak_string(engines[i].name);
        env->SetObjectArrayElement(result, i, name);
        env->DeleteLocalRef(name);
    }
    env->DeleteLocalRef(string_class);
    return result;
}

// NB: The desktop one names no phone, or sites that look for "Android" serve their pages for phones all the same.
static StringView user_agent_for(bool mobile)
{
    return *WebView::user_agents.get(mobile ? "Chrome Android Mobile"sv : "Chrome Linux Desktop"sv);
}

LADYBIRD_JNI_STATIC(jstring, nativeUserAgent, JNIEnv*, jobject, jboolean mobile)
{
    JavaEnvironment jenv(global_vm);
    return jenv.jstring_from_ak_string(MUST(String::from_utf8(user_agent_for(mobile))));
}

// The user agent is the browser's, not a tab's, so this changes it for every tab.
LADYBIRD_JNI_STATIC(void, nativeSetMobileUserAgent, JNIEnv*, jobject, jboolean mobile)
{
    HubConnection::the().async_set_user_agent_string(MUST(String::from_utf8(user_agent_for(mobile))));
}

// Forgets the cookies and site storage of private tabs. Called when the last private tab closes.
LADYBIRD_JNI_STATIC(void, nativeClearPrivateBrowsingData, JNIEnv*, jobject)
{
    HubConnection::the().async_reset_private_browsing_session();
}

LADYBIRD_JNI_STATIC(void, nativeForgetStateOfDiscardedTab, JNIEnv*, jobject, jlong state_id)
{
    if (auto* hub = HubConnection::the_if_connected())
        hub->async_forget_state_of_discarded_tab(static_cast<u64>(state_id));
}

LADYBIRD_JNI(jlong, nativeObjectInit, JNIEnv* env, jobject thiz, jboolean is_private, jlong existing_view_id, jfloat device_pixel_ratio, jfloat refresh_rate)
{
    auto ref = env->NewGlobalRef(thiz);
    Optional<u64> view_id;
    if (existing_view_id >= 0)
        view_id = static_cast<u64>(existing_view_id);
    auto* view = new RemoteViewAndroid(ref, is_private ? WebView::IsPrivate::Yes : WebView::IsPrivate::No, view_id, device_pixel_ratio, refresh_rate);
    return reinterpret_cast<jlong>(view);
}

LADYBIRD_JNI(void, nativeObjectDispose, JNIEnv*, jobject, jlong instance)
{
    delete &view_from(instance);
}

LADYBIRD_JNI(jlong, nativeKeepStateForDiscarding, JNIEnv*, jobject, jlong instance)
{
    auto state_id = view_from(instance).keep_state_for_discarding();
    return state_id.has_value() ? static_cast<jlong>(*state_id) : -1;
}

LADYBIRD_JNI(void, nativeRestoreStateOfDiscardedTab, JNIEnv*, jobject, jlong instance, jlong state_id)
{
    view_from(instance).restore_state_of_discarded_tab(static_cast<u64>(state_id));
}

// The Hub asks again later.
LADYBIRD_JNI(void, nativeDeclineDiscard, JNIEnv*, jobject, jlong instance)
{
    view_from(instance).decline_discard();
}

// What a page names a tab by when it opens a view in it, which here is the view's ID in the Hub.
LADYBIRD_JNI(jlong, nativeViewId, JNIEnv*, jobject, jlong instance)
{
    return static_cast<jlong>(view_from(instance).view_id());
}

LADYBIRD_JNI(void, nativeDrawIntoBitmap, JNIEnv* env, jobject, jlong instance, jobject bitmap)
{
    AndroidBitmapInfo info {};
    void* pixels = nullptr;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS || info.format != ANDROID_BITMAP_FORMAT_RGBA_8888)
        return;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || !pixels)
        return;
    view_from(instance).copy_frame_to_rgba(static_cast<u8*>(pixels), info.stride, info.width, info.height);
    AndroidBitmap_unlockPixels(env, bitmap);
}

LADYBIRD_JNI(void, nativeSetViewportGeometry, JNIEnv*, jobject, jlong instance, jint w, jint h)
{
    view_from(instance).set_viewport_size(w, h);
}

LADYBIRD_JNI(void, nativeSetDevicePixelRatio, JNIEnv*, jobject, jlong instance, jfloat ratio)
{
    view_from(instance).set_device_pixel_ratio(ratio);
}

LADYBIRD_JNI(void, nativeSetScreenSize, JNIEnv*, jobject, jlong instance, jint w, jint h)
{
    view_from(instance).set_screen_size(w, h);
}

LADYBIRD_JNI(void, nativeSetHasFocus, JNIEnv*, jobject, jlong instance, jboolean has_focus)
{
    view_from(instance).set_has_focus(has_focus);
}

LADYBIRD_JNI(void, nativeSetVisible, JNIEnv*, jobject, jlong instance, jboolean visible)
{
    view_from(instance).set_visible(visible);
}

LADYBIRD_JNI(void, nativeLoadURL, JNIEnv* env, jobject, jlong instance, jstring url)
{
    view_from(instance).load(string_from_jstring(env, url));
}

LADYBIRD_JNI(void, nativeLoadHtml, JNIEnv* env, jobject, jlong instance, jstring html)
{
    view_from(instance).load_html(string_from_jstring(env, html));
}

LADYBIRD_JNI(void, nativeReload, JNIEnv*, jobject, jlong instance)
{
    view_from(instance).reload();
}

LADYBIRD_JNI(void, nativeStopLoading, JNIEnv*, jobject, jlong instance)
{
    view_from(instance).stop_loading();
}

LADYBIRD_JNI(void, nativeTraverseHistory, JNIEnv*, jobject, jlong instance, jint delta)
{
    view_from(instance).traverse_history(delta);
}

// direction: 1 = zoom in, -1 = zoom out, 0 = reset. Returns the zoom level from before the change, which is what the
// view knows of until the Hub tells it the new one.
LADYBIRD_JNI(jfloat, nativeZoom, JNIEnv*, jobject, jlong instance, jint direction)
{
    auto& view = view_from(instance);
    view.zoom(direction);
    return static_cast<jfloat>(view.state().zoom_level);
}

// Pinch zoom, which the page shows by scaling its visual viewport.
LADYBIRD_JNI(void, nativePinch, JNIEnv*, jobject, jlong instance, jfloat focus_x, jfloat focus_y, jfloat scale_delta, jboolean continues_gesture)
{
    view_from(instance).pinch(focus_x, focus_y, scale_delta, continues_gesture);
}

// A step of a touch scroll gesture: the finger moving, the finger lifting, or the momentum of a flick. Phases are mirrored
// in WebViewImplementation.kt.
LADYBIRD_JNI(void, nativeScrollGesture, JNIEnv*, jobject, jlong instance, jint phase, jfloat x, jfloat y, jfloat raw_x, jfloat raw_y, jfloat delta_x, jfloat delta_y)
{
    auto gesture_phase = Web::ScrollGesturePhase::Ongoing;
    if (phase == 1)
        gesture_phase = Web::ScrollGesturePhase::Ended;
    else if (phase == 2)
        gesture_phase = Web::ScrollGesturePhase::Momentum;
    view_from(instance).scroll_gesture(gesture_phase, x, y, raw_x, raw_y, delta_x, delta_y);
}

// Mouse event types, mirrored in WebViewImplementation.kt.
LADYBIRD_JNI(void, nativeMouseEvent, JNIEnv*, jobject, jlong instance, jint event_type, jfloat x, jfloat y, jfloat raw_x, jfloat raw_y, jint button, jint wheel_delta_x, jint wheel_delta_y)
{
    auto& view = view_from(instance);
    auto mouse_button = static_cast<Web::UIEvents::MouseButton>(button);
    // A long press opens the context menu as a right click does, which LibWeb doesn't do for a touch.
    bool is_touch = mouse_button != Web::UIEvents::MouseButton::Secondary;
    switch (event_type) {
    case 0:
        view.mouse_event(Web::MouseEvent::Type::MouseDown, x, y, raw_x, raw_y, mouse_button, 0, 0, is_touch, 1);
        break;
    case 1:
        view.mouse_event(Web::MouseEvent::Type::MouseUp, x, y, raw_x, raw_y, mouse_button, 0, 0, is_touch, 1);
        break;
    case 2:
        view.mouse_event(Web::MouseEvent::Type::MouseMove, x, y, raw_x, raw_y, mouse_button, 0, 0, true, 0);
        break;
    case 3:
        view.mouse_event(Web::MouseEvent::Type::MouseWheel, x, y, raw_x, raw_y, Web::UIEvents::MouseButton::None, wheel_delta_x, wheel_delta_y, false, 0);
        break;
    case 4:
        // A double tap, which selects a word as a double click does.
        view.mouse_event(Web::MouseEvent::Type::MouseDown, x, y, raw_x, raw_y, mouse_button, 0, 0, true, 2);
        view.mouse_event(Web::MouseEvent::Type::MouseUp, x, y, raw_x, raw_y, mouse_button, 0, 0, true, 2);
        break;
    // Selecting text with a finger after a long press: a double click, held and dragged as a mouse does it, since the
    // drag of a touch scrolls rather than selects.
    case 5:
        view.mouse_event(Web::MouseEvent::Type::MouseDown, x, y, raw_x, raw_y, Web::UIEvents::MouseButton::Primary, 0, 0, false, 2);
        break;
    case 6:
        view.mouse_event(Web::MouseEvent::Type::MouseMove, x, y, raw_x, raw_y, Web::UIEvents::MouseButton::Primary, 0, 0, false, 0);
        break;
    case 7:
        view.mouse_event(Web::MouseEvent::Type::MouseUp, x, y, raw_x, raw_y, Web::UIEvents::MouseButton::Primary, 0, 0, false, 2);
        break;
    default:
        break;
    }
}

LADYBIRD_JNI(void, nativeKeyEvent, JNIEnv*, jobject, jlong instance, jboolean is_down, jint key, jint modifiers, jint code_point)
{
    view_from(instance).key_event(
        is_down ? Web::KeyEvent::Type::KeyDown : Web::KeyEvent::Type::KeyUp,
        static_cast<Web::UIEvents::KeyCode>(key),
        static_cast<Web::UIEvents::KeyModifier>(modifiers),
        static_cast<u32>(code_point));
}

LADYBIRD_JNI(void, nativeCommitText, JNIEnv* env, jobject, jlong instance, jstring text)
{
    view_from(instance).commit_text(Utf16String::from_utf8(string_from_jstring(env, text)));
}

LADYBIRD_JNI(void, nativePaste, JNIEnv*, jobject, jlong instance)
{
    view_from(instance).paste();
}

LADYBIRD_JNI(void, nativeAllowHostWithoutHttps, JNIEnv* env, jobject, jlong instance, jstring host)
{
    view_from(instance).allow_host_without_https(string_from_jstring(env, host));
}

LADYBIRD_JNI(void, nativeSetIsFullscreen, JNIEnv*, jobject, jlong instance, jboolean is_fullscreen)
{
    view_from(instance).set_is_fullscreen(is_fullscreen);
}

LADYBIRD_JNI(void, nativeDenyFullscreenWindow, JNIEnv*, jobject, jlong instance)
{
    view_from(instance).deny_fullscreen_window();
}

LADYBIRD_JNI(void, nativeExitFullscreen, JNIEnv*, jobject, jlong instance)
{
    view_from(instance).exit_fullscreen();
}

LADYBIRD_JNI(void, nativeTakeFullScreenshot, JNIEnv*, jobject, jlong instance, jlong request_id)
{
    view_from(instance).take_full_screenshot(request_id);
}

LADYBIRD_JNI(void, nativeRequestSelectedText, JNIEnv*, jobject, jlong instance, jlong request_id)
{
    view_from(instance).request_selected_text(request_id);
}

LADYBIRD_JNI(void, nativeTranslateTo, JNIEnv* env, jobject, jlong instance, jstring language)
{
    view_from(instance).translate_to(string_from_jstring(env, language));
}

LADYBIRD_JNI(void, nativeShowOriginal, JNIEnv*, jobject, jlong instance)
{
    view_from(instance).show_original();
}

LADYBIRD_JNI(void, nativeDownloadTranslationLanguages, JNIEnv* env, jobject, jlong instance, jstring language)
{
    view_from(instance).download_translation_languages(string_from_jstring(env, language));
}

LADYBIRD_JNI(void, nativeRequestPageContent, JNIEnv*, jobject, jlong instance, jlong request_id)
{
    view_from(instance).request_page_content(request_id);
}

LADYBIRD_JNI(void, nativeRequestContextMenuImage, JNIEnv*, jobject, jlong instance)
{
    view_from(instance).request_context_menu_image();
}

LADYBIRD_JNI(void, nativeSelectAll, JNIEnv*, jobject, jlong instance)
{
    view_from(instance).select_all();
}

LADYBIRD_JNI(void, nativeAutofill, JNIEnv* env, jobject, jlong instance, jlong document_namespace_id, jlong document_local_id, jlongArray field_ids, jobjectArray texts)
{
    auto count = env->GetArrayLength(field_ids);
    VERIFY(env->GetArrayLength(texts) == count);
    Vector<jlong> ids;
    ids.resize(count);
    env->GetLongArrayRegion(field_ids, 0, count, ids.data());

    Vector<Web::HTML::AutofillValue> values;
    for (jsize i = 0; i < count; ++i) {
        // NB: Not through UTF-8, as JNI's form of it differs from the standard one.
        auto text = static_cast<jstring>(env->GetObjectArrayElement(texts, i));
        auto length = env->GetStringLength(text);
        Vector<char16_t> code_units;
        code_units.resize(length);
        env->GetStringRegion(text, 0, length, reinterpret_cast<jchar*>(code_units.data()));
        env->DeleteLocalRef(text);
        values.append({ ids[i], Utf16String::from_utf16({ code_units.data(), code_units.size() }) });
    }
    view_from(instance).autofill({ static_cast<u64>(document_namespace_id), static_cast<u64>(document_local_id) }, move(values));
}

LADYBIRD_JNI(void, nativeAlertClosed, JNIEnv*, jobject, jlong instance)
{
    view_from(instance).alert_closed();
}

LADYBIRD_JNI(void, nativeConfirmClosed, JNIEnv*, jobject, jlong instance, jboolean accepted)
{
    view_from(instance).confirm_closed(accepted);
}

LADYBIRD_JNI(void, nativePromptClosed, JNIEnv* env, jobject, jlong instance, jstring response)
{
    Optional<Utf16String> value;
    if (response)
        value = Utf16String::from_utf8(string_from_jstring(env, response));
    view_from(instance).prompt_closed(move(value));
}

LADYBIRD_JNI(void, nativeSelectDropdownClosed, JNIEnv*, jobject, jlong instance, jint selected_id)
{
    Optional<u32> value;
    if (selected_id >= 0)
        value = static_cast<u32>(selected_id);
    view_from(instance).select_dropdown_closed(value);
}

// NB: Not through UTF-8, as JNI's form of it differs from the standard one.
static Utf16String utf16_string_from_jstring(JNIEnv* env, jstring string)
{
    auto length = env->GetStringLength(string);
    Vector<char16_t> code_units;
    code_units.resize(length);
    env->GetStringRegion(string, 0, length, reinterpret_cast<jchar*>(code_units.data()));
    return Utf16String::from_utf16({ code_units.data(), code_units.size() });
}

// The files' names and their file descriptors, which this takes over. The Hub reads them.
LADYBIRD_JNI(void, nativeFilePickerClosed, JNIEnv* env, jobject, jlong instance, jobjectArray names, jintArray fds)
{
    auto count = env->GetArrayLength(fds);
    Vector<jint> descriptors;
    descriptors.resize(count);
    env->GetIntArrayRegion(fds, 0, count, descriptors.data());

    Vector<Web::HTML::SelectedFile> files;
    for (jsize i = 0; i < count; ++i) {
        auto name = static_cast<jstring>(env->GetObjectArrayElement(names, i));
        files.empend(utf16_string_from_jstring(env, name), IPC::File::adopt_fd(descriptors[i]));
        env->DeleteLocalRef(name);
    }
    view_from(instance).file_picker_closed(move(files));
}

LADYBIRD_JNI(void, nativeColorPickerUpdate, JNIEnv*, jobject, jlong instance, jint argb)
{
    view_from(instance).color_picker_update(Color::from_bgra(static_cast<u32>(argb) | 0xff000000));
}

LADYBIRD_JNI(void, nativeColorPickerClosed, JNIEnv*, jobject, jlong instance, jboolean picked, jint argb)
{
    Optional<Color> color;
    if (picked)
        color = Color::from_bgra(static_cast<u32>(argb) | 0xff000000);
    view_from(instance).color_picker_closed(color);
}

LADYBIRD_JNI(void, nativeDatePickerClosed, JNIEnv* env, jobject, jlong instance, jstring value)
{
    Optional<Utf16String> picked;
    if (value)
        picked = utf16_string_from_jstring(env, value);
    view_from(instance).date_picker_closed(move(picked));
}

// Outcomes as Web::Permissions::PromptOutcome has them.
LADYBIRD_JNI(void, nativeAnswerPermissionRequest, JNIEnv*, jobject, jlong instance, jlong answer_id, jint outcome)
{
    view_from(instance).answer_permission_request(static_cast<u64>(answer_id), static_cast<Web::Permissions::PromptOutcome>(outcome));
}

LADYBIRD_JNI(void, nativeAnswerPasskeyChoice, JNIEnv*, jobject, jlong instance, jlong answer_id, jint index)
{
    Optional<u32> chosen;
    if (index >= 0)
        chosen = static_cast<u32>(index);
    view_from(instance).answer_passkey_choice(static_cast<u64>(answer_id), chosen);
}

LADYBIRD_JNI(void, nativeFindInPage, JNIEnv* env, jobject, jlong instance, jstring query)
{
    view_from(instance).find_in_page(Utf16String::from_utf8(string_from_jstring(env, query)));
}

LADYBIRD_JNI(void, nativeFindInPageNext, JNIEnv*, jobject, jlong instance)
{
    view_from(instance).find_in_page_next();
}

LADYBIRD_JNI(void, nativeFindInPagePrevious, JNIEnv*, jobject, jlong instance)
{
    view_from(instance).find_in_page_previous();
}

LADYBIRD_JNI(void, nativeFindInPageEnd, JNIEnv*, jobject, jlong instance)
{
    view_from(instance).find_in_page_end();
}

// surface is the Java view's Surface (or null when it goes away). Frames are presented straight into it.
LADYBIRD_JNI(void, nativeSetSurface, JNIEnv* env, jobject, jlong instance, jobject surface)
{
    view_from(instance).set_surface(surface ? ANativeWindow_fromSurface(env, surface) : nullptr);
}

LADYBIRD_JNI(void, nativeSetPresentationPaused, JNIEnv*, jobject, jlong instance, jboolean paused)
{
    view_from(instance).set_presentation_paused(paused);
}
