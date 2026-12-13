/**
 * Copyright (c) 2025, the Ladybird developers.
 *
 * SPDX-License-Identifier: BSD-2-Clause
 */

package org.serenityos.ladybird

import android.content.Context
import android.content.MutableContextWrapper
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.ViewGroup

/** What the browser UI needs to hear from a tab. Implemented by LadybirdActivity. */
interface TabHost {
    fun onTabStateChanged(tab: Tab)
    fun onTabNavigated(tab: Tab, url: String, title: String)
    /** The tab shows an error page for the address in [Tab.url]. */
    fun onTabLoadFailed(tab: Tab)
    fun onTabRequestsNewTab(opener: Tab, activate: Boolean, pageIndex: Long): Tab?
    fun onTabRequestsClose(tab: Tab)
    fun onTabRequestsActivate(tab: Tab)
    fun onTabContextMenu(tab: Tab, kind: Int, url: String?, hasImage: Boolean)
    fun onTabAlert(tab: Tab, message: String)
    fun onTabConfirm(tab: Tab, message: String)
    fun onTabPrompt(tab: Tab, message: String, default: String)
    fun onTabSelectDropdown(tab: Tab, labels: Array<String>, ids: IntArray, enabled: BooleanArray, selectedIndex: Int)
    fun onTabFilePicker(tab: Tab, types: Array<String>, multiple: Boolean)
    fun onTabColorPicker(tab: Tab, color: Int)
    fun onTabDatePicker(tab: Tab, type: String, value: String, minimum: String, maximum: String)
    fun onTabPermissionRequest(tab: Tab, answerId: Long, permission: Int, origin: String, systemDenied: Boolean)
    fun onTabCancelPermissionPrompt(tab: Tab)
    fun onTabPasskeyChoice(tab: Tab, answerId: Long, kind: Int, rpId: String, options: Array<String>)
    fun onTabDismissPasskeyPrompt(tab: Tab)
    fun onTabCrashed(tab: Tab)
    fun isTabActive(tab: Tab): Boolean
    fun onTabDownload(tab: Tab, url: String, contentDisposition: String, mimeType: String)
    fun onTabFindResult(tab: Tab, currentIndex: Int, totalMatches: Int)
    fun onTabFullscreenWindow(tab: Tab, enter: Boolean)
    fun onTabFullScreenshot(tab: Tab, requestId: Long, path: String?)
    fun onTabSearchText(tab: Tab, text: String)
    fun configureNewView(tab: Tab, view: WebView)
    fun onTabPullToRefresh(tab: Tab, progress: Float)
    fun onTabPullToRefreshEnd(tab: Tab, refresh: Boolean)
}

/**
 * One browser tab. A tab may have no WebView: a fresh new tab shows the native new tab page, and a
 * background tab whose WebContent process was reclaimed ("discarded") reloads its URL when shown again.
 */
class Tab(
    val id: Long,
    /** The activity, which Android can replace by a new one. */
    private var host: TabHost,
    var url: String = NEW_TAB_URL,
    var title: String = "",
    /** The tab that opened this one (window.open or target=_blank); closing it returns there. */
    var openerId: Long? = null,
    /** Incognito tabs keep cookies and site storage in memory only, and stay out of history and saved tabs. */
    val isIncognito: Boolean = false,
    /** The [TabGroup] the tab is in, if any. */
    var groupId: Long? = null,
) : WebViewClient {
    var view: WebView? = null
        private set
    var favicon: Bitmap? = null
    var thumbnail: Bitmap? = null
    var themeColor: Int? = null
    var canGoBack = false
    var canGoForward = false
    var isLoading = false
    var loadProgress = 0f
    var isCrashed = false
    /** The page failed to load and Ladybird shows its error page (whose own URL is about:error). */
    var isErrorPage = false
    var zoomLevel = 1f
    /** The page whose article the tab shows in reader view, while it's on the reader page. */
    var readerOf: String? = null
    val isReaderView get() = readerOf != null && url == ABOUT_SRCDOC
    /** The address to share or keep: a reader page's is that of the page it was made from. */
    val pageUrl get() = if (isReaderView) readerOf!! else url
    /** The installed site that this tab shows as an app, without the browser's address bar. */
    var webApp: WebApp? = null
    /** What the app that opened this tab as a custom tab asked of it, until the user takes the tab into the browser. */
    var customTab: CustomTab? = null
    /** The URL of the document on screen, as opposed to [url], which may be a navigation still in progress. */
    private var committedUrl: String? = null
    /**
     * The address a load was asked for, until the page reaches it. A tab's view starts on about:blank before it goes
     * there, which the address bar shouldn't show in the meantime.
     */
    private var navigatingTo: String? = null

    /**
     * What the page on screen asked for that the user can stop: dialogs (alert(), confirm(), prompt()) and downloads
     * it started itself. A new document starts again, but not a change of the address within one (pushState).
     */
    var pageDialogCount = 0
    var blocksPageDialogs = false
    var pageDownloadCount = 0
    var allowsPageDownloads = false
    var blocksPageDownloads = false

    /** Whether this is the start of a new view on its way to the address it was asked for. */
    private fun isBlankOnTheWay(url: String) = url == ABOUT_BLANK && navigatingTo != null && navigatingTo != ABOUT_BLANK
    /** What the Hub keeps of the tab while it's unloaded, such as its sessionStorage, or -1. */
    private var discardedStateId = -1L
    var lastActive = SystemClock.elapsedRealtime()
    private var pendingResources = 0
    private var peakResources = 0

    val isNewTabPage get() = url == NEW_TAB_URL && view == null
    val displayTitle get() = title.ifBlank { if (url == NEW_TAB_URL) "New tab" else url }

    /**
     * Creates the WebView (and its view in the Hub) on demand. With a view ID, shows a view the Hub already made for a
     * page this tab's opener opened.
     */
    fun ensureView(context: Context, existingViewId: Long = -1): WebView {
        view?.let { return it }
        val newView = WebView(MutableContextWrapper(context))
        newView.client = this
        newView.initialize(isIncognito, existingViewId)
        if (discardedStateId >= 0) {
            newView.impl.restoreStateOfDiscardedTab(discardedStateId)
            discardedStateId = -1
        }
        newView.isIncognito = isIncognito
        view = newView
        isCrashed = false
        zoomLevel = 1f
        host.configureNewView(this, newView)
        return newView
    }

    fun load(context: Context, target: String) {
        url = target
        navigatingTo = target
        val v = ensureView(context)
        v.loadURL(target)
        isLoading = true
        loadProgress = 0.1f
        host.onTabStateChanged(this)
    }

    /** Shows the reader view of a page. */
    fun loadReaderView(context: Context, html: String, sourceUrl: String) {
        readerOf = sourceUrl
        url = ABOUT_SRCDOC
        navigatingTo = ABOUT_SRCDOC
        ensureView(context).impl.loadHtml(html)
        isLoading = true
        loadProgress = 0.1f
        host.onTabStateChanged(this)
    }

    /** Takes the page off screen, for the activity that replaces this one to show it. */
    fun detach() {
        val v = view ?: return
        (v.parent as? ViewGroup)?.removeView(v)
    }

    /** Moves the tab to the activity that replaces the one it was in. */
    fun moveTo(newHost: TabHost, context: Context) {
        host = newHost
        val v = view ?: return
        detach()
        (v.context as MutableContextWrapper).baseContext = context
        // The activity before gave out the ID, and the new one may give it to another view.
        v.autofillId = null
    }

    /** Frees the WebView and its process but keeps what's needed to restore the page later. */
    fun discard() {
        val v = view ?: return
        if (thumbnail == null)
            thumbnail = v.captureThumbnail(THUMBNAIL_WIDTH)
        v.dispose()
        view = null
        failPageContentRequests()
        isLoading = false
        canGoForward = false
    }

    fun close() {
        discard()
        if (discardedStateId >= 0) {
            WebViewImplementation.forgetStateOfDiscardedTab(discardedStateId)
            discardedStateId = -1
        }
    }

    /** A language the page can be translated into, perhaps once Android downloads it. */
    class TranslationTarget(val language: String, val needsDownload: Boolean, val downloading: Boolean)

    /** Whether the page is offered translation, being in a language the user doesn't read, and whether it's translated. */
    class TranslationState(val offered: Boolean, val translated: Boolean, val targets: List<TranslationTarget>, val target: String?)

    var translation = TranslationState(false, false, emptyList(), null)

    override fun onTranslationStateChange(state: TranslationState) {
        translation = state
        host.onTabStateChanged(this)
    }

    /** The page as it is now, from its document. */
    class PageContent(val url: String, val manifestUrl: String?, val title: String, val html: String)

    private val pageContentRequests = mutableMapOf<Long, (PageContent?) -> Unit>()
    private var nextPageContentRequest = 1L

    /** Asks the page for its content, which [callback] gets, or null if the page has none or goes away. */
    fun requestPageContent(callback: (PageContent?) -> Unit) {
        val impl = view?.impl?.takeIf { it.isInitialized } ?: return callback(null)
        val requestId = nextPageContentRequest++
        pageContentRequests[requestId] = callback
        impl.requestPageContent(requestId)
    }

    override fun onPageContent(requestId: Long, url: String?, manifestUrl: String?, title: String?, html: String?) {
        val callback = pageContentRequests.remove(requestId) ?: return
        callback(url?.let { PageContent(it, manifestUrl, title.orEmpty(), html.orEmpty()) })
    }

    /** Those who wait for the page's content get nothing once its view is gone. */
    private fun failPageContentRequests() {
        val callbacks = pageContentRequests.values.toList()
        pageContentRequests.clear()
        callbacks.forEach { it(null) }
    }

    fun captureThumbnail() {
        view?.captureThumbnail(THUMBNAIL_WIDTH)?.let { thumbnail = it }
    }

    // --- WebViewClient ---

    // Load timing, logged under "LadybirdLoad" (adb logcat -s LadybirdLoad) to compare sites. Only debug builds log it,
    // as it names the pages visited.
    private var loadStartTime = 0L
    private var firstFrameLogged = false

    fun onFrameForTiming() {
        if (loadStartTime != 0L && !firstFrameLogged) {
            firstFrameLogged = true
            if (BuildConfig.DEBUG) android.util.Log.i("LadybirdLoad", "first-frame +${SystemClock.elapsedRealtime() - loadStartTime}ms $url")
        }
    }

    override fun onLoadStart(url: String, isRedirect: Boolean) {
        if (url == ABOUT_ERROR)
            return
        if (!isBlankOnTheWay(url))
            navigatingTo = null
        if (!isRedirect) {
            loadStartTime = SystemClock.elapsedRealtime()
            firstFrameLogged = false
        }
        if (BuildConfig.DEBUG) android.util.Log.i("LadybirdLoad", "start${if (isRedirect) " (redirect)" else ""} $url")
        if (navigatingTo == null)
            this.url = url
        isErrorPage = false
        isLoading = true
        loadProgress = 0.15f
        pendingResources = 0
        peakResources = 0
        themeColor = null
        favicon = null
        host.onTabStateChanged(this)
    }

    override fun onLoadFinish(url: String, isErrorPage: Boolean) {
        // The blank start of a new view finishing isn't the page the tab is loading.
        if (isBlankOnTheWay(url))
            return
        navigatingTo = null
        if (loadStartTime != 0L)
            if (BuildConfig.DEBUG) android.util.Log.i("LadybirdLoad", "finish +${SystemClock.elapsedRealtime() - loadStartTime}ms peak-pending=$peakResources $url")
        isLoading = false
        loadProgress = 1f
        // Keep showing the address that failed rather than about:error, so it can be fixed or reloaded.
        this.isErrorPage = isErrorPage
        if (url != ABOUT_ERROR) {
            if (url != committedUrl) {
                pageDialogCount = 0
                blocksPageDialogs = false
                pageDownloadCount = 0
                allowsPageDownloads = false
                blocksPageDownloads = false
            }
            this.url = url
            committedUrl = url
        }
        host.onTabStateChanged(this)
        if (isErrorPage)
            host.onTabLoadFailed(this)
        else
            host.onTabNavigated(this, url, title)
    }

    override fun onUrlChange(url: String) {
        if (url == ABOUT_ERROR || isBlankOnTheWay(url))
            return
        this.url = url
        committedUrl = url
        host.onTabStateChanged(this)
    }

    override fun onTitleChange(title: String) {
        this.title = title
        host.onTabStateChanged(this)
        if (!isLoading && !isErrorPage)
            host.onTabNavigated(this, url, title)
    }

    override fun onFaviconChange(favicon: Bitmap) {
        this.favicon = favicon
        host.onTabStateChanged(this)
    }

    override fun onNavigationButtonsStateChanged(back: Boolean, forward: Boolean) {
        canGoBack = back
        canGoForward = forward
        host.onTabStateChanged(this)
    }

    override fun onPullToRefresh(progress: Float) = host.onTabPullToRefresh(this, progress)

    override fun onPullToRefreshEnd(refresh: Boolean) = host.onTabPullToRefreshEnd(this, refresh)

    override fun onThemeColorChange(color: Int) {
        // Pages without <meta name="theme-color"> report a transparent color.
        themeColor = if (android.graphics.Color.alpha(color) < 255) null else color
        host.onTabStateChanged(this)
    }

    override fun onNewWebView(activate: Boolean, pageIndex: Long): String? {
        val newTab = host.onTabRequestsNewTab(this, activate, pageIndex) ?: return null
        return newTab.view?.impl?.handle
    }

    override fun onCloseRequested() = host.onTabRequestsClose(this)
    override fun onActivateRequested() = host.onTabRequestsActivate(this)

    override fun onContextMenu(kind: Int, url: String?, x: Int, y: Int, hasImage: Boolean) = host.onTabContextMenu(this, kind, url, hasImage)

    override fun onRequestAlert(message: String) = host.onTabAlert(this, message)
    override fun onRequestConfirm(message: String) = host.onTabConfirm(this, message)
    override fun onRequestPrompt(message: String, default: String) = host.onTabPrompt(this, message, default)

    override fun onRequestSelectDropdown(labels: Array<String>, ids: IntArray, enabled: BooleanArray, selectedIndex: Int) =
        host.onTabSelectDropdown(this, labels, ids, enabled, selectedIndex)

    override fun onRequestFilePicker(types: Array<String>, multiple: Boolean) = host.onTabFilePicker(this, types, multiple)
    override fun onRequestColorPicker(color: Int) = host.onTabColorPicker(this, color)
    override fun onRequestDatePicker(type: String, value: String, minimum: String, maximum: String) =
        host.onTabDatePicker(this, type, value, minimum, maximum)
    override fun onRequestPermission(answerId: Long, permission: Int, origin: String, systemDenied: Boolean) =
        host.onTabPermissionRequest(this, answerId, permission, origin, systemDenied)
    override fun onCancelPermissionPrompt() = host.onTabCancelPermissionPrompt(this)
    override fun onRequestPasskeyChoice(answerId: Long, kind: Int, rpId: String, options: Array<String>) =
        host.onTabPasskeyChoice(this, answerId, kind, rpId, options)
    override fun onDismissPasskeyPrompt() = host.onTabDismissPasskeyPrompt(this)

    override fun onFindInPageResult(currentIndex: Int, totalMatches: Int) = host.onTabFindResult(this, currentIndex, totalMatches)
    override fun onFullscreenWindow(enter: Boolean) = host.onTabFullscreenWindow(this, enter)
    override fun onFullScreenshot(requestId: Long, path: String?) = host.onTabFullScreenshot(this, requestId, path)
    override fun onSearchText(text: String) = host.onTabSearchText(this, text)

    override fun onZoomChanged(level: Float) {
        zoomLevel = level
    }

    /** True for a tab that was opened only to start a download (a link to a file with target=_blank). */
    val hasNoPage get() = committedUrl == null || committedUrl == "about:blank"

    override fun onWebContentCrashed() {
        if (isCrashed)
            return
        isCrashed = true
        isLoading = false
        failPageContentRequests()
        view?.let {
            view = null
            // This can be called from inside the native view's own callback; free it afterwards.
            mainHandler.post { it.dispose() }
        }
        host.onTabCrashed(this)
    }

    /** The engine wants the processes of this tab back, as the user hasn't looked at it for long or others need them. */
    override fun onDiscardRequested() {
        // This is called from inside the native view's own callback, which discarding frees.
        mainHandler.post {
            val impl = view?.impl?.takeIf { it.isInitialized } ?: return@post
            if (host.isTabActive(this)) {
                impl.declineDiscard()
                return@post
            }
            // The tab may have started to do something the user would miss, such as playing sound, in which case it stays.
            val state = impl.keepStateForDiscarding()
            if (state < 0)
                return@post
            discard()
            discardedStateId = state
        }
    }

    companion object {
        /** A view that isn't in the window, as those of background tabs, only runs what's posted to it once it is. */
        private val mainHandler = Handler(Looper.getMainLooper())

        const val NEW_TAB_URL = "about:newtab"
        const val ABOUT_ERROR = "about:error"
        const val ABOUT_BLANK = "about:blank"
        const val ABOUT_SRCDOC = "about:srcdoc"
        const val THUMBNAIL_WIDTH = 360
    }
}
