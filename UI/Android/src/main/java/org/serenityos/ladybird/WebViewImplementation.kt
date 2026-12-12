/**
 * Copyright (c) 2023, Andrew Kaster <akaster@serenityos.org>
 *
 * SPDX-License-Identifier: BSD-2-Clause
 */

package org.serenityos.ladybird

import android.graphics.Bitmap
import android.graphics.Rect

/**
 * Wrapper around WebView::ViewImplementation for use by Kotlin.
 *
 * Every callback from native code arrives on the main thread (the UI process runs its
 * Core::EventLoop on the Android main looper).
 */
class WebViewImplementation(private val view: WebView) {
    // Instance Pointer to native object, very unsafe :)
    private var nativeInstance: Long = 0

    val isInitialized get() = nativeInstance != 0L
    val instance get() = nativeInstance

    /**
     * Creates the view in the Hub. With a view ID, shows a view that the Hub already made, such as one a page opened
     * with window.open().
     */
    fun initialize(isPrivate: Boolean, existingViewId: Long = -1) {
        nativeInstance = nativeObjectInit(isPrivate, existingViewId, view.resources.displayMetrics.density, displayRefreshRate())
    }

    /** The fastest the display refreshes at its resolution. The Compositor follows the display's actual refreshes. */
    private fun displayRefreshRate(): Float {
        val display = view.context.display ?: return 60f
        val mode = display.mode
        return display.supportedModes
            .filter { it.physicalWidth == mode.physicalWidth && it.physicalHeight == mode.physicalHeight }
            .maxOfOrNull { it.refreshRate } ?: display.refreshRate
    }

    fun dispose() {
        if (nativeInstance == 0L)
            return
        nativeObjectDispose(nativeInstance)
        nativeInstance = 0
    }

    /** What the Hub keeps of a tab that it asked to unload, or -1 if it changed its mind. */
    fun keepStateForDiscarding(): Long = nativeKeepStateForDiscarding(nativeInstance)
    fun restoreStateOfDiscardedTab(id: Long) = nativeRestoreStateOfDiscardedTab(nativeInstance, id)
    fun declineDiscard() = nativeDeclineDiscard(nativeInstance)

    /** What a page names this tab by when it opens a view in it. */
    val handle: String get() = nativeViewId(nativeInstance).toString()

    fun loadURL(url: String) {
        view.autofill.cancel()
        nativeLoadURL(nativeInstance, url)
    }

    /** Shows a page of the browser's own, as about:srcdoc. */
    fun loadHtml(html: String) {
        view.autofill.cancel()
        nativeLoadHtml(nativeInstance, html)
    }

    fun reload() {
        view.autofill.cancel()
        nativeReload(nativeInstance)
    }

    fun stopLoading() = nativeStopLoading(nativeInstance)
    fun traverseHistory(delta: Int) {
        view.autofill.cancel()
        nativeTraverseHistory(nativeInstance, delta)
    }

    fun zoom(direction: Int): Float = nativeZoom(nativeInstance, direction)
    fun pinch(focusX: Float, focusY: Float, scaleDelta: Float, continuesGesture: Boolean) =
        nativePinch(nativeInstance, focusX, focusY, scaleDelta, continuesGesture)
    fun findInPage(query: String) = nativeFindInPage(nativeInstance, query)
    fun findInPageNext() = nativeFindInPageNext(nativeInstance)
    fun findInPagePrevious() = nativeFindInPagePrevious(nativeInstance)
    fun findInPageEnd() = nativeFindInPageEnd(nativeInstance)
    fun commitText(text: String) = nativeCommitText(nativeInstance, text)
    fun paste() = nativePaste(nativeInstance)
    fun selectAll() = nativeSelectAll(nativeInstance)
    fun setIsFullscreen(isFullscreen: Boolean) = nativeSetIsFullscreen(nativeInstance, isFullscreen)
    fun denyFullscreenWindow() = nativeDenyFullscreenWindow(nativeInstance)
    fun exitFullscreen() = nativeExitFullscreen(nativeInstance)
    fun takeFullScreenshot(requestId: Long) = nativeTakeFullScreenshot(nativeInstance, requestId)
    fun requestSelectedText(requestId: Long) = nativeRequestSelectedText(nativeInstance, requestId)
    fun requestPageContent(requestId: Long) = nativeRequestPageContent(nativeInstance, requestId)
    /** Asks the page for the image of the last image context menu, which comes to the activity's onCopiedImage. */
    fun requestContextMenuImage() = nativeRequestContextMenuImage(nativeInstance)
    fun translateTo(language: String) = nativeTranslateTo(nativeInstance, language)
    fun showOriginal() = nativeShowOriginal(nativeInstance)
    fun downloadTranslationLanguages(language: String) = nativeDownloadTranslationLanguages(nativeInstance, language)
    fun allowHostWithoutHttps(host: String) = nativeAllowHostWithoutHttps(nativeInstance, host)

    /** Fills fields of a document of the page, which nothing happens to if it is no longer there. */
    fun autofill(document: PageAutofill.DocumentId, fields: LongArray, values: Array<String>) =
        nativeAutofill(nativeInstance, document.namespaceId, document.localId, fields, values)
    fun drawIntoBitmap(bitmap: Bitmap) = nativeDrawIntoBitmap(nativeInstance, bitmap)
    fun setSurface(surface: android.view.Surface?) = nativeSetSurface(nativeInstance, surface)
    fun setPresentationPaused(paused: Boolean) = nativeSetPresentationPaused(nativeInstance, paused)
    /** A step of a touch scroll gesture, in CSS pixels, with one of the SCROLL_* phases. */
    fun scrollGesture(phase: Int, x: Float, y: Float, rawX: Float, rawY: Float, deltaX: Float, deltaY: Float) =
        nativeScrollGesture(nativeInstance, phase, x, y, rawX, rawY, deltaX, deltaY)
        fun setViewportGeometry(w: Int, h: Int) = nativeSetViewportGeometry(nativeInstance, w, h)
    fun setDevicePixelRatio(ratio: Float) = nativeSetDevicePixelRatio(nativeInstance, ratio)
    fun setScreenSize(w: Int, h: Int) = nativeSetScreenSize(nativeInstance, w, h)
    fun setHasFocus(focus: Boolean) = nativeSetHasFocus(nativeInstance, focus)
    fun setVisible(visible: Boolean) = nativeSetVisible(nativeInstance, visible)

    fun mouseEvent(type: Int, x: Float, y: Float, rawX: Float, rawY: Float, button: Int, wheelX: Int = 0, wheelY: Int = 0) =
        nativeMouseEvent(nativeInstance, type, x, y, rawX, rawY, button, wheelX, wheelY)

    fun keyEvent(down: Boolean, key: Int, modifiers: Int, codePoint: Int) =
        nativeKeyEvent(nativeInstance, down, key, modifiers, codePoint)

    fun alertClosed() = nativeAlertClosed(nativeInstance)
    fun confirmClosed(accepted: Boolean) = nativeConfirmClosed(nativeInstance, accepted)
    fun promptClosed(response: String?) = nativePromptClosed(nativeInstance, response)
    fun selectDropdownClosed(id: Int) = nativeSelectDropdownClosed(nativeInstance, id)

    /** The files the user chose, by name, and their file descriptors, which this takes over. */
    fun filePickerClosed(names: Array<String>, fds: IntArray) {
        if (!isInitialized) {
            fds.forEach { android.os.ParcelFileDescriptor.adoptFd(it).close() }
            return
        }
        nativeFilePickerClosed(nativeInstance, names, fds)
    }

    /** Shows the page the color that the user is picking, which fires its input events. */
    fun colorPickerUpdate(color: Int) {
        if (isInitialized)
            nativeColorPickerUpdate(nativeInstance, color)
    }

    /** The color the user picked, as an ARGB color, or null if they picked none. */
    fun colorPickerClosed(color: Int?) {
        if (isInitialized)
            nativeColorPickerClosed(nativeInstance, color != null, color ?: 0)
    }

    /** The value in the form the input takes, an empty one to clear it, or null if the user picked nothing. */
    fun datePickerClosed(value: String?) {
        if (isInitialized)
            nativeDatePickerClosed(nativeInstance, value)
    }

    /** One of the PROMPT_* outcomes. */
    fun answerPermissionRequest(answerId: Long, outcome: Int) {
        if (isInitialized)
            nativeAnswerPermissionRequest(nativeInstance, answerId, outcome)
    }

    /** The index of the option the user chose for [onRequestPasskeyChoice], or -1 for none. */
    fun answerPasskeyChoice(answerId: Long, index: Int) {
        if (isInitialized)
            nativeAnswerPasskeyChoice(nativeInstance, answerId, index)
    }

    // Functions called from native code. These need block bodies: an expression body returning `Unit?`
    // compiles to a method returning Object, which doesn't match the "...V" signatures JNI looks up.
    fun invalidateLayout() {
        view.onFrameReady()
    }

    fun onLoadStart(url: String, isRedirect: Boolean) {
        // A new document starts without a focused input; the old page won't tell us its input lost focus.
        if (view.isFocusedEditable)
            view.onFocusedEditableChange(false, "")
        view.autofill.onNavigation()
        view.client?.onLoadStart(url, isRedirect)
    }

    fun onLoadFinish(url: String, isErrorPage: Boolean) {
        view.client?.onLoadFinish(url, isErrorPage)
    }

    private var currentUrl = ""

    fun onUrlChange(url: String) {
        if (url != currentUrl)
            view.autofill.onNavigation()
        currentUrl = url
        view.client?.onUrlChange(url)
    }

    fun onTitleChange(title: String) {
        view.client?.onTitleChange(title)
    }

    fun onFaviconChange(pixels: IntArray, width: Int, height: Int) {
        val bitmap = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
        view.client?.onFaviconChange(bitmap)
    }

    fun onNavigationButtonsStateChanged(back: Boolean, forward: Boolean) {
        view.client?.onNavigationButtonsStateChanged(back, forward)
    }

    fun onThemeColorChange(color: Int) {
        view.client?.onThemeColorChange(color)
    }

    fun onScrolledToTopChange(scrolledToTop: Boolean) {
        view.isScrolledToTop = scrolledToTop
    }

    fun onFocusedEditableChange(editable: Boolean, inputType: String) {
        view.onFocusedEditableChange(editable, inputType)
    }

    /** A form of which the user focused a field, or if it's submitted, one that they sent a password, an address or a card with. */
    fun onAutofillForm(
        documentNamespaceId: Long, documentLocalId: Long, scheme: String, host: String,
        ids: LongArray, texts: Array<String>, rects: IntArray, focusedIndex: Int, submitted: Boolean
    ) {
        val fields = ids.mapIndexed { i, id ->
            PageAutofill.Field(
                id, texts[i * 6], texts[i * 6 + 1], texts[i * 6 + 2], texts[i * 6 + 3], texts[i * 6 + 4], texts[i * 6 + 5],
                Rect(rects[i * 4], rects[i * 4 + 1], rects[i * 4 + 2], rects[i * 4 + 3]), i == focusedIndex
            )
        }
        val form = PageAutofill.Form(PageAutofill.DocumentId(documentNamespaceId, documentLocalId), "$scheme://$host", fields)
        if (submitted)
            view.autofill.onFormSubmit(form)
        else
            view.autofill.onFormChange(form)
    }

    fun onNoAutofillForm() {
        view.autofill.onFormChange(null)
    }

    fun onNewWebView(activate: Boolean, pageIndex: Long): String? {
        return view.client?.onNewWebView(activate, pageIndex)
    }

    fun onClose() {
        view.client?.onCloseRequested()
    }

    fun onActivateTab() {
        view.client?.onActivateRequested()
    }

    fun onContextMenu(kind: Int, url: String?, x: Int, y: Int, hasImage: Boolean) {
        // A long press on the text of a page or of a text field selects it, rather than opening a menu: a toolbar offers
        // what can be done with the selection once the finger lifts, as in Android's own text fields.
        if ((kind == CONTEXT_MENU_PAGE || kind == CONTEXT_MENU_EDITABLE) && view.startTextSelection(editable = kind == CONTEXT_MENU_EDITABLE))
            return
        view.client?.onContextMenu(kind, url, x, y, hasImage)
    }

    fun onRequestAlert(message: String) {
        view.client?.onRequestAlert(message) ?: alertClosed()
    }

    fun onRequestConfirm(message: String) {
        view.client?.onRequestConfirm(message) ?: confirmClosed(false)
    }

    fun onRequestPrompt(message: String, default: String) {
        view.client?.onRequestPrompt(message, default) ?: promptClosed(null)
    }

    fun onRequestSelectDropdown(labels: Array<String>, ids: IntArray, enabled: BooleanArray, selectedIndex: Int) {
        view.client?.onRequestSelectDropdown(labels, ids, enabled, selectedIndex) ?: selectDropdownClosed(-1)
    }

    fun onRequestFilePicker(types: Array<String>, multiple: Boolean) {
        view.client?.onRequestFilePicker(types, multiple) ?: filePickerClosed(emptyArray(), IntArray(0))
    }

    fun onRequestColorPicker(color: Int) {
        view.client?.onRequestColorPicker(color) ?: colorPickerClosed(null)
    }

    fun onRequestDatePicker(type: String, value: String, minimum: String, maximum: String) {
        view.client?.onRequestDatePicker(type, value, minimum, maximum) ?: datePickerClosed(null)
    }

    fun onRequestPermission(answerId: Long, permission: Int, origin: String, systemDenied: Boolean) {
        view.client?.onRequestPermission(answerId, permission, origin, systemDenied) ?: answerPermissionRequest(answerId, PROMPT_CANCELLED)
    }

    fun onCancelPermissionPrompt() {
        view.client?.onCancelPermissionPrompt()
    }

    fun onRequestPasskeyChoice(answerId: Long, kind: Int, rpId: String, options: Array<String>) {
        view.client?.onRequestPasskeyChoice(answerId, kind, rpId, options) ?: answerPasskeyChoice(answerId, -1)
    }

    fun onDismissPasskeyPrompt() {
        view.client?.onDismissPasskeyPrompt()
    }

    fun onWebContentCrashed() {
        view.client?.onWebContentCrashed()
    }

    fun onDiscardRequested() {
        view.client?.onDiscardRequested()
    }

    fun onFindInPageResult(currentIndex: Int, totalMatches: Int) {
        view.client?.onFindInPageResult(currentIndex, totalMatches)
    }

    /** The page asks for the window to fill the screen, or is done with that. */
    fun onFullscreenWindow(enter: Boolean) {
        view.client?.onFullscreenWindow(enter)
    }

    /** The file with a picture of the whole page, or null if there's none. */
    fun onFullScreenshot(requestId: Long, path: String?) {
        view.client?.onFullScreenshot(requestId, path)
    }

    fun onSelectedText(requestId: Long, text: String?) = view.onSelectedText(requestId, text)

    // Called from native code.
    fun onTranslationStateChange(offered: Boolean, translated: Boolean, languages: Array<String>, needsDownload: BooleanArray, downloading: BooleanArray, target: String?) {
        val targets = languages.indices.map { Tab.TranslationTarget(languages[it], needsDownload[it], downloading[it]) }
        view.client?.onTranslationStateChange(Tab.TranslationState(offered, translated, targets, target))
    }

    // Called from native code.
    fun onPageContent(requestId: Long, url: String?, manifestUrl: String?, title: String?, html: String?) {
        view.client?.onPageContent(requestId, url, manifestUrl, title, html)
    }

    // Functions implemented in native code
    private external fun nativeObjectInit(isPrivate: Boolean, existingViewId: Long, devicePixelRatio: Float, refreshRate: Float): Long
    private external fun nativeObjectDispose(instance: Long)
    private external fun nativeViewId(instance: Long): Long

    private external fun nativeDrawIntoBitmap(instance: Long, bitmap: Bitmap)
    private external fun nativeSetSurface(instance: Long, surface: android.view.Surface?)
    private external fun nativeKeepStateForDiscarding(instance: Long): Long
    private external fun nativeRestoreStateOfDiscardedTab(instance: Long, id: Long)
    private external fun nativeDeclineDiscard(instance: Long)
    private external fun nativeSetPresentationPaused(instance: Long, paused: Boolean)
    private external fun nativeSetViewportGeometry(instance: Long, w: Int, h: Int)
    private external fun nativeSetDevicePixelRatio(instance: Long, ratio: Float)
    private external fun nativeSetScreenSize(instance: Long, w: Int, h: Int)
    private external fun nativeSetHasFocus(instance: Long, focus: Boolean)
    private external fun nativeSetVisible(instance: Long, visible: Boolean)
    private external fun nativeLoadURL(instance: Long, url: String)
    private external fun nativeLoadHtml(instance: Long, html: String)
    private external fun nativeReload(instance: Long)
    private external fun nativeStopLoading(instance: Long)
    private external fun nativeTraverseHistory(instance: Long, delta: Int)
    private external fun nativeZoom(instance: Long, direction: Int): Float
    private external fun nativeScrollGesture(instance: Long, phase: Int, x: Float, y: Float, rawX: Float, rawY: Float, deltaX: Float, deltaY: Float)
    private external fun nativeMouseEvent(instance: Long, type: Int, x: Float, y: Float, rawX: Float, rawY: Float, button: Int, wheelX: Int, wheelY: Int)
    private external fun nativeKeyEvent(instance: Long, down: Boolean, key: Int, modifiers: Int, codePoint: Int)
    private external fun nativeAlertClosed(instance: Long)
    private external fun nativeConfirmClosed(instance: Long, accepted: Boolean)
    private external fun nativePromptClosed(instance: Long, response: String?)
    private external fun nativeSelectDropdownClosed(instance: Long, id: Int)
    private external fun nativeFilePickerClosed(instance: Long, names: Array<String>, fds: IntArray)
    private external fun nativeColorPickerUpdate(instance: Long, color: Int)
    private external fun nativeColorPickerClosed(instance: Long, picked: Boolean, color: Int)
    private external fun nativeDatePickerClosed(instance: Long, value: String?)
    private external fun nativeAnswerPermissionRequest(instance: Long, answerId: Long, outcome: Int)
    private external fun nativeAnswerPasskeyChoice(instance: Long, answerId: Long, index: Int)
    private external fun nativePinch(instance: Long, focusX: Float, focusY: Float, scaleDelta: Float, continuesGesture: Boolean)
    private external fun nativeFindInPage(instance: Long, query: String)
    private external fun nativeFindInPageNext(instance: Long)
    private external fun nativeFindInPagePrevious(instance: Long)
    private external fun nativeFindInPageEnd(instance: Long)
    private external fun nativeCommitText(instance: Long, text: String)
    private external fun nativePaste(instance: Long)
    private external fun nativeSelectAll(instance: Long)
    private external fun nativeSetIsFullscreen(instance: Long, isFullscreen: Boolean)
    private external fun nativeDenyFullscreenWindow(instance: Long)
    private external fun nativeExitFullscreen(instance: Long)
    private external fun nativeTakeFullScreenshot(instance: Long, requestId: Long)
    private external fun nativeRequestSelectedText(instance: Long, requestId: Long)
    private external fun nativeRequestPageContent(instance: Long, requestId: Long)
    private external fun nativeRequestContextMenuImage(instance: Long)
    private external fun nativeTranslateTo(instance: Long, language: String)
    private external fun nativeShowOriginal(instance: Long)
    private external fun nativeDownloadTranslationLanguages(instance: Long, language: String)
    private external fun nativeAllowHostWithoutHttps(instance: Long, host: String)
    private external fun nativeAutofill(instance: Long, documentNamespaceId: Long, documentLocalId: Long, fields: LongArray, values: Array<String>)

    companion object {
        const val MOUSE_DOWN = 0
        const val MOUSE_UP = 1
        const val MOUSE_MOVE = 2
        const val MOUSE_WHEEL = 3
        const val MOUSE_DOUBLE_CLICK = 4
        /** A double click that's held and dragged as with a mouse, which selects text. */
        const val MOUSE_SELECT_DOWN = 5
        const val MOUSE_SELECT_MOVE = 6
        const val MOUSE_SELECT_UP = 7

        // Scroll gesture phases, mirrored in WebViewImplementationNativeJNI.cpp.
        const val SCROLL_ONGOING = 0
        const val SCROLL_ENDED = 1
        const val SCROLL_MOMENTUM = 2

        const val BUTTON_NONE = 0
        const val BUTTON_PRIMARY = 1
        const val BUTTON_SECONDARY = 2

        const val CONTEXT_MENU_PAGE = 0
        const val CONTEXT_MENU_LINK = 1
        const val CONTEXT_MENU_IMAGE = 2
        const val CONTEXT_MENU_EDITABLE = 3

        // Web::Permissions::PermissionName and PromptOutcome.
        const val PERMISSION_CAMERA = 0
        const val PERMISSION_GEOLOCATION = 1
        const val PERMISSION_MICROPHONE = 2
        const val PERMISSION_NOTIFICATIONS = 3
        const val PROMPT_ALLOW_ALWAYS = 0
        const val PROMPT_ALLOW_ONCE = 1
        const val PROMPT_BLOCK = 2
        const val PROMPT_DISMISSED = 3
        const val PROMPT_CANCELLED = 5

        const val COLOR_SCHEME_AUTO = 0
        const val COLOR_SCHEME_DARK = 1
        const val COLOR_SCHEME_LIGHT = 2

        /** Turns omnibox text into a URL (adding https:// or building a search URL), or null if it can't. */
        fun sanitizeURL(text: String, searchEngine: String): String? = nativeSanitizeURL(text, searchEngine)
        /** The search engine's URL for the text, even if the text looks like an address, or null if it can't. */
        fun searchURL(text: String, searchEngine: String): String? = nativeSearchURL(text, searchEngine)
        fun searchEngineNames(): Array<String> = nativeSearchEngineNames()
        fun userAgent(mobile: Boolean): String = nativeUserAgent(mobile)
        /** The user agent belongs to the browser, so this changes it for every tab. */
        fun setMobileUserAgent(mobile: Boolean) = nativeSetMobileUserAgent(mobile)
        fun forgetStateOfDiscardedTab(id: Long) = nativeForgetStateOfDiscardedTab(id)
        /** Forgets incognito cookies and site storage; call when the last incognito tab has closed. */
        fun clearPrivateBrowsingData() = nativeClearPrivateBrowsingData()

        /*
         * We use a static class initializer to allow the native code to cache some
         * field offsets. This native function looks up and caches interesting
         * class/field/method IDs. Throws on failure.
         */
        private external fun nativeClassInit()
        private external fun nativeSanitizeURL(text: String, searchEngine: String): String?
        private external fun nativeSearchURL(text: String, searchEngine: String): String?
        private external fun nativeSearchEngineNames(): Array<String>
        private external fun nativeUserAgent(mobile: Boolean): String
        private external fun nativeSetMobileUserAgent(mobile: Boolean)
        private external fun nativeClearPrivateBrowsingData()
        private external fun nativeForgetStateOfDiscardedTab(id: Long)

        init {
            nativeClassInit()
        }
    }
}
