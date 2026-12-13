/**
 * Copyright (c) 2023, Andrew Kaster <akaster@serenityos.org>
 *
 * SPDX-License-Identifier: BSD-2-Clause
 */

package org.serenityos.ladybird

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.DatePickerDialog
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.app.Dialog
import android.app.DownloadManager
import android.app.TimePickerDialog
import android.app.role.RoleManager
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.drawable.Icon
import android.util.Rational
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.net.InetAddresses
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.LocaleList
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.TextWatcher
import android.text.format.DateUtils
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.MimeTypeMap
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.core.view.isVisible
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.CircularProgressDrawable
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.shape.CornerFamily
import com.google.android.material.shape.MaterialShapeDrawable
import com.google.android.material.shape.ShapeAppearanceModel
import com.google.android.material.snackbar.Snackbar
import java.io.File
import java.io.IOException
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.temporal.IsoFields
import java.util.zip.ZipFile
import org.json.JSONArray
import org.serenityos.ladybird.databinding.ActivityMainBinding

class LadybirdActivity : AppCompatActivity(), TabHost {

    private lateinit var binding: ActivityMainBinding
    private lateinit var resourceDir: String
    private lateinit var store: BrowserStore
    private lateinit var webApps: WebApps
    private lateinit var downloads: Downloads

    private val tabs = mutableListOf<Tab>()
    /** Hosts the user went on to without HTTPS, which the Hub also knows until its session ends. */
    private val hostsWithoutHttps get() = session.hostsWithoutHttps
    private val incognitoHostsWithoutHttps get() = session.incognitoHostsWithoutHttps
    /** When requests to a host last used HTTPS although they were asked for without. */
    private val upgradedHosts get() = session.upgradedHosts
    private val incognitoUpgradedHosts get() = session.incognitoUpgradedHosts
    private var activeTab: Tab? = null
    private var nextTabId = 1L
    private val tabGroups = mutableListOf<TabGroup>()
    private var nextGroupId = 1L

    private var menuPopup: PopupWindow? = null
    private val suggestionAdapter = SuggestionAdapter()
    private val tabAdapter = TabCardAdapter()
    private var isEditingUrl = false
    private var isFinding = false
    /** Which tabs the tab switcher shows: normal or incognito. */
    private var switcherShowsIncognito = false
    /** The tab group whose tabs the tab switcher shows, if it shows one. */
    private var openGroup: TabGroup? = null

    // Whether onCreate() got as far as starting the native code, after which there is something to tear down.
    private var nativeStarted = false

    private val downloadReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1)
            val entry = downloads.entryFor(id) ?: return
            val status = downloads.status(entry) ?: return
            if (status.state == Downloads.State.Done) {
                Snackbar.make(binding.content, "Downloaded ${entry.fileName}", Snackbar.LENGTH_LONG)
                    .setAction("Open") { openDownload(entry) }
                    .show()
            } else if (status.state == Downloads.State.Failed) {
                Snackbar.make(binding.content, "Couldn't download ${entry.fileName}", Snackbar.LENGTH_LONG)
                    .setAction(R.string.downloads) { showDownloads() }
                    .show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        resourceDir = File(filesDir, "Lagom").absolutePath
        extractAssetsIfNeeded()
        SystemCertificates.waitForRefresh()
        store = BrowserStore(this)
        webApps = WebApps(this)
        setUpEngineEnvironment()
        val hubDownloads = File(cacheDir, "downloads").apply { mkdirs() }
        if (!initNativeCode(
                applicationInfo.nativeLibraryDir, resourceDir, filesDir.absolutePath, cacheDir.absolutePath,
                hubDownloads.absolutePath, File(filesDir, "cacert.pem").absolutePath, "Ladybird", timerService, isNight)) {
            Toast.makeText(this, "Ladybird couldn't start its browser process", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        nativeStarted = true
        current = this
        // The pages and the image decoders run in isolated processes, of which the Hub waits for the first while the
        // first tab opens.
        if (store.sandbox && isolatedProcesses == null)
            isolatedProcesses = IsolatedHelperService.Pool(applicationContext) { fd -> nativeAddIsolatedLauncher(fd) }
        isolatedProcesses?.fill()
        // Android updates its certificates, and lets the user turn them off, without updating the app. The next start
        // uses what this one finds.
        SystemCertificates.refreshInBackground(File(filesDir, "cacert.pem"))

        downloads = Downloads(this)
        nativeSetUpgradesToHttps(store.httpsFirst)
        WebViewImplementation.setMobileUserAgent(!store.desktopSiteByDefault)
        if (!store.turnedOnGlobalPrivacyControl) {
            engineSettings.setGlobalPrivacyControl(true)
            store.turnedOnGlobalPrivacyControl = true
        }
        applyNightMode()
        setDarkMode(isNight)
        // The volume keys change how loud pages are, also while nothing plays.
        volumeControlStream = AudioManager.STREAM_MUSIC

        WindowCompat.setDecorFitsSystemWindows(window, false)
        buildUi()

        // DownloadManager runs in another process, so its completion broadcast has to be received from outside.
        ContextCompat.registerReceiver(this, downloadReceiver, IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE), ContextCompat.RECEIVER_EXPORTED)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = handleBack()
        })

        if (!adoptTabs())
            restoreTabs()
        // The shortcut that opened the app may be an old one, made before shortcuts carried the secret.
        acceptsShortcutWithoutToken = !store.shortcutsHaveToken
        addTokenToShortcuts()
        // A new activity for the same task still has the intent of the first one, whose page is among the tabs.
        if (sharedSiteNotifications?.handleClick(intent) != true && (savedInstanceState == null || tabs.isEmpty()))
            openUrlFromIntent(intent)
        acceptsShortcutWithoutToken = false
        if (tabs.isEmpty())
            createTab(null, activate = true)

        reportDefaultBrowserStatus()
        // Every start of the app asks to be the default browser, until it is, but not each time Android rebuilds the
        // activity, nor over an installed site that the user opened, nor over a page that another app opened in a custom tab.
        if (!askedToBeDefaultBrowser && activeTab?.webApp == null && activeTab?.customTab == null) {
            askedToBeDefaultBrowser = true
            if (defaultBrowserStatus() == DEFAULT_BROWSER_NOT_DEFAULT)
                askToBeDefaultBrowser()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (sharedSiteNotifications?.handleClick(intent) == true)
            return
        // The browser's own icon opens the browser, even where an installed site was on screen.
        if (intent.action == Intent.ACTION_MAIN && activeTab?.webApp != null)
            leaveWebApp()
        // ... or a custom tab, which stays among the browser's tabs.
        if (intent.action == Intent.ACTION_MAIN && activeTab?.customTab != null) {
            val tab = activeTab!!
            leaveWebApp()
            tab.customTab = null
            saveTabs()
        }
        openUrlFromIntent(intent)
    }

    /**
     * Opens the address another app sent, or the text that the user shared from one. The activity is open to every app,
     * and an explicit intent needn't match its intent filters, so anything but a web address is ignored: a file: address
     * would show the browser's own files.
     */
    private fun openUrlFromIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND) {
            val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString() ?: return
            urlForSharedText(text)?.let { openInNewTab(it, incognito = store.openExternalLinksInIncognito) }
            return
        }
        val url = intent?.takeIf { it.action == Intent.ACTION_VIEW }?.data ?: return
        // The user put a shortcut of their own on the home screen, which isn't a link from another app. Other apps can't
        // know the secret that it carries.
        val fromShortcut = intent.getStringExtra(EXTRA_SHORTCUT_TOKEN) == store.shortcutToken ||
            (acceptsShortcutWithoutToken && intent.getBooleanExtra(EXTRA_FROM_SHORTCUT, false))
        if (url.scheme?.lowercase() !in setOf("http", "https") || url.host.isNullOrEmpty())
            return
        // Only a shortcut opens an installed site, and only on the site's own addresses.
        val webApp = intent.getStringExtra(EXTRA_WEB_APP)?.takeIf { fromShortcut }?.let { webApps[it] }?.takeIf { it.isInScope(url.toString()) }
        if (webApp != null) {
            openWebApp(webApp, url.toString())
            return
        }
        if (CustomTab.isCustomTabIntent(intent)) {
            openCustomTab(url.toString(), CustomTab.fromIntent(intent, isNight), incognito = store.openExternalLinksInIncognito)
            return
        }
        openInNewTab(url.toString(), incognito = store.openExternalLinksInIncognito && !fromShortcut)
    }

    /**
     * The page for text that the user shared: the first web address in it, as apps put a title or a message around the
     * links they share, or else a search for the text, as the address bar does.
     */
    private fun urlForSharedText(text: String): String? {
        val link = SHARED_LINK.find(text)?.value?.trimEnd('.', ',', ';', ':', '!', '?', ')', ']', '"', '\'')
        val url = WebViewImplementation.sanitizeURL(link ?: text.trim().take(MAX_SHARED_SEARCH_LENGTH), store.searchEngine) ?: return null
        val uri = Uri.parse(url)
        if (uri.scheme?.lowercase() !in setOf("http", "https") || uri.host.isNullOrEmpty())
            return null
        return url
    }

    /** Whether an old shortcut, without the secret, is still taken for one: only while the app starts from it. */
    private var acceptsShortcutWithoutToken = false

    /** Adds the secret, once, to the shortcuts on the home screen that were made before shortcuts carried it. */
    private fun addTokenToShortcuts() {
        if (store.shortcutsHaveToken)
            return
        runCatching {
            val shortcuts = getSystemService(android.content.pm.ShortcutManager::class.java) ?: return
            val updated = shortcuts.pinnedShortcuts.mapNotNull { info ->
                val intent = info.intent?.takeIf { it.getBooleanExtra(EXTRA_FROM_SHORTCUT, false) } ?: return@mapNotNull null
                val withToken = Intent(intent).putExtra(EXTRA_SHORTCUT_TOKEN, store.shortcutToken).apply { removeExtra(EXTRA_FROM_SHORTCUT) }
                android.content.pm.ShortcutInfo.Builder(this, info.id).setIntent(withToken).build()
            }
            if (updated.isEmpty() || shortcuts.updateShortcuts(updated))
                store.shortcutsHaveToken = true
        }.onFailure { android.util.Log.w("Ladybird", "Couldn't update the home screen shortcuts: ${it.message}") }
    }

    /** Shows the installed site's tab, as it was left, or opens one for it. */
    private fun openWebApp(app: WebApp, url: String) {
        tabs.find { it.webApp?.id == app.id }?.let {
            hideTabSwitcherIfShown()
            activateTab(it)
            return
        }
        val tab = createTab(null, activate = false)
        tab.webApp = app
        tab.load(this, url)
        hideTabSwitcherIfShown()
        activateTab(tab)
    }

    /** Shows a page that another app opened, with the app's toolbar color and menu items, until it's closed. */
    private fun openCustomTab(url: String, customTab: CustomTab, incognito: Boolean) {
        val tab = createTab(null, activate = false, incognito = incognito)
        tab.customTab = customTab
        tab.load(this, url)
        hideTabSwitcherIfShown()
        activateTab(tab)
    }

    /** Closes a custom tab and goes back to the app that opened it, whose task is under the browser's. */
    private fun closeCustomTab(tab: Tab) {
        closeTab(tab)
        moveTaskToBack(true)
    }

    /** Goes from an installed site (or a custom tab) to the browser: to the tab used last, or a new one. */
    private fun leaveWebApp() {
        val next = tabs.filter { it !== activeTab && it.webApp == null && it.customTab == null && !it.isIncognito }.maxByOrNull { it.lastActive }
        if (next != null)
            activateTab(next)
        else
            createTab(null, activate = true)
    }

    private fun hideTabSwitcherIfShown() {
        if (binding.tabSwitcher.root.isVisible)
            hideTabSwitcher()
    }

    private fun openInNewTab(url: String, incognito: Boolean = false) {
        val tab = createTab(null, activate = true, incognito = incognito)
        tab.load(this, url)
        showActiveTab()
    }

    override fun onPause() {
        super.onPause()
        saveTabs()
        // In picture-in-picture, the page stays on screen.
        if (!isInPictureInPictureMode)
            activeTab?.view?.impl?.takeIf { it.isInitialized }?.setVisible(false)
    }

    override fun onStop() {
        super.onStop()
        trimEngineLog()
        // Such as when the picture-in-picture window was closed, which stops the activity without pausing it again.
        activeTab?.view?.impl?.takeIf { it.isInitialized }?.setVisible(false)
    }

    /**
     * Empties the log of the engine's processes (HubConnection.cpp) once it's too big: it grows for as long as they run,
     * and what they write can name pages, incognito ones too.
     */
    private fun trimEngineLog() {
        val log = File(cacheDir, "ladybird.log")
        if (log.length() > MAX_ENGINE_LOG_BYTES)
            runCatching { java.io.RandomAccessFile(log, "rw").use { it.setLength(0) } }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // Android 12 and later go into picture-in-picture by themselves, as the parameters allow.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S && canEnterPictureInPicture())
            runCatching { enterPictureInPictureMode(pictureInPictureParams()) }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (isInPictureInPictureMode) {
            menuPopup?.dismiss()
            binding.frameRate.isVisible = false
            return
        }
        updateFrameRateOverlay()
        // Closing the window stops the activity, and then the video stops too. Opening it again resumes the activity.
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            nativePauseAllMedia(false)
            exitFullscreen(byUser = true)
        }
    }

    override fun onResume() {
        super.onResume()
        activeTab?.view?.impl?.takeIf { it.isInitialized }?.setVisible(true)
        // The user may have changed whether the app can use the location or the microphone in Android's settings.
        sharedGeolocation?.refresh()
        if (nativeStarted) {
            // The user may have set or removed the screen lock, which passkeys need.
            givePasskeysToEngine()
            // The user may have chosen another default browser in Android's settings.
            reportDefaultBrowserStatus()
            for (device in CAPTURE_DEVICES) {
                val authorization = captureAuthorization(device)
                val reported = reportedCaptureAuthorizations[device]
                if (authorization != reported) {
                    if (reported >= 0)
                        nativeCaptureAuthorizationChanged(device, authorization)
                    reportedCaptureAuthorizations[device] = authorization
                }
            }
        }
    }

    override fun onDestroy() {
        if (!nativeStarted) {
            super.onDestroy()
            return
        }
        unregisterReceiver(downloadReceiver)
        menuPopup?.dismiss()
        for ((screen, _) in openScreens.asReversed().toList())
            screen.dismiss()
        // Pages wait for the answers to these.
        for (dialog in pageDialogs.keys.toList())
            dialog.dismiss()
        for (waiting in waitingPageDialogs.values.flatten())
            waiting.dismiss()
        waitingPageDialogs.clear()
        if (isChangingConfigurations) {
            for (tab in tabs)
                tab.detach()
            session.leftTabs = LeftTabs(tabs.toList(), activeTab, nextTabId, tabGroups.toList(), nextGroupId)
        } else {
            audioFocus?.abandon()
            MediaPlayback.shared?.release()
            MediaPlayback.shared = null
            val hadIncognitoTabs = tabs.any { it.isIncognito }
            for (tab in tabs)
                tab.close()
            if (hadIncognitoTabs)
                forgetIncognito()
        }
        tabs.clear()
        if (current === this)
            current = null
        super.onDestroy()
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        super.onRestoreInstanceState(savedInstanceState)
        // This restores the text of the address bar, but the tab may be somewhere else by now.
        if (nativeStarted)
            updateToolbar()
    }

    /** What an activity leaves to the one that replaces it, such as when the system's colors change. */
    private class LeftTabs(val tabs: List<Tab>, val activeTab: Tab?, val nextTabId: Long, val groups: List<TabGroup>, val nextGroupId: Long)

    /** What lasts as long as the engine does. */
    private class Session {
        var leftTabs: LeftTabs? = null
        val hostsWithoutHttps = HashSet<String>()
        val incognitoHostsWithoutHttps = HashSet<String>()
        val upgradedHosts = HashMap<String, Long>()
        val incognitoUpgradedHosts = HashMap<String, Long>()
    }

    /** Takes over the tabs of the activity that this one replaces, with their pages. */
    private fun adoptTabs(): Boolean {
        val left = session.leftTabs ?: return false
        session.leftTabs = null
        nextTabId = left.nextTabId
        tabGroups.addAll(left.groups)
        nextGroupId = left.nextGroupId
        for (tab in left.tabs) {
            tab.moveTo(this, this)
            tabs.add(tab)
        }
        (left.activeTab ?: tabs.lastOrNull())?.let { activateTab(it) }
        return tabs.isNotEmpty()
    }

    /** Forgets the cookies and storage of incognito tabs, after the last one is gone. */
    private fun forgetIncognito() {
        WebViewImplementation.clearPrivateBrowsingData()
        incognitoHostsWithoutHttps.clear()
        incognitoUpgradedHosts.clear()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Pages follow the app into dark mode and out of it.
        if (nativeStarted)
            setDarkMode(isNight)
        if (!::binding.isInitialized)
            return
        menuPopup?.dismiss()
        // The activity handles these changes itself so tabs survive them, but the chrome's views keep the colors, text
        // sizes and texts they were made with. AppCompat may call this twice for one change.
        if (chromeConfiguration() != builtChromeConfiguration)
            rebuildUi()
        else
            updateSwitcherColumns()
    }

    /** What the views of the chrome are made for. Other changes, such as rotation, only lay them out again. */
    private data class ChromeConfiguration(
        val night: Boolean, val fontScale: Float, val densityDpi: Int, val locales: LocaleList, val layoutDirection: Int)

    private var builtChromeConfiguration: ChromeConfiguration? = null

    private fun chromeConfiguration() = resources.configuration.let {
        ChromeConfiguration(isNight, it.fontScale, it.densityDpi, it.locales, it.layoutDirection)
    }

    /** Makes the chrome again, and puts the user back to where they were in it. */
    private fun rebuildUi() {
        val old = binding
        val view = activeTab?.view
        val pageHadFocus = view?.hasFocus() == true
        val switcherWasVisible = old.tabSwitcher.root.isVisible
        val groupWasOpen = openGroup
        val editedUrl = if (isEditingUrl) old.urlField.text.toString() else null
        val editedUrlSelection = old.urlField.selectionStart to old.urlField.selectionEnd
        val query = if (isFinding) old.findField.text.toString() else null

        // Views lose their focus as they go away, which isn't the user's doing.
        old.urlField.onFocusChangeListener = null
        old.frameRate.removeCallbacks(frameRateTicker)
        (view?.parent as? ViewGroup)?.removeView(view)
        buildUi()
        showActiveTab()
        if (fullscreenTab != null)
            applyFullscreenChrome(true)

        if (switcherWasVisible) {
            showTabSwitcher(switcherShowsIncognito)
            groupWasOpen?.takeIf { it in tabGroups }?.let { openGroupView(it) }
        } else if (editedUrl != null) {
            binding.urlField.requestFocus()
            binding.urlField.setText(editedUrl)
            val (start, end) = editedUrlSelection
            binding.urlField.setSelection(start.coerceIn(0, editedUrl.length), end.coerceIn(0, editedUrl.length))
        } else if (query != null) {
            showFindBar()
            binding.findField.setText(query)
            binding.findField.setSelection(query.length)
        } else if (pageHadFocus) {
            view?.requestFocus()
        }

        // One that was just closed, such as by choosing the theme, stays closed.
        val screens = openScreens.filter { it.first.isShowing }
        for ((screen, _) in screens.asReversed())
            screen.dismiss()
        for ((_, reopen) in screens)
            reopen()
        // The page doesn't notice that its dialog is another one.
        val dialogs = pageDialogs.filterKeys { it.isShowing }
        pageDialogs.keys.removeAll(dialogs.keys)
        for ((dialog, reopen) in dialogs) {
            dialog.dismiss()
            reopen()
        }
    }

    // --- Setup ---

    /** Tells the engine's processes which protections to start with. They get this from the environment of the app. */
    private fun setUpEngineEnvironment() {
        // Threads of the engine may read the environment once it has started.
        if (hasSetUpEngineEnvironment)
            return
        hasSetUpEngineEnvironment = true
        val logs = File(filesDir, "ct-logs.cnf")
        nativeSetEnvironment("LADYBIRD_DEBUG_LOG", if (BuildConfig.DEBUG) "1" else null)
        nativeSetEnvironment("LADYBIRD_CT_LOGS", if (store.certificateTransparency) logs.absolutePath else null)
        nativeSetEnvironment("LADYBIRD_GUARD_LOCAL_NETWORK", if (store.guardLocalNetwork) "1" else null)
        nativeSetEnvironment("LADYBIRD_FORBID_NEW_EXECUTABLE_MEMORY", if (store.forbidNewCode) "1" else null)
        // Neither JIT may make code where pages can't: it would fail to map its first code.
        nativeSetEnvironment("LIBWASM_JIT", if (store.forbidNewCode) "off" else null)
        // Each compile thread reserves 64 GiB of address space for its work, and by default there is one per core but
        // one. Phones whose kernel gives a process 512 GiB (39-bit addresses) run out of it from the fifth thread on.
        nativeSetEnvironment("LIBJS_JIT", if (store.forbidNewCode) "off" else "compile-threads=2")
        engineIsSandboxed = store.sandbox
        nativeSetEnvironment("LADYBIRD_DISABLE_SANDBOX", if (store.sandbox) null else "1")
        nativeSetEnvironment("LADYBIRD_FORCE_CPU_PAINTING", if (store.cpuPainting) "1" else null)
        nativeSetEnvironment("LADYBIRD_DISABLE_WEBGL", if (store.webgl) null else "1")
        nativeSetEnvironment("MEMTAG_OPTIONS", if (store.memoryTagging && nativeSupportsMemoryTagging()) "async" else null)
    }

    /** Extracts the resources that came with this version of the APK, unless they're already there. */
    private fun extractAssetsIfNeeded() {
        val certificates = File(filesDir, "cacert.pem")
        if (!certificates.exists())
            SystemCertificates.write(certificates)

        val version = packageManager.getPackageInfo(packageName, 0).lastUpdateTime.toString()
        val stamp = File(resourceDir, ".version")
        if (stamp.exists() && stamp.readText() == version)
            return
        val root = File(resourceDir)
        root.deleteRecursively()
        root.mkdirs()
        val zipPath = File(cacheDir, "ladybird-assets.zip")
        assets.open("ladybird-assets.zip").use { input -> zipPath.outputStream().use { output -> input.copyTo(output) } }
        ZipFile(zipPath).use { zip ->
            zip.entries().asSequence().forEach { entry ->
                val file = File(root, entry.name)
                if (!file.canonicalPath.startsWith(root.canonicalPath + File.separator))
                    return@forEach
                if (!entry.isDirectory) {
                    file.parentFile?.mkdirs()
                    zip.getInputStream(entry).use { input -> file.outputStream().use { output -> input.copyTo(output) } }
                }
            }
        }
        zipPath.delete()
        resources.openRawResource(R.raw.ct_logs).use { input ->
            File(filesDir, "ct-logs.cnf").outputStream().use { output -> input.copyTo(output) }
        }
        stamp.writeText(version)
    }

    private fun applyNightMode() {
        AppCompatDelegate.setDefaultNightMode(
            when (store.theme) {
                WebViewImplementation.COLOR_SCHEME_DARK -> AppCompatDelegate.MODE_NIGHT_YES
                WebViewImplementation.COLOR_SCHEME_LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
                else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            }
        )
    }

    private val isNight get() = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    @SuppressLint("ClickableViewAccessibility")
    private fun buildUi() {
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        builtChromeConfiguration = chromeConfiguration()
        // The theme's, which keeps the colors the activity started with.
        window.setBackgroundDrawable(ColorDrawable(getColor(R.color.page_bg)))
        isEditingUrl = false
        isFinding = false
        // The pull to refresh indicator belonged to the views before.
        pullIndicator = null
        pullSpinner = null
        pullRefreshingTab = null

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val bottom = maxOf(bars.bottom, ime.bottom)
            // The toolbar reaches under the status bar so its color (theme color, incognito) fills it too. A page in
            // full screen has all of the screen, the cutout too.
            if (fullscreenTab != null)
                binding.browserColumn.setPadding(0, 0, 0, ime.bottom)
            else
                binding.browserColumn.setPadding(bars.left, 0, bars.right, bottom)
            binding.toolbarContainer.setPadding(0, bars.top, 0, 0)
            binding.tabSwitcher.root.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }

        // Android only sends the insets when they change, and AppCompat doesn't ask for them when it sets the content view.
        // Without them, the toolbar would be under the status bar.
        ViewCompat.requestApplyInsets(binding.root)

        binding.closeButton.setOnClickListener { activeTab?.takeIf { it.customTab != null }?.let { closeCustomTab(it) } }
        // As in Chrome, a new tab of the kind the user is in: normal or incognito.
        binding.newTabButton.setOnClickListener {
            createTab(null, activate = true, incognito = activeTab?.isIncognito == true)
            binding.urlField.requestFocus()
        }
        binding.tabSwitcherButton.setOnClickListener { showTabSwitcher() }
        binding.menuButton.setOnClickListener { showMenu() }
        binding.securityIcon.setOnClickListener { if (!isEditingUrl) showPageInfo() }
        binding.clearButton.setOnClickListener { binding.urlField.setText("") }
        binding.sadTabReload.setOnClickListener { activeTab?.let { reloadCrashedTab(it) } }

        setupOmnibox()
        setupFindBar()
        setupNewTabPage()
        setupTabSwitcher()
        applyChromeColors()
        updateFrameRateOverlay()
    }

    // --- Frame rate overlay (Settings › Show frame rate) ---

    private var frameRateView: WebView? = null
    private var frameRateLastCount = 0L
    private val frameRateTicker = object : Runnable {
        override fun run() {
            if (!store.showFrameRate)
                return
            val view = activeTab?.view
            val count = view?.framesReceived ?: 0L
            val fps = if (view != null && view === frameRateView) count - frameRateLastCount else 0L
            frameRateView = view
            frameRateLastCount = count
            binding.frameRate.text = "$fps fps · ${if (store.cpuPainting) "CPU" else "GPU"}"
            binding.frameRate.postDelayed(this, 1000)
        }
    }

    private fun updateFrameRateOverlay() {
        binding.frameRate.removeCallbacks(frameRateTicker)
        binding.frameRate.isVisible = store.showFrameRate
        if (store.showFrameRate)
            binding.frameRate.post(frameRateTicker)
    }

    // --- Toolbar colors ---

    /**
     * Colors the toolbar (and the status bar behind it) for the active tab: Ladybird's own colors, the page's
     * <meta name="theme-color">, or the indigo of incognito.
     */
    private fun applyChromeColors() {
        val tab = activeTab
        val switcherVisible = binding.tabSwitcher.root.isVisible
        val incognito = tab?.isIncognito == true
        // In dark mode, a page without a dark theme of its own is darkened, but its theme color is still the light one.
        val webApp = tab?.webApp?.takeIf { !switcherVisible }
        val customTab = tab?.customTab?.takeIf { !switcherVisible }
        val themeColor = (if (!incognito && !isEditingUrl && !isFinding) customTab?.toolbarColor ?: tab?.themeColor ?: webApp?.themeColor else null)
            ?.takeUnless { isNight && ColorUtils.calculateLuminance(it) >= 0.4 }

        val background: Int
        val foreground: Int
        val textColor: Int
        val hintColor: Int
        val omnibox: Drawable
        val progressColor: Int
        val lightBars: Boolean
        when {
            incognito -> {
                background = getColor(R.color.incognito_toolbar)
                foreground = getColor(R.color.incognito_text_secondary)
                textColor = getColor(R.color.incognito_text)
                hintColor = ColorUtils.setAlphaComponent(getColor(R.color.incognito_text_secondary), 0xB0)
                omnibox = pill(getColor(R.color.incognito_omnibox), if (isEditingUrl || isFinding) getColor(R.color.brand_violet_100) else getColor(R.color.incognito_border), if (isEditingUrl || isFinding) 1.5f else 1f)
                progressColor = getColor(R.color.brand_violet_100)
                lightBars = false
            }
            themeColor != null -> {
                val dark = ColorUtils.calculateLuminance(themeColor) < 0.4
                background = themeColor
                foreground = if (dark) Color.WHITE else 0xFF0A0A0A.toInt()
                textColor = foreground
                hintColor = ColorUtils.setAlphaComponent(foreground, 0xB0)
                omnibox = pill(ColorUtils.blendARGB(themeColor, if (dark) Color.WHITE else Color.BLACK, if (dark) 0.16f else 0.07f), null, 0f)
                progressColor = foreground
                lightBars = !dark
            }
            else -> {
                background = getColor(R.color.toolbar_bg)
                foreground = getColor(R.color.chrome_fg)
                textColor = getColor(R.color.chrome_fg)
                hintColor = getColor(R.color.chrome_hint)
                omnibox = getDrawable(if (isEditingUrl || isFinding) R.drawable.bg_omnibox_chrome_focused else R.drawable.bg_omnibox_chrome)!!
                progressColor = getColor(R.color.chrome_progress)
                lightBars = false
            }
        }

        binding.toolbarContainer.setBackgroundColor(background)
        // Every toolbar is colored now, so none needs a line between it and the page.
        binding.toolbarDivider.isVisible = false
        // An installed site's bar (and a custom tab's) has its name or address, but nothing to type in.
        binding.omnibox.background = if ((webApp != null || customTab != null) && !isFinding) null else omnibox
        updateTaskDescription(webApp, background)
        binding.findBox.background = omnibox.constantState?.newDrawable()?.mutate() ?: omnibox
        binding.urlField.setTextColor(textColor)
        binding.urlField.setHintTextColor(hintColor)
        binding.findField.setTextColor(textColor)
        binding.findField.setHintTextColor(hintColor)
        binding.findCount.setTextColor(hintColor)
        val tint = ColorStateList.valueOf(foreground)
        for (icon in listOf(binding.closeButton, binding.newTabButton, binding.menuButton, binding.securityIcon, binding.clearButton, binding.findIcon, binding.findPrevious, binding.findNext, binding.findClose))
            icon.imageTintList = tint
        binding.tabCount.setTextColor(foreground)
        (binding.tabCount.background.mutate() as? GradientDrawable)?.setStroke(dpf(1.6f).toInt(), foreground)
        binding.progress.setIndicatorColor(progressColor)

        // Incognito keyboards shouldn't learn what's typed into the address bar either.
        val imeOptions = EditorInfo.IME_ACTION_GO or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        binding.urlField.imeOptions = if (incognito) imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING else imeOptions

        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = if (switcherVisible) !isNight else lightBars
            isAppearanceLightNavigationBars = !isNight
        }
    }

    private var taskDescription: Pair<String?, Int>? = null
    private var taskIcon: Pair<String, Bitmap?>? = null

    /** Among recent apps, an installed site shows as itself, with its name and icon. */
    private fun updateTaskDescription(app: WebApp?, color: Int) {
        val key = Pair(app?.id, if (app == null) 0 else color)
        if (key == taskDescription)
            return
        taskDescription = key
        if (app == null) {
            setTaskDescription(ActivityManager.TaskDescription())
            return
        }
        if (taskIcon?.first != app.id)
            taskIcon = Pair(app.id, webApps.icon(app.id))
        // The builder takes only icons of the app's own resources.
        @Suppress("DEPRECATION")
        setTaskDescription(ActivityManager.TaskDescription(app.name, taskIcon?.second, color))
    }

    private fun pill(fill: Int, stroke: Int?, strokeWidthDp: Float) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dpf(999f)
        setColor(fill)
        if (stroke != null)
            setStroke(dpf(strokeWidthDp).toInt().coerceAtLeast(1), stroke)
    }

    // --- Omnibox ---

    private fun setupOmnibox() {
        val urlField = binding.urlField
        urlField.setOnFocusChangeListener { _, hasFocus -> setEditingUrl(hasFocus) }
        // An installed site's bar can't be typed in; it tells about the page instead.
        urlField.setOnClickListener { if (activeTab?.webApp != null || activeTab?.customTab != null) showPageInfo() }
        urlField.setOnEditorActionListener { textView, actionId, event ->
            val isEnter = event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_SEARCH || isEnter) {
                navigate(textView.text.toString())
                true
            } else {
                false
            }
        }
        urlField.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (!isEditingUrl)
                    return
                binding.clearButton.isVisible = !s.isNullOrEmpty()
                updateSuggestions(s?.toString() ?: "")
            }
        })

        binding.suggestions.layoutManager = LinearLayoutManager(this)
        binding.suggestions.adapter = suggestionAdapter
    }

    private fun setEditingUrl(editing: Boolean) {
        isEditingUrl = editing
        val tab = activeTab
        // While editing, the address bar takes the whole toolbar and shows the full URL.
        binding.closeButton.isVisible = !editing && activeTab?.customTab != null
        binding.newTabButton.isVisible = !editing && activeTab?.let { it.webApp == null && it.customTab == null } == true
        binding.tabSwitcherButton.isVisible = !editing
        binding.menuButton.isVisible = !editing
        binding.suggestions.isVisible = editing
        if (editing) {
            val fullUrl = if (tab == null || tab.url == Tab.NEW_TAB_URL) "" else tab.url
            binding.urlField.setText(fullUrl)
            binding.urlField.selectAll()
            binding.clearButton.isVisible = fullUrl.isNotEmpty()
            binding.securityIcon.setImageResource(R.drawable.ic_search)
            updateSuggestions("")
            showKeyboard(binding.urlField)
        } else {
            binding.clearButton.isVisible = false
            hideKeyboard(binding.urlField)
            updateToolbar()
        }
        applyChromeColors()
    }

    private fun stopEditingUrl() {
        if (binding.urlField.hasFocus()) {
            binding.urlField.clearFocus()
            binding.root.requestFocus()
        }
        setEditingUrl(false)
    }

    private fun navigate(text: String) {
        val url = WebViewImplementation.sanitizeURL(text, store.searchEngine) ?: return
        val tab = activeTab ?: createTab(null, activate = true)
        stopEditingUrl()
        tab.load(this, url)
        showActiveTab()
    }

    private fun updateSuggestions(query: String) {
        val items = mutableListOf<SuggestionItem>()
        val trimmed = query.trim()
        if (trimmed.isNotEmpty()) {
            val looksLikeUrl = !trimmed.contains(' ') && (trimmed.contains('.') || trimmed.contains(':'))
            if (looksLikeUrl)
                items.add(SuggestionItem(trimmed, "", R.drawable.ic_public, trimmed))
            else
                items.add(SuggestionItem(trimmed, "${store.searchEngine} Search", R.drawable.ic_search, trimmed))
            for (s in store.suggestions(trimmed, 6))
                items.add(SuggestionItem(s.title.ifBlank { s.url }, BrowserStore.stripScheme(s.url), if (s.isBookmark) R.drawable.ic_star else R.drawable.ic_history, s.url))
            if (looksLikeUrl)
                items.add(SuggestionItem(trimmed, "${store.searchEngine} Search", R.drawable.ic_search, "search:$trimmed"))
        } else if (activeTab?.isIncognito != true) {
            // With nothing typed yet, offer recent pages (but don't put history on screen in incognito).
            for (h in store.history.take(8))
                items.add(SuggestionItem(h.title.ifBlank { h.url }, BrowserStore.stripScheme(h.url), R.drawable.ic_history, h.url))
        }
        suggestionAdapter.submit(items)
    }

    private data class SuggestionItem(val title: String, val subtitle: String, val icon: Int, val target: String)

    private inner class SuggestionAdapter : RecyclerView.Adapter<SuggestionAdapter.Holder>() {
        private var items = listOf<SuggestionItem>()

        @SuppressLint("NotifyDataSetChanged")
        fun submit(newItems: List<SuggestionItem>) {
            items = newItems
            notifyDataSetChanged()
        }

        inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val icon: ImageView = view.findViewById(R.id.suggestion_icon)
            val title: TextView = view.findViewById(R.id.suggestion_title)
            val url: TextView = view.findViewById(R.id.suggestion_url)
            val fill: ImageButton = view.findViewById(R.id.suggestion_fill)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Holder(LayoutInflater.from(parent.context).inflate(R.layout.item_suggestion, parent, false))

        override fun getItemCount() = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = items[position]
            holder.icon.setImageResource(item.icon)
            holder.title.text = item.title
            holder.url.text = item.subtitle
            holder.url.isVisible = item.subtitle.isNotEmpty()
            holder.itemView.setOnClickListener {
                if (item.target.startsWith("search:")) {
                    val query = item.target.removePrefix("search:")
                    val url = WebViewImplementation.searchURL(query, store.searchEngine)
                    if (url != null) {
                        stopEditingUrl()
                        (activeTab ?: createTab(null, true)).load(this@LadybirdActivity, url)
                        showActiveTab()
                    }
                } else {
                    navigate(item.target)
                }
            }
            holder.fill.setOnClickListener {
                val text = if (item.target.startsWith("search:")) item.target.removePrefix("search:") else item.target
                binding.urlField.setText(text)
                binding.urlField.setSelection(text.length)
            }
        }
    }

    // --- Find in page ---

    private fun setupFindBar() {
        binding.findField.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (!isFinding)
                    return
                val query = s?.toString() ?: ""
                activeTab?.view?.impl?.findInPage(query)
                if (query.isEmpty())
                    binding.findCount.text = ""
            }
        })
        binding.findField.setOnEditorActionListener { _, actionId, event ->
            val isEnter = event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_SEARCH || isEnter) {
                activeTab?.view?.impl?.findInPageNext()
                true
            } else {
                false
            }
        }
        binding.findPrevious.setOnClickListener { activeTab?.view?.impl?.findInPagePrevious() }
        binding.findNext.setOnClickListener { activeTab?.view?.impl?.findInPageNext() }
        binding.findClose.setOnClickListener { hideFindBar() }
    }

    private fun showFindBar() {
        if (activeTab?.view == null)
            return
        stopEditingUrl()
        isFinding = true
        binding.toolbar.isVisible = false
        binding.findBar.isVisible = true
        binding.findCount.text = ""
        binding.findField.setText("")
        binding.findField.requestFocus()
        showKeyboard(binding.findField)
        applyChromeColors()
    }

    private fun hideFindBar() {
        if (!isFinding)
            return
        isFinding = false
        // An empty query clears the highlighted matches.
        activeTab?.view?.impl?.takeIf { it.isInitialized }?.findInPage("")
        hideKeyboard(binding.findField)
        binding.findField.clearFocus()
        binding.root.requestFocus()
        binding.findBar.isVisible = false
        binding.toolbar.isVisible = true
        applyChromeColors()
    }

    override fun onTabFindResult(tab: Tab, currentIndex: Int, totalMatches: Int) {
        if (tab !== activeTab || !isFinding)
            return
        binding.findCount.text = when {
            binding.findField.text.isEmpty() -> ""
            totalMatches == 0 -> "0/0"
            totalMatches < 0 -> "${currentIndex + 1}"
            else -> "${currentIndex + 1}/$totalMatches"
        }
    }

    // --- New tab page ---

    private fun setupNewTabPage() {
        binding.ntp.ntpSearch.setOnClickListener { binding.urlField.requestFocus() }
    }

    private fun refreshNewTabPage() {
        val grid = binding.ntp.ntpTiles
        grid.removeAllViews()
        val entries = store.mostVisited(8)
        binding.ntp.ntpTilesLabel.isVisible = entries.isNotEmpty()
        for (entry in entries) {
            val tile = layoutInflater.inflate(R.layout.item_ntp_tile, grid, false)
            val host = BrowserStore.hostOf(entry.url)
            tile.findViewById<TextView>(R.id.tile_letter).apply {
                text = host.firstOrNull()?.uppercase() ?: "?"
                backgroundTintList = ColorStateList.valueOf(getColor(TILE_COLORS[Math.floorMod(host.hashCode(), TILE_COLORS.size)]))
            }
            tile.findViewById<TextView>(R.id.tile_title).text = entry.title.ifBlank { host }
            tile.setOnClickListener { navigate(entry.url) }
            tile.layoutParams = GridLayout.LayoutParams(GridLayout.spec(GridLayout.UNDEFINED), GridLayout.spec(GridLayout.UNDEFINED, 1f)).apply { width = 0 }
            grid.addView(tile)
        }
    }

    // --- Tabs ---

    private fun createTab(url: String?, activate: Boolean, opener: Tab? = null, incognito: Boolean = opener?.isIncognito ?: false): Tab {
        // As in Chrome, a tab that a tab in a group opens joins the group.
        val groupId = opener?.groupId?.takeIf { opener.isIncognito == incognito }
        val tab = Tab(nextTabId++, this, openerId = opener?.id, isIncognito = incognito, groupId = groupId)
        val index = if (opener != null) tabs.indexOf(opener) + 1 + tabs.count { it.openerId == opener.id } else tabs.size
        tabs.add(index.coerceIn(0, tabs.size), tab)
        keepGroupsTogether()
        if (url != null)
            tab.load(this, url)
        if (activate)
            activateTab(tab)
        else
            updateTabCount()
        return tab
    }

    private fun activateTab(tab: Tab) {
        val previous = activeTab
        if (fullscreenTab != null && fullscreenTab !== tab)
            exitFullscreen(byUser = true)
        if (previous != null && previous !== tab) {
            hideFindBar()
            // The keyboard of a field on the page left behind would stay up over the next one, typing into nothing.
            if (previous.view?.isFocusedEditable == true)
                hideKeyboard(binding.root)
            previous.captureThumbnail()
            previous.view?.impl?.takeIf { it.isInitialized }?.setVisible(false)
        }
        activeTab = tab
        tab.lastActive = android.os.SystemClock.elapsedRealtime()
        // A discarded tab reloads its page when it is shown again.
        if (tab.view == null && !tab.isCrashed && tab.url != Tab.NEW_TAB_URL)
            tab.load(this, tab.pageUrl)
        tab.view?.impl?.takeIf { it.isInitialized }?.setVisible(true)
        showActiveTab()
    }

    /**
     * Closes a tab. When the user closes it themselves, [undoable] offers to bring it back, as in Chrome, for as long as
     * the message shows.
     */
    private fun closeTab(tab: Tab, undoable: Boolean = false) {
        val index = tabs.indexOf(tab)
        if (index < 0)
            return
        if (fullscreenTab === tab)
            exitFullscreen(byUser = true)
        val wasActive = activeTab === tab
        waitingPageDialogs.remove(tab)
        tab.close()
        tabs.removeAt(index)
        if (undoable)
            rememberClosedTab(tab, index, wasActive)
        if (tab.isIncognito && tabs.none { it.isIncognito }) {
            // The last incognito tab is gone (and its process with it): forget its cookies and site storage.
            forgetIncognito()
        }
        if (activeTab === tab) {
            activeTab = null
            hideFindBar()
            // Prefer the opener, then a neighbour in the same group, then one of the same kind (normal or incognito),
            // then any tab.
            val opener = tabs.find { it.id == tab.openerId }
            val sameGroup = tab.groupId?.let { id -> tabs.filter { it.groupId == id } }.orEmpty()
            val groupNeighbour = sameGroup.lastOrNull { tabs.indexOf(it) < index } ?: sameGroup.firstOrNull()
            val sameKind = tabs.filter { it.isIncognito == tab.isIncognito }
            val neighbour = sameKind.lastOrNull { tabs.indexOf(it) < index } ?: sameKind.firstOrNull()
            val next = opener ?: groupNeighbour ?: neighbour ?: tabs.lastOrNull { !it.isIncognito } ?: tabs.lastOrNull()
            if (next != null)
                activateTab(next)
            else if (!binding.tabSwitcher.root.isVisible)
                createTab(null, activate = true)
        }
        forgetEmptyGroups()
        updateTabCount()
        tabAdapter.refresh()
        saveTabs()
    }

    // --- Undoing closing tabs ---

    /** What brings a closed tab back: its page loads again, as it does in a discarded tab. */
    private class ClosedTab(
        val id: Long,
        val url: String,
        val title: String,
        /** What the message calls it. */
        val label: String,
        val openerId: Long?,
        val isIncognito: Boolean,
        val group: TabGroup?,
        val index: Int,
        val wasActive: Boolean,
        val favicon: Bitmap?,
        val thumbnail: Bitmap?,
        val webApp: WebApp?,
    )

    /** The tabs the user closed since the message offering to undo it showed, in the order they closed. */
    private val recentlyClosedTabs = mutableListOf<ClosedTab>()
    private var undoCloseSnackbar: Snackbar? = null
    private var undoCloseOfferPending = false

    /** Call before the tab's group may go. */
    private fun rememberClosedTab(tab: Tab, index: Int, wasActive: Boolean) {
        recentlyClosedTabs.add(ClosedTab(tab.id, tab.pageUrl, tab.title, tab.displayTitle, tab.openerId, tab.isIncognito, groupOf(tab), index, wasActive, tab.favicon, tab.thumbnail, tab.webApp))
        // Tabs that close together, as those of a group, get one message.
        if (undoCloseOfferPending)
            return
        undoCloseOfferPending = true
        binding.root.post {
            undoCloseOfferPending = false
            offerUndoClose()
        }
    }

    private fun offerUndoClose() {
        // Closing more tabs while the message shows adds them to what it undoes.
        val count = recentlyClosedTabs.size
        if (count == 0)
            return
        val message = if (count == 1) getString(R.string.tab_closed, recentlyClosedTabs[0].label) else resources.getQuantityString(R.plurals.tabs_closed, count, count)
        val snackbar = Snackbar.make(if (binding.tabSwitcher.root.isVisible) binding.tabSwitcher.root else binding.content, message, UNDO_CLOSE_DURATION_MS)
            .setAction(R.string.undo) { undoCloseTabs() }
        snackbar.addCallback(object : Snackbar.Callback() {
            override fun onDismissed(bar: Snackbar, event: Int) {
                // Another message took its place, or it timed out: the tabs stay closed.
                if (undoCloseSnackbar === bar) {
                    undoCloseSnackbar = null
                    recentlyClosedTabs.clear()
                }
            }
        })
        undoCloseSnackbar = snackbar
        snackbar.show()
    }

    private fun undoCloseTabs() {
        val closed = recentlyClosedTabs.toList()
        recentlyClosedTabs.clear()
        undoCloseSnackbar = null
        var reactivate: Tab? = null
        // Each tab was at its index once those closed before it were gone, so they go back the other way round.
        for (c in closed.asReversed()) {
            c.group?.let { group -> if (group !in tabGroups) tabGroups.add(group) }
            val tab = Tab(c.id, this, url = c.url, title = c.title, openerId = c.openerId, isIncognito = c.isIncognito, groupId = c.group?.id)
            tab.favicon = c.favicon
            tab.thumbnail = c.thumbnail
            tab.webApp = c.webApp
            tabs.add(c.index.coerceIn(0, tabs.size), tab)
            if (c.wasActive || (reactivate == null && activeTab == null))
                reactivate = tab
        }
        keepGroupsTogether()
        reactivate?.let { activateTab(it) }
        updateGroupView()
        updateTabCount()
        tabAdapter.refresh()
        saveTabs()
    }

    // --- Tab groups ---

    private fun groupOf(tab: Tab) = tab.groupId?.let { id -> tabGroups.find { it.id == id } }

    private fun tabsIn(group: TabGroup) = tabs.filter { it.groupId == group.id }

    /** Keeps the tabs of each group next to each other, where the group's first tab is. */
    private fun keepGroupsTogether() {
        val ordered = ArrayList<Tab>(tabs.size)
        val placed = HashSet<Long>()
        for (tab in tabs) {
            val groupId = tab.groupId
            if (groupId == null)
                ordered.add(tab)
            else if (placed.add(groupId))
                ordered.addAll(tabs.filter { it.groupId == groupId })
        }
        tabs.clear()
        tabs.addAll(ordered)
    }

    /** A group goes away with its last tab. */
    private fun forgetEmptyGroups() {
        tabGroups.removeAll { group -> tabs.none { it.groupId == group.id } }
        if (openGroup?.let { it !in tabGroups } == true)
            closeGroupView()
    }

    /** Makes a group of [tab], and asks for its name and color. */
    private fun addTabToNewGroup(tab: Tab) {
        val used = tabGroups.map { it.color }.toSet()
        val color = TabGroup.COLORS.indices.firstOrNull { it !in used } ?: (tabGroups.size % TabGroup.COLORS.size)
        editGroup(null, "", color, tab.isIncognito) { name, chosenColor ->
            val group = TabGroup(nextGroupId++, name, chosenColor, tab.isIncognito)
            tabGroups.add(group)
            moveTabToGroup(tab, group)
        }
    }

    private fun moveTabToGroup(tab: Tab, group: TabGroup) {
        val others = tabsIn(group).filter { it !== tab }
        tab.groupId = group.id
        // The tab joins the end of the group.
        if (others.isNotEmpty()) {
            tabs.remove(tab)
            tabs.add(tabs.indexOf(others.last()) + 1, tab)
        }
        afterGroupsChanged()
    }

    private fun removeTabFromGroup(tab: Tab) {
        val group = groupOf(tab) ?: return
        val members = tabsIn(group)
        tab.groupId = null
        // The tab goes next to the group it leaves.
        if (members.size > 1) {
            tabs.remove(tab)
            tabs.add(tabs.indexOf(members.last { it !== tab }) + 1, tab)
        }
        afterGroupsChanged()
    }

    private fun ungroup(group: TabGroup) {
        tabsIn(group).forEach { it.groupId = null }
        afterGroupsChanged()
    }

    private fun closeGroup(group: TabGroup) {
        val members = tabsIn(group)
        menuDialog()
            .setTitle(R.string.close_group)
            .setMessage(getString(R.string.close_group_message, group.displayName(this, members.size)))
            .setPositiveButton(R.string.close) { _, _ ->
                // Close the active tab last, so that the tab after it isn't one of those about to close.
                members.sortedBy { it === activeTab }.forEach { closeTab(it, undoable = true) }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun afterGroupsChanged() {
        keepGroupsTogether()
        forgetEmptyGroups()
        updateGroupView()
        tabAdapter.refresh()
        saveTabs()
    }

    /** Asks for a group's name and color: of a new group when [group] is null. */
    private fun editGroup(group: TabGroup?, name: String, color: Int, incognito: Boolean, onDone: (String, Int) -> Unit) {
        val field = EditText(this).apply {
            setText(name)
            setSelection(name.length)
            hint = getString(R.string.group_name_hint)
            isSingleLine = true
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or
                (if (incognito) android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS else 0)
            if (incognito)
                imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        }
        var chosen = color.coerceIn(0, TabGroup.COLORS.size - 1)
        val swatches = mutableListOf<View>()
        fun updateSwatches() = swatches.forEachIndexed { i, swatch ->
            val selected = i == chosen
            swatch.isSelected = selected
            swatch.scaleX = if (selected) 1f else 0.7f
            swatch.scaleY = swatch.scaleX
        }
        val palette = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(16), 0, 0)
            for (i in TabGroup.COLORS.indices) {
                val swatch = View(this@LadybirdActivity).apply {
                    setBackgroundResource(R.drawable.bg_group_dot)
                    backgroundTintList = ColorStateList.valueOf(getColor(TabGroup.COLORS[i]))
                    contentDescription = getString(TabGroup.COLOR_NAMES[i])
                    setOnClickListener {
                        chosen = i
                        updateSwatches()
                    }
                }
                swatches.add(swatch)
                // Round swatches, spread over the width.
                val cell = FrameLayout(this@LadybirdActivity)
                cell.addView(swatch, FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER))
                addView(cell, LinearLayout.LayoutParams(0, dp(32), 1f))
            }
        }
        updateSwatches()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(field)
            addView(palette)
        }
        val dialog = menuDialog()
            .setTitle(if (group == null) R.string.new_tab_group else R.string.edit_tab_group)
            .setView(container)
            .setPositiveButton(if (group == null) R.string.create_group else R.string.save) { _, _ -> onDone(field.text.toString().trim(), chosen) }
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        field.setOnEditorActionListener { _, _, _ ->
            dialog.getButton(Dialog.BUTTON_POSITIVE)?.performClick()
            true
        }
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        dialog.show()
        field.requestFocus()
        showKeyboard(field)
    }

    private fun renameGroup(group: TabGroup) {
        editGroup(group, group.name, group.color, group.isIncognito) { name, color ->
            group.name = name
            group.color = color
            afterGroupsChanged()
        }
    }

    /** Lets the user put a tab into a group, or take it out of its own. */
    private fun showTabGroupMenu(tab: Tab, anchor: View) {
        val popup = androidx.appcompat.widget.PopupMenu(this, anchor)
        val otherGroups = tabGroups.filter { it.isIncognito == tab.isIncognito && it.id != tab.groupId }
        popup.menu.add(0, 1, 0, R.string.add_tab_to_new_group)
        if (otherGroups.isNotEmpty())
            popup.menu.add(0, 2, 1, R.string.add_tab_to_group)
        if (tab.groupId != null)
            popup.menu.add(0, 3, 2, R.string.remove_from_group)
        popup.menu.add(0, 4, 3, R.string.close_tab)
        popup.setOnMenuItemClickListener {
            when (it.itemId) {
                1 -> addTabToNewGroup(tab)
                2 -> chooseGroupFor(tab, otherGroups)
                3 -> removeTabFromGroup(tab)
                4 -> closeTab(tab, undoable = true)
            }
            true
        }
        popup.show()
    }

    private fun chooseGroupFor(tab: Tab, groups: List<TabGroup>) {
        val labels = groups.map { group ->
            android.text.SpannableString("\u25CF  ${group.displayName(this, tabsIn(group).size)}").apply {
                setSpan(android.text.style.ForegroundColorSpan(group.colorValue(this@LadybirdActivity)), 0, 1, 0)
            }
        }.toTypedArray<CharSequence>()
        menuDialog()
            .setTitle(R.string.add_tab_to_group)
            .setItems(labels) { _, which -> moveTabToGroup(tab, groups[which]) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Puts the active tab's content on screen: its page, a new tab page, or the crash page. */
    private fun showActiveTab() {
        val tab = activeTab ?: return
        val container = binding.webContainer
        val view = tab.view
        for (i in container.childCount - 1 downTo 0) {
            if (container.getChildAt(i) !== view)
                container.removeViewAt(i)
        }
        if (view != null && view.parent !== container) {
            (view.parent as? ViewGroup)?.removeView(view)
            container.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        val showNtp = tab.isNewTabPage && !tab.isCrashed
        binding.sadTab.isVisible = tab.isCrashed
        binding.ntp.root.isVisible = showNtp && !tab.isIncognito
        binding.incognitoNtp.root.isVisible = showNtp && tab.isIncognito
        if (binding.ntp.root.isVisible)
            refreshNewTabPage()
        updateToolbar()
        updateTabCount()
        applyChromeColors()
        binding.root.post { showWaitingPageDialogs() }
    }

    private fun updateTabCount() {
        // Like the switcher, the toolbar counts the tabs of the kind you're in.
        updateScreenshotPolicy()
        val incognito = activeTab?.isIncognito == true
        val count = tabs.count { it.isIncognito == incognito }
        binding.tabCount.text = if (count > 99) ":D" else count.toString()
        val normal = tabs.count { !it.isIncognito }
        binding.tabSwitcher.switcherSegmentNormal.text = resources.getQuantityString(R.plurals.open_tabs, normal, normal)
        binding.tabSwitcher.switcherIncognitoCount.text = tabs.count { it.isIncognito }.toString()
    }

    private fun updateToolbar() {
        val tab = activeTab ?: return
        // An installed site has its own bar: its name while on its pages, else the address it went to.
        val webApp = tab.webApp
        // A custom tab's bar has the site, which can't be changed, and a button that closes it.
        val customTab = tab.customTab
        val hasOwnBar = webApp != null || customTab != null
        binding.closeButton.isVisible = customTab != null && !isEditingUrl
        binding.newTabButton.isVisible = !hasOwnBar && !isEditingUrl
        binding.tabSwitcherButton.isVisible = !hasOwnBar && !isEditingUrl
        binding.urlField.isFocusableInTouchMode = !hasOwnBar
        binding.urlField.isFocusable = !hasOwnBar
        if (!isEditingUrl) {
            val url = tab.url
            binding.urlField.setText(when {
                url == Tab.NEW_TAB_URL -> ""
                tab.isReaderView -> displayUrl(tab.pageUrl)
                webApp != null && webApp.isInScope(url) && WebApps.isSecure(url) -> webApp.name
                customTab != null -> displayUrl(Regex("^https?://[^/?#]*", RegexOption.IGNORE_CASE).find(url)?.value ?: url)
                else -> displayUrl(url)
            })
            binding.securityIcon.setImageResource(
                when {
                    url == Tab.NEW_TAB_URL -> if (tab.isIncognito) R.drawable.ic_incognito else R.drawable.ic_search
                    tab.isReaderView -> R.drawable.ic_list
                    tab.isErrorPage -> R.drawable.ic_info
                    url.startsWith("https://") -> R.drawable.ic_lock
                    else -> R.drawable.ic_info
                }
            )
        }
        val progress = binding.progress
        if (tab.isLoading) {
            progress.visibility = View.VISIBLE
            progress.setProgressCompat((tab.loadProgress * 1000).toInt(), true)
        } else if (progress.visibility == View.VISIBLE) {
            progress.setProgressCompat(1000, true)
            progress.postDelayed({ if (activeTab?.isLoading != true) progress.visibility = View.INVISIBLE }, 250)
        }
    }

    /**
     * The address as the address bar shows it. The end of the host tells whose site it is, so a host that doesn't fit
     * loses its start, and the user name that can come before the host, which can look like another site, is left out.
     */
    private fun displayUrl(url: String): CharSequence {
        val match = Regex("^(https?://)([^/?#]*)(.*)$", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)).find(url)
            ?: return url.removeSuffix("/")
        val (scheme, authority, rest) = match.destructured
        val host = authority.substringAfterLast('@')
        val isSecure = scheme.equals("https://", ignoreCase = true)
        val prefix = if (isSecure) "" else getString(R.string.not_secure) + "  "
        val field = binding.urlField
        val room = field.width - field.paddingStart - field.paddingEnd - field.paint.measureText(prefix)
        val shownHost = if (field.width > 0) TextUtils.ellipsize(host, field.paint, room, TextUtils.TruncateAt.START).toString() else host
        val text = SpannableStringBuilder(prefix + (shownHost + rest).removeSuffix("/"))
        if (!isSecure)
            text.setSpan(ForegroundColorSpan(dangerColor), 0, prefix.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return text
    }

    /** Red that can be read on the address bar, whose color a page's theme color or the incognito colors can set. */
    private val dangerColor get() =
        if (ColorUtils.calculateLuminance(binding.urlField.currentTextColor) > 0.5) Color.rgb(255, 180, 171) else Color.rgb(179, 38, 30)

    /** Keeps incognito pages out of screenshots, screen recordings and the pictures that Android keeps of recent apps. */
    private fun updateScreenshotPolicy() {
        val showsIncognito = activeTab?.isIncognito == true || (binding.tabSwitcher.root.isVisible && switcherShowsIncognito)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            setRecentsScreenshotEnabled(!showsIncognito)
        if (showsIncognito)
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    private fun reloadCrashedTab(tab: Tab) {
        tab.isCrashed = false
        tab.load(this, tab.pageUrl)
        showActiveTab()
    }

    private fun saveTabs() {
        if (!::store.isInitialized)
            return
        // Incognito tabs are never written to disk.
        val normal = if (store.closeTabsOnExit) emptyList() else tabs.filter { !it.isIncognito }
        val saved = normal.map { BrowserStore.SavedTab(it.pageUrl, it.title, it.webApp?.id, it.groupId) }
        val groups = tabGroups.filter { group -> !group.isIncognito && normal.any { it.groupId == group.id } }
        store.saveTabs(saved, normal.indexOf(activeTab).coerceAtLeast(0), groups.map { BrowserStore.SavedTabGroup(it.id, it.name, it.color) })
    }

    private fun restoreTabs() {
        if (store.closeTabsOnExit)
            return
        val (saved, activeIndex) = store.loadTabs()
        for (g in store.loadTabGroups())
            tabGroups.add(TabGroup(g.id, g.name, g.color))
        nextGroupId = (tabGroups.maxOfOrNull { it.id } ?: 0) + 1
        for (s in saved) {
            // Restored tabs stay unloaded until they are shown.
            val groupId = s.groupId?.takeIf { id -> tabGroups.any { it.id == id } }
            tabs.add(Tab(nextTabId++, this, url = s.url, title = s.title, groupId = groupId).apply { webApp = s.webAppId?.let { webApps[it] } })
        }
        val active = tabs.getOrNull(activeIndex.coerceIn(0, maxOf(0, tabs.size - 1)))
        keepGroupsTogether()
        tabGroups.removeAll { group -> tabs.none { it.groupId == group.id } }
        active?.let { activateTab(it) }
    }

    // --- TabHost ---

    override fun configureNewView(tab: Tab, view: WebView) {
        view.desktopLayout = store.desktopSiteByDefault
        view.presize(binding.webContainer.width, binding.webContainer.height)
        // A tab gets its view when it first loads a page, after it was shown on the new tab page. The Hub doesn't paint a
        // view it thinks is hidden.
        if (tab === activeTab && !binding.tabSwitcher.root.isVisible)
            view.impl.setVisible(true)
    }

    // --- Swiping the toolbar to the tab before or after, as in Chrome ---

    private class ToolbarSwipe(val downX: Float, val downY: Float, val velocity: VelocityTracker) {
        var dragging = false
    }

    private var toolbarSwipe: ToolbarSwipe? = null

    /** The tab before (-1) or after (+1) the active one, among the tabs of its kind, as the tab switcher lists them. */
    private fun neighbourTab(direction: Int): Tab? {
        val tab = activeTab ?: return null
        val sameKind = tabs.filter { it.isIncognito == tab.isIncognito }
        val index = sameKind.indexOf(tab)
        return if (index < 0) null else sameKind.getOrNull(index + direction)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (handleToolbarSwipe(event))
            return true
        return super.dispatchTouchEvent(event)
    }

    /** Takes the touch over once a gesture on the toolbar turns out to be a sideways swipe. */
    private fun handleToolbarSwipe(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                toolbarSwipe?.velocity?.recycle()
                toolbarSwipe = null
                if (!::binding.isInitialized || isEditingUrl || isFinding || binding.tabSwitcher.root.isVisible || menuPopup?.isShowing == true)
                    return false
                if (activeTab?.webApp != null || activeTab?.customTab != null)
                    return false
                val bounds = android.graphics.Rect()
                if (!binding.toolbarContainer.getGlobalVisibleRect(bounds) || !bounds.contains(event.rawX.toInt(), event.rawY.toInt()))
                    return false
                toolbarSwipe = ToolbarSwipe(event.rawX, event.rawY, VelocityTracker.obtain()).also { it.velocity.addMovement(event) }
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                val swipe = toolbarSwipe ?: return false
                swipe.velocity.addMovement(event)
                val dx = event.rawX - swipe.downX
                val dy = event.rawY - swipe.downY
                if (!swipe.dragging) {
                    val slop = ViewConfiguration.get(this).scaledTouchSlop * 1.5f
                    if (kotlin.math.abs(dy) > slop && kotlin.math.abs(dy) > kotlin.math.abs(dx)) {
                        toolbarSwipe = null
                        swipe.velocity.recycle()
                        return false
                    }
                    if (kotlin.math.abs(dx) < slop || kotlin.math.abs(dx) < 2 * kotlin.math.abs(dy))
                        return false
                    swipe.dragging = true
                    // The buttons and the address field under the finger stop following it.
                    val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
                    super.dispatchTouchEvent(cancel)
                    cancel.recycle()
                    binding.content.animate().cancel()
                }
                // The page follows the finger, and resists where there's no tab to go to.
                val hasNeighbour = neighbourTab(if (dx < 0) 1 else -1) != null
                binding.content.translationX = if (hasNeighbour) dx else dx * 0.15f
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val swipe = toolbarSwipe ?: return false
                toolbarSwipe = null
                swipe.velocity.addMovement(event)
                swipe.velocity.computeCurrentVelocity(1000)
                val velocityX = swipe.velocity.xVelocity
                swipe.velocity.recycle()
                if (!swipe.dragging)
                    return false
                val dx = event.rawX - swipe.downX
                val width = binding.content.width.toFloat().coerceAtLeast(1f)
                val direction = if (dx < 0) 1 else -1
                val target = neighbourTab(direction)
                val flung = kotlin.math.abs(velocityX) > dpf(800f) && (velocityX < 0) == (dx < 0)
                if (event.actionMasked == MotionEvent.ACTION_UP && target != null && (kotlin.math.abs(dx) > width / 4 || flung))
                    slideToTab(target, direction)
                else
                    binding.content.animate().translationX(0f).setDuration(180).start()
                return true
            }
        }
        return false
    }

    /** Slides the page out to the side it was swiped to, and the tab from the other side in. */
    private fun slideToTab(target: Tab, direction: Int) {
        val content = binding.content
        val width = content.width.toFloat()
        content.animate()
            .translationX(-direction * width)
            .setDuration(140)
            .withEndAction {
                activateTab(target)
                content.translationX = direction * width
                content.animate().translationX(0f).setDuration(180).start()
            }
            .start()
    }

    // --- Pull to refresh ---

    private var pullIndicator: ImageView? = null
    private var pullSpinner: CircularProgressDrawable? = null
    /** The tab that a pull is refreshing, until its page has loaded. */
    private var pullRefreshingTab: Tab? = null
    private var pullRefreshSawLoading = false
    private val hidePullIndicatorRunnable = Runnable { hidePullIndicator() }

    private fun pullIndicatorView(): ImageView {
        pullIndicator?.let { return it }
        val spinner = CircularProgressDrawable(this).apply {
            setStyle(CircularProgressDrawable.DEFAULT)
            setColorSchemeColors(getColor(R.color.accent))
        }
        val indicator = ImageView(this).apply {
            setImageDrawable(spinner)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(getColor(R.color.menu_bg))
            }
            elevation = dpf(6f)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            isVisible = false
        }
        binding.content.addView(indicator, FrameLayout.LayoutParams(dp(40), dp(40), Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        pullIndicator = indicator
        pullSpinner = spinner
        return indicator
    }

    override fun onTabPullToRefresh(tab: Tab, progress: Float) {
        if (tab !== activeTab || pullRefreshingTab != null)
            return
        val indicator = pullIndicatorView()
        val spinner = pullSpinner!!
        indicator.animate().cancel()
        indicator.isVisible = true
        // The indicator comes down with the finger, more and more slowly past the distance that refreshes.
        val pulled = if (progress <= 1f) progress else 1f + (1f - 1f / progress) * 0.5f
        indicator.translationY = -dpf(40f) + pulled * dpf(104f)
        indicator.alpha = (0.3f + progress).coerceAtMost(1f)
        spinner.stop()
        spinner.arrowEnabled = true
        spinner.setArrowScale(progress.coerceAtMost(1f))
        spinner.setStartEndTrim(0f, 0.8f * progress.coerceAtMost(1f))
        spinner.progressRotation = 0.25f * progress
        indicator.rotation = 0f
    }

    override fun onTabPullToRefreshEnd(tab: Tab, refresh: Boolean) {
        if (tab !== activeTab || pullRefreshingTab != null)
            return
        if (!refresh) {
            hidePullIndicator()
            return
        }
        val indicator = pullIndicatorView()
        val spinner = pullSpinner!!
        indicator.animate().translationY(dpf(24f)).alpha(1f).setDuration(150).start()
        spinner.arrowEnabled = false
        spinner.start()
        pullRefreshingTab = tab
        pullRefreshSawLoading = false
        tab.view?.impl?.reload()
        indicator.removeCallbacks(hidePullIndicatorRunnable)
        indicator.postDelayed(hidePullIndicatorRunnable, 15_000)
    }

    private fun hidePullIndicator() {
        pullRefreshingTab = null
        val indicator = pullIndicator ?: return
        indicator.removeCallbacks(hidePullIndicatorRunnable)
        indicator.animate().translationY(-dpf(40f)).alpha(0f).setDuration(200).withEndAction {
            indicator.isVisible = false
            pullSpinner?.stop()
        }.start()
    }

    override fun onTabStateChanged(tab: Tab) {
        // The indicator of a pull to refresh spins until the page has started loading again and finished.
        if (tab === pullRefreshingTab) {
            if (tab.isLoading)
                pullRefreshSawLoading = true
            else if (pullRefreshSawLoading)
                hidePullIndicator()
        }
        if (tab === activeTab) {
            if (tab.view != null && (binding.ntp.root.isVisible || binding.incognitoNtp.root.isVisible)) {
                showActiveTab()
            } else {
                updateToolbar()
                applyChromeColors()
            }
        }
        if (binding.tabSwitcher.root.isVisible)
            tabAdapter.refresh()
    }

    override fun onTabNavigated(tab: Tab, url: String, title: String) {
        if (tab.isIncognito)
            return
        store.recordVisit(url, title)
        // Save as we go: Android can kill the app in the background without calling onPause again.
        saveTabs()
    }

    override fun onTabRequestsNewTab(opener: Tab, activate: Boolean, pageIndex: Long): Tab? {
        val tab = Tab(nextTabId++, this, url = "about:blank", openerId = opener.id, isIncognito = opener.isIncognito, groupId = opener.groupId)
        val index = tabs.indexOf(opener) + 1
        tabs.add(index.coerceIn(0, tabs.size), tab)
        keepGroupsTogether()
        tab.ensureView(this, pageIndex)
        if (activate)
            activateTab(tab)
        else
            updateTabCount()
        return tab
    }

    override fun onTabRequestsClose(tab: Tab) {
        binding.root.post { closeTab(tab) }
    }

    override fun onTabRequestsActivate(tab: Tab) {
        if (tab !== activeTab)
            activateTab(tab)
    }

    private fun allowedHostsWithoutHttps(tab: Tab) = if (tab.isIncognito) incognitoHostsWithoutHttps else hostsWithoutHttps

    /** The address to download: Android's download manager doesn't know of the engine's upgrades to HTTPS. */
    private fun downloadUrl(tab: Tab, url: String): String {
        val uri = Uri.parse(url)
        val host = uri.host?.lowercase()?.trimEnd('.') ?: return url
        val isOnInternet = host.contains('.') && !InetAddresses.isNumericAddress(host) && LOCAL_SUFFIXES.none { host.endsWith(it) }
        if (!store.httpsFirst || uri.scheme != "http" || !isOnInternet || host in allowedHostsWithoutHttps(tab))
            return url
        return uri.buildUpon().scheme("https").build().toString()
    }

    /** A request to this host used HTTPS although it was asked for without. Pages can make many such requests. */
    private fun onUpgradedToHttps(host: String, isPrivate: Boolean) {
        val upgraded = if (isPrivate) incognitoUpgradedHosts else upgradedHosts
        if (upgraded.size >= MAXIMUM_UPGRADED_HOSTS)
            upgraded.clear()
        upgraded[host.lowercase().trimEnd('.')] = SystemClock.elapsedRealtime()
    }

    override fun onTabLoadFailed(tab: Tab) {
        val uri = Uri.parse(tab.url)
        val host = uri.host?.lowercase()?.trimEnd('.') ?: return
        val allowed = allowedHostsWithoutHttps(tab)
        val upgradedAt = (if (tab.isIncognito) incognitoUpgradedHosts else upgradedHosts)[host] ?: return
        if (!store.httpsFirst || uri.scheme !in setOf("http", "https") || tab !== activeTab || host in allowed)
            return
        if (SystemClock.elapsedRealtime() - upgradedAt > UPGRADE_MILLIS)
            return
        val url = uri.buildUpon().scheme("http").build().toString()
        menuDialog()
            .setTitle(R.string.https_first_title)
            .setMessage(getString(R.string.https_first_message, host))
            .setPositiveButton(R.string.https_first_go_back, null)
            .setNegativeButton(R.string.https_first_continue) { _, _ ->
                val view = tab.view ?: return@setNegativeButton
                allowed.add(host)
                view.impl.allowHostWithoutHttps(host)
                tab.load(this, url)
            }
            .show()
    }

    override fun isTabActive(tab: Tab) = tab === activeTab

    override fun onTabCrashed(tab: Tab) {
        if (tab === fullscreenTab)
            exitFullscreen(byUser = false)
        if (tab === activeTab)
            showActiveTab()
    }

    override fun onTabContextMenu(tab: Tab, kind: Int, url: String?, hasImage: Boolean) {
        if (kind == WebViewImplementation.CONTEXT_MENU_EDITABLE) {
            showEditMenu(tab, url)
            return
        }
        if (url == null || kind == WebViewImplementation.CONTEXT_MENU_PAGE)
            return
        val sheet = BottomSheetDialog(this)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, dp(16))
        }
        content.addView(TextView(this).apply {
            text = url
            maxLines = 2
            setTextAppearance(R.style.TextAppearance_Ladybird_Muted)
            setPadding(dp(20), dp(4), dp(20), dp(12))
        })
        content.addView(View(this).apply {
            setBackgroundColor(getColor(R.color.divider))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply { setMargins(0, 0, 0, dp(4)) }
        })
        fun item(icon: Int, label: String, action: () -> Unit) {
            content.addView(menuRow(icon, label) {
                sheet.dismiss()
                action()
            })
        }
        val isImage = kind == WebViewImplementation.CONTEXT_MENU_IMAGE
        if (tab.isIncognito) {
            item(R.drawable.ic_incognito, if (isImage) "Open image in incognito tab" else "Open in incognito tab") { openInBackground(tab, url) }
        } else {
            item(R.drawable.ic_open_in_new, if (isImage) "Open image in new tab" else "Open in new tab") { openInBackground(tab, url) }
            item(R.drawable.ic_incognito, "Open in incognito tab") {
                createTab(url, activate = true, incognito = true)
            }
        }
        item(R.drawable.ic_download, if (isImage) "Download image" else "Download link") {
            downloadFromTab(tab, url, "", "", byUser = true)
        }
        // The image's pixels, which the page reads when they're asked for: no download, and it works for images that
        // only the page could fetch.
        if (isImage && hasImage)
            item(R.drawable.ic_content_copy, "Copy image") { copyImage(tab) }
        item(R.drawable.ic_content_copy, if (isImage) "Copy image address" else "Copy link address") { copyToClipboard(url) }
        if (isImage && hasImage)
            item(R.drawable.ic_share, "Share image") { shareImage(tab) }
        item(R.drawable.ic_share, if (isImage) "Share image link" else "Share link") { shareUrl(url, null) }
        sheet.setContentView(content)
        sheet.show()
    }

    /** What a long press on a text field offers. */
    private fun showEditMenu(tab: Tab, selectedText: String?) {
        val view = tab.view ?: return
        val sheet = BottomSheetDialog(this)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, dp(16))
        }
        fun item(icon: Int, label: Int, action: () -> Unit) {
            content.addView(menuRow(icon, getString(label)) {
                sheet.dismiss()
                action()
            })
        }
        item(R.drawable.ic_content_paste, R.string.paste) { view.impl.paste() }
        if (!selectedText.isNullOrEmpty())
            item(R.drawable.ic_content_copy, R.string.copy) { copyToClipboard(selectedText) }
        item(R.drawable.ic_select_all, R.string.select_all) { view.impl.selectAll() }
        if (view.autofill.canRequest)
            item(R.drawable.ic_lock, R.string.autofill) { view.post { view.autofill.request() } }
        sheet.setContentView(content)
        sheet.show()
    }

    private fun openInBackground(opener: Tab, url: String) {
        val tab = createTab(url, activate = false, opener = opener)
        Snackbar.make(binding.content, if (tab.isIncognito) "Incognito tab opened in background" else "Tab opened in background", Snackbar.LENGTH_LONG)
            .setAction("Switch") { activateTab(tab) }
            .show()
    }

    override fun onTabAlert(tab: Tab, message: String): Unit = showPageDialog(tab, { tab.view?.impl?.alertClosed() }) {
        val stop = stopDialogsBox(tab)
        menuDialog()
            .setTitle(dialogTitle(tab))
            .setMessage(message)
            .apply { stop?.let { setView(pageDialogView(it)) } }
            .setPositiveButton(android.R.string.ok, null)
            .showForPage({ stopDialogsIfChecked(tab, stop); tab.view?.impl?.alertClosed() }) { onTabAlert(tab, message) }
    }

    override fun onTabConfirm(tab: Tab, message: String): Unit = showPageDialog(tab, { tab.view?.impl?.confirmClosed(false) }) {
        val stop = stopDialogsBox(tab)
        var accepted = false
        menuDialog()
            .setTitle(dialogTitle(tab))
            .setMessage(message)
            .apply { stop?.let { setView(pageDialogView(it)) } }
            .setPositiveButton(android.R.string.ok) { _, _ -> accepted = true }
            .setNegativeButton(android.R.string.cancel, null)
            .showForPage({ stopDialogsIfChecked(tab, stop); tab.view?.impl?.confirmClosed(accepted) }) { onTabConfirm(tab, message) }
    }

    override fun onTabPrompt(tab: Tab, message: String, default: String): Unit = showPageDialog(tab, { tab.view?.impl?.promptClosed(null) }) {
        val stop = stopDialogsBox(tab)
        val input = EditText(this).apply { setText(default) }
        var response: String? = null
        menuDialog()
            .setTitle(dialogTitle(tab))
            .setMessage(message)
            .setView(pageDialogView(input, stop))
            .setPositiveButton(android.R.string.ok) { _, _ -> response = input.text.toString() }
            .setNegativeButton(android.R.string.cancel, null)
            .showForPage({ stopDialogsIfChecked(tab, stop); tab.view?.impl?.promptClosed(response) }) { onTabPrompt(tab, message, input.text.toString()) }
    }

    /** Dialogs of pages in tabs that aren't on screen, which wait for the user to go to their tab. */
    private class WaitingPageDialog(val show: () -> Unit, val dismiss: () -> Unit)
    private val waitingPageDialogs = mutableMapOf<Tab, MutableList<WaitingPageDialog>>()

    /**
     * Shows a dialog of [tab]'s page, but only over that page: the dialog of a tab that isn't on screen waits until the
     * user goes to the tab, as over another page it would pass for that page's. A page that the user stopped from showing
     * more dialogs gets the answer of [dismiss] at once.
     */
    private fun showPageDialog(tab: Tab, dismiss: () -> Unit, show: () -> Unit) {
        if (tab.blocksPageDialogs) {
            dismiss()
            return
        }
        if (tab !== activeTab || binding.tabSwitcher.root.isVisible) {
            waitingPageDialogs.getOrPut(tab) { mutableListOf() }.add(WaitingPageDialog({ showPageDialog(tab, dismiss, show) }, dismiss))
            return
        }
        tab.pageDialogCount++
        show()
    }

    private fun showWaitingPageDialogs() {
        val tab = activeTab?.takeIf { !binding.tabSwitcher.root.isVisible } ?: return
        waitingPageDialogs.remove(tab)?.forEach { it.show() }
    }

    /** From a page's second dialog on, a box that stops it from showing more, as a page could show them without end. */
    private fun stopDialogsBox(tab: Tab): CheckBox? =
        if (tab.pageDialogCount > 1) CheckBox(this).apply { text = "Don't let this page show more dialogs" } else null

    private fun stopDialogsIfChecked(tab: Tab, box: CheckBox?) {
        if (box?.isChecked == true)
            tab.blocksPageDialogs = true
    }

    private fun pageDialogView(vararg views: View?): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(8), dp(20), 0)
        for (view in views.filterNotNull())
            addView(view)
    }

    /** The dialogs of pages, which wait until they're closed, and what shows them again. */
    private val pageDialogs = mutableMapOf<Dialog, () -> Unit>()

    private fun MaterialAlertDialogBuilder.showForPage(onClose: () -> Unit, reopen: () -> Unit) = create().showForPage(onClose, reopen)

    private fun Dialog.showForPage(onClose: () -> Unit, reopen: () -> Unit): Dialog {
        val dialog = this
        pageDialogs[dialog] = reopen
        dialog.setOnDismissListener {
            if (pageDialogs.remove(dialog) != null)
                onClose()
        }
        dialog.show()
        return dialog
    }

    /**
     * Has the buttons that allow something (positive and neutral) of a dialog that a page brought up ignore taps for a
     * moment after it shows. A page could otherwise have the user tap twice, quickly, where the button will come.
     */
    private fun Dialog.holdAllowingButtons() {
        val dialog = this as? androidx.appcompat.app.AlertDialog ?: return
        val buttons = listOf(DialogInterface.BUTTON_POSITIVE, DialogInterface.BUTTON_NEUTRAL).mapNotNull { dialog.getButton(it) }
        for (button in buttons)
            button.isEnabled = false
        binding.root.postDelayed({ buttons.forEach { it.isEnabled = true } }, DIALOG_BUTTON_DELAY_MS)
    }

    private fun dialogTitle(tab: Tab) = "${BrowserStore.hostOf(tab.url)} says"

    override fun onTabSelectDropdown(tab: Tab, labels: Array<String>, ids: IntArray, enabled: BooleanArray, selectedIndex: Int) {
        var chosen = -1
        val adapter = object : ArrayAdapter<String>(this, android.R.layout.simple_list_item_single_choice, labels) {
            override fun isEnabled(position: Int) = enabled[position]
            override fun areAllItemsEnabled() = false
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = super.getView(position, convertView, parent)
                view.alpha = if (enabled[position] || ids[position] < 0) 1f else 0.4f
                return view
            }
        }
        menuDialog()
            .setSingleChoiceItems(adapter, selectedIndex) { dialog, which ->
                if (enabled[which]) {
                    chosen = ids[which]
                    dialog.dismiss()
                }
            }
            .showForPage({ tab.view?.impl?.selectDropdownClosed(chosen) }) { onTabSelectDropdown(tab, labels, ids, enabled, selectedIndex) }
    }

    // --- Pickers and permissions of pages ---

    /** Asks for the files of an <input type=file>. MIME types, which can end in a wildcard, or extensions such as .pdf. */
    override fun onTabFilePicker(tab: Tab, types: Array<String>, multiple: Boolean) {
        if (pendingFilePickerTab != null) {
            tab.view?.impl?.filePickerClosed(emptyArray(), IntArray(0))
            return
        }
        val mimeTypes = types.map {
            if (it.startsWith(".")) MimeTypeMap.getSingleton().getMimeTypeFromExtension(it.drop(1).lowercase()) ?: "*/*" else it.lowercase()
        }.distinct()
        val intent = Intent(Intent.ACTION_GET_CONTENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multiple)
        when {
            mimeTypes.isEmpty() || "*/*" in mimeTypes -> intent.type = "*/*"
            mimeTypes.size == 1 -> intent.type = mimeTypes[0]
            else -> intent.setType("*/*").putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes.toTypedArray())
        }
        pendingFilePickerTab = tab
        try {
            filePicker.launch(intent)
        } catch (e: ActivityNotFoundException) {
            pendingFilePickerTab = null
            tab.view?.impl?.filePickerClosed(emptyArray(), IntArray(0))
            Toast.makeText(this, "No app can pick files", Toast.LENGTH_SHORT).show()
        }
    }

    private val filePicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val tab = pendingFilePickerTab ?: return@registerForActivityResult
        pendingFilePickerTab = null
        val data = result.data
        val uris = mutableListOf<Uri>()
        if (result.resultCode == RESULT_OK && data != null) {
            val clip = data.clipData
            if (clip != null)
                (0 until clip.itemCount).mapNotNullTo(uris) { clip.getItemAt(it).uri }
            else
                data.data?.let { uris.add(it) }
        }
        // Files of cloud storage can take a while to open, as they're fetched first.
        val resolver = applicationContext.contentResolver
        Thread {
            val names = mutableListOf<String>()
            val fds = mutableListOf<Int>()
            for (uri in uris) {
                try {
                    val fd = resolver.openFileDescriptor(uri, "r")?.detachFd() ?: continue
                    names.add(displayName(uri))
                    fds.add(fd)
                } catch (e: Exception) {
                    android.util.Log.w("Ladybird", "Couldn't open a picked file: $e")
                }
            }
            binding.root.post {
                val impl = tab.view?.impl
                if (impl == null)
                    fds.forEach { ParcelFileDescriptor.adoptFd(it).close() }
                else
                    impl.filePickerClosed(names.toTypedArray(), fds.toIntArray())
                if (fds.size < uris.size)
                    Toast.makeText(this, "Couldn't open a file", Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    private fun displayName(uri: Uri): String {
        try {
            applicationContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0))
                    return cursor.getString(0)
            }
        } catch (e: Exception) {
            // The name is only nice to have.
        }
        return uri.lastPathSegment?.substringAfterLast('/')?.ifEmpty { null } ?: "file"
    }

    override fun onTabColorPicker(tab: Tab, color: Int) {
        var picked: Int? = null
        var current = color or 0xff000000.toInt()
        val preview = View(this).apply {
            background = GradientDrawable().apply {
                cornerRadius = dpf(8f)
                setColor(current)
                setStroke(dpf(1f).toInt(), getColor(R.color.border))
            }
        }
        val hex = EditText(this).apply {
            setSingleLine()
            inputType = EditorInfo.TYPE_CLASS_TEXT or EditorInfo.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            hint = "#rrggbb"
        }
        val sliders = mutableListOf<SeekBar>()
        var updating = false
        val original = current
        var didUpdatePage = false
        fun show(newColor: Int, fromHex: Boolean = false) {
            current = newColor or 0xff000000.toInt()
            (preview.background as GradientDrawable).setColor(current)
            // The page shows the color while it's being picked, as other browsers' pickers do.
            if (current != original || didUpdatePage) {
                tab.view?.impl?.colorPickerUpdate(current)
                didUpdatePage = true
            }
            updating = true
            sliders[0].progress = Color.red(current)
            sliders[1].progress = Color.green(current)
            sliders[2].progress = Color.blue(current)
            if (!fromHex)
                hex.setText(String.format(java.util.Locale.ROOT, "#%06x", current and 0xffffff))
            updating = false
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), 0)
            addView(preview, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)))
            val grid = GridLayout(context).apply {
                columnCount = 8
                setPadding(0, dp(12), 0, dp(4))
            }
            for (swatch in COLOR_SWATCHES) {
                grid.addView(View(context).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(swatch)
                        setStroke(dpf(1f).toInt(), getColor(R.color.border))
                    }
                    contentDescription = String.format(java.util.Locale.ROOT, "#%06x", swatch and 0xffffff)
                    setOnClickListener { show(swatch) }
                }, GridLayout.LayoutParams(GridLayout.spec(GridLayout.UNDEFINED, 1f), GridLayout.spec(GridLayout.UNDEFINED, 1f)).apply {
                    width = 0
                    height = dp(30)
                    setMargins(dp(3), dp(3), dp(3), dp(3))
                })
            }
            addView(grid)
            for ((index, channel) in listOf("Red", "Green", "Blue").withIndex()) {
                val slider = SeekBar(context).apply {
                    max = 255
                    contentDescription = channel
                    val tint = ColorStateList.valueOf(intArrayOf(0xffe53935.toInt(), 0xff43a047.toInt(), 0xff1e88e5.toInt())[index])
                    progressTintList = tint
                    thumbTintList = tint
                    setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                            if (updating || !fromUser)
                                return
                            val r = if (index == 0) value else Color.red(current)
                            val g = if (index == 1) value else Color.green(current)
                            val b = if (index == 2) value else Color.blue(current)
                            show(Color.rgb(r, g, b))
                        }
                        override fun onStartTrackingTouch(bar: SeekBar) {}
                        override fun onStopTrackingTouch(bar: SeekBar) {}
                    })
                }
                sliders.add(slider)
                addView(slider, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(36)))
            }
            addView(hex)
        }
        hex.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(text: Editable) {
                if (updating)
                    return
                val value = text.toString().trim().removePrefix("#")
                if (value.length == 6)
                    value.toIntOrNull(16)?.let { show(it, fromHex = true) }
            }
            override fun beforeTextChanged(text: CharSequence, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(text: CharSequence, start: Int, before: Int, count: Int) {}
        })
        show(current)
        menuDialog()
            .setView(android.widget.ScrollView(this).apply { addView(content) })
            .setPositiveButton(android.R.string.ok) { _, _ -> picked = current }
            .setNegativeButton(android.R.string.cancel, null)
            .showForPage({
                // A canceled picker puts back the color that the page had.
                if (picked == null && didUpdatePage)
                    tab.view?.impl?.colorPickerUpdate(original)
                tab.view?.impl?.colorPickerClosed(picked)
            }) { onTabColorPicker(tab, current) }
    }

    /** For an input of type date, month, week, time or datetime-local, in the forms HTML gives their values. */
    override fun onTabDatePicker(tab: Tab, type: String, value: String, minimum: String, maximum: String) {
        val close: (String?) -> Unit = { picked -> tab.view?.impl?.datePickerClosed(picked) }
        if (type == "time") {
            showTimePicker(value, close)
            return
        }
        showDatePicker(type, value, minimum, maximum) { date ->
            if (date.isNullOrEmpty() || type != "datetime-local") {
                close(date)
                return@showDatePicker
            }
            showTimePicker(value.substringAfter('T', "")) { time ->
                close(if (time.isNullOrEmpty()) time else "${date}T$time")
            }
        }
    }

    private fun parseDate(type: String, value: String): LocalDate? = runCatching {
        when (type) {
            "month" -> LocalDate.parse("$value-01")
            "week" -> {
                val (year, week) = value.split("-W").map { it.toInt() }
                LocalDate.of(year, 1, 4).with(IsoFields.WEEK_OF_WEEK_BASED_YEAR, week.toLong()).with(DayOfWeek.MONDAY)
            }
            else -> LocalDate.parse(value.take(10))
        }
    }.getOrNull()

    private fun formatDate(type: String, date: LocalDate): String = when (type) {
        "month" -> String.format(java.util.Locale.ROOT, "%04d-%02d", date.year, date.monthValue)
        "week" -> String.format(java.util.Locale.ROOT, "%04d-W%02d", date.get(IsoFields.WEEK_BASED_YEAR), date.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR))
        else -> String.format(java.util.Locale.ROOT, "%04d-%02d-%02d", date.year, date.monthValue, date.dayOfMonth)
    }

    /** Answers with the date in the form of the type, an empty string to clear it, or null if nothing was picked. */
    private fun showDatePicker(type: String, value: String, minimum: String, maximum: String, done: (String?) -> Unit) {
        val date = parseDate(type, value) ?: LocalDate.now()
        var picked: String? = null
        val dialog = DatePickerDialog(this, { _, year, month, day -> picked = formatDate(type, LocalDate.of(year, month + 1, day)) }, date.year, date.monthValue - 1, date.dayOfMonth)
        val zone = ZoneId.systemDefault()
        parseDate(type, minimum)?.let { dialog.datePicker.minDate = it.atStartOfDay(zone).toInstant().toEpochMilli() }
        parseDate(type, maximum)?.let {
            val last = if (type == "month") it.withDayOfMonth(it.lengthOfMonth()) else if (type == "week") it.plusDays(6) else it
            dialog.datePicker.maxDate = last.atStartOfDay(zone).toInstant().toEpochMilli()
        }
        when (type) {
            "month" -> dialog.setTitle("Pick a day in the month")
            "week" -> dialog.setTitle("Pick a day in the week")
        }
        dialog.setButton(DialogInterface.BUTTON_NEUTRAL, "Clear") { _, _ -> picked = "" }
        dialog.showForPage({ done(picked) }) { showDatePicker(type, value, minimum, maximum, done) }
    }

    /** A time keeps the seconds that it had, which the picker doesn't show. */
    private fun showTimePicker(value: String, done: (String?) -> Unit) {
        val parts = value.split(":")
        val hour = parts.getOrNull(0)?.toIntOrNull()?.takeIf { it in 0..23 }
        val minute = parts.getOrNull(1)?.take(2)?.toIntOrNull()?.takeIf { it in 0..59 }
        val seconds = if (hour != null && minute != null && value.length > 5) value.substring(5) else ""
        val now = LocalTime.now()
        var picked: String? = null
        val dialog = TimePickerDialog(this, { _, h, m -> picked = String.format(java.util.Locale.ROOT, "%02d:%02d", h, m) + seconds },
            hour ?: now.hour, minute ?: now.minute, android.text.format.DateFormat.is24HourFormat(this))
        dialog.setButton(DialogInterface.BUTTON_NEUTRAL, "Clear") { _, _ -> picked = "" }
        dialog.showForPage({ done(picked) }) { showTimePicker(value, done) }
    }

    /** The prompts of pages for permissions, by tab, which the Hub can take back. */
    private val permissionPrompts = mutableMapOf<Tab, Dialog>()

    /** What a site asks to use, in the words of the prompts. */
    private fun permissionWords(permission: Int) = when (permission) {
        WebViewImplementation.PERMISSION_CAMERA -> "camera"
        WebViewImplementation.PERMISSION_MICROPHONE -> "microphone"
        WebViewImplementation.PERMISSION_NOTIFICATIONS -> "notifications"
        else -> "location"
    }

    /**
     * The Android permissions that a site's permission needs. The location and the microphone are asked for when a site
     * first uses them, as the engine says; the camera and notifications as soon as the user allows the site.
     */
    private fun androidPermissionsToAskFirst(permission: Int): Array<String> = when (permission) {
        WebViewImplementation.PERMISSION_CAMERA -> arrayOf(Manifest.permission.CAMERA)
        WebViewImplementation.PERMISSION_NOTIFICATIONS ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) arrayOf(Manifest.permission.POST_NOTIFICATIONS) else emptyArray()
        else -> emptyArray()
    }

    override fun onTabPermissionRequest(tab: Tab, answerId: Long, permission: Int, origin: String, systemDenied: Boolean) {
        val site = if (origin == "file") "This file" else Uri.parse(origin).host ?: origin
        val words = permissionWords(permission)
        var outcome = WebViewImplementation.PROMPT_DISMISSED
        val builder = menuDialog()
        if (systemDenied) {
            builder.setTitle("${words.replaceFirstChar { it.uppercase() }} is off for Ladybird")
                .setMessage("Android doesn't let Ladybird use your $words, so $site can't have it. You can allow it in Android's settings for Ladybird.")
                .setPositiveButton("Settings") { _, _ -> openAppSettings() }
                .setNegativeButton(android.R.string.ok, null)
        } else {
            val title = when (permission) {
                WebViewImplementation.PERMISSION_NOTIFICATIONS -> "Let $site send you notifications?"
                WebViewImplementation.PERMISSION_GEOLOCATION -> "Let $site know your location?"
                else -> "Let $site use your $words?"
            }
            builder.setTitle(title)
                .setPositiveButton("Allow") { _, _ -> outcome = WebViewImplementation.PROMPT_ALLOW_ALWAYS }
                .setNegativeButton("Block") { _, _ -> outcome = WebViewImplementation.PROMPT_BLOCK }
            // A notification comes when the site isn't open, so allowing it only for now would make no sense.
            if (permission != WebViewImplementation.PERMISSION_NOTIFICATIONS)
                builder.setNeutralButton("Only this time") { _, _ -> outcome = WebViewImplementation.PROMPT_ALLOW_ONCE }
        }
        lateinit var dialog: Dialog
        dialog = builder.create().showForPage({
            if (permissionPrompts[tab] === dialog)
                permissionPrompts.remove(tab)
            val allowed = outcome == WebViewImplementation.PROMPT_ALLOW_ALWAYS || outcome == WebViewImplementation.PROMPT_ALLOW_ONCE
            if (!allowed) {
                tab.view?.impl?.answerPermissionRequest(answerId, outcome)
                return@showForPage
            }
            // Allowing the site would get it nothing if Android doesn't let the app have the feature either.
            withAndroidPermission(androidPermissionsToAskFirst(permission)) { granted ->
                if (!granted)
                    Toast.makeText(applicationContext, "Ladybird isn't allowed to use your $words", Toast.LENGTH_LONG).show()
                tab.view?.impl?.answerPermissionRequest(answerId, if (granted) outcome else WebViewImplementation.PROMPT_DISMISSED)
            }
        }) { onTabPermissionRequest(tab, answerId, permission, origin, systemDenied) }
        dialog.holdAllowingButtons()
        permissionPrompts[tab] = dialog
    }

    private fun openAppSettings() {
        runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))) }
    }

    // --- The default browser ---

    /** WebView::DefaultBrowserStatus, from Android's role of the browser. */
    private fun defaultBrowserStatus(): Int {
        val roles = getSystemService(RoleManager::class.java)
        return when {
            roles == null || !roles.isRoleAvailable(RoleManager.ROLE_BROWSER) -> DEFAULT_BROWSER_UNAVAILABLE
            roles.isRoleHeld(RoleManager.ROLE_BROWSER) -> DEFAULT_BROWSER_DEFAULT
            else -> DEFAULT_BROWSER_NOT_DEFAULT
        }
    }

    private fun reportDefaultBrowserStatus() {
        if (nativeStarted)
            nativeDefaultBrowserStatusChanged(defaultBrowserStatus())
    }

    private fun askToBeDefaultBrowser() {
        menuDialog()
            .setTitle("Make Ladybird your default browser?")
            .setMessage("Links that you open in other apps will open in Ladybird.")
            .setPositiveButton("Set as default") { _, _ -> becomeDefaultBrowser { } }
            .setNegativeButton("Not now", null)
            .show()
    }

    /** The settings page asks to make Ladybird the default browser. */
    @Suppress("unused") // Called from native code.
    private fun onMakeDefaultBrowserRequest() {
        becomeDefaultBrowser { isDefault -> (current ?: this).nativeDefaultBrowserMakeDefaultFinished(!isDefault) }
    }

    private var defaultBrowserRequestedAt = 0L
    private val defaultBrowserCallbacks = mutableListOf<(Boolean) -> Unit>()

    /** Has Android ask the user to make Ladybird the default browser, and says whether it is then. */
    private fun becomeDefaultBrowser(then: (Boolean) -> Unit) {
        when (defaultBrowserStatus()) {
            DEFAULT_BROWSER_DEFAULT -> return then(true)
            DEFAULT_BROWSER_UNAVAILABLE -> return then(false)
        }
        // Requests made while Android asks share its answer.
        defaultBrowserCallbacks.add(then)
        if (defaultBrowserCallbacks.size > 1)
            return
        defaultBrowserRequestedAt = SystemClock.elapsedRealtime()
        defaultBrowserRequest.launch(getSystemService(RoleManager::class.java).createRequestRoleIntent(RoleManager.ROLE_BROWSER))
    }

    private val defaultBrowserRequest = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val isDefault = defaultBrowserStatus() == DEFAULT_BROWSER_DEFAULT
        // Android answers at once, without asking, once the user has turned the request down before. Its settings for
        // the default apps still let them choose.
        if (!isDefault && SystemClock.elapsedRealtime() - defaultBrowserRequestedAt < ANSWERED_WITHOUT_ASKING_MILLIS)
            runCatching { startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) }
        reportDefaultBrowserStatus()
        val callbacks = defaultBrowserCallbacks.toList()
        defaultBrowserCallbacks.clear()
        callbacks.forEach { it(isDefault) }
    }

    private val androidPermissionRequest = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        val then = pendingAndroidPermission ?: return@registerForActivityResult
        pendingAndroidPermission = null
        then(result.values.any { it })
        // A page that captures from the camera and the microphone at once has Android ask for each in turn.
        waitingAndroidPermissions.removeFirstOrNull()?.let { (permissions, next) -> withAndroidPermission(permissions, next) }
    }

    /** Asks Android for the permissions unless the app has one of them already, then answers whether it has one. */
    private fun withAndroidPermission(permissions: Array<String>, then: (Boolean) -> Unit) {
        if (permissions.isEmpty() || permissions.any { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) {
            then(true)
            return
        }
        if (pendingAndroidPermission != null) {
            waitingAndroidPermissions.addLast(permissions to then)
            return
        }
        pendingAndroidPermission = then
        androidPermissionRequest.launch(permissions)
    }

    override fun onTabCancelPermissionPrompt(tab: Tab) {
        val dialog = permissionPrompts.remove(tab) ?: return
        pageDialogs.remove(dialog)
        dialog.dismiss()
    }

    private val locationPermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        geolocation.onPermissionResult(result.values.any { it })
    }

    // --- Downloads ---

    override fun onTabDownload(tab: Tab, url: String, contentDisposition: String, mimeType: String) {
        downloadFromTab(tab, url, contentDisposition, mimeType, byUser = false)
        // A tab opened only to fetch the file (a target=_blank link to it) has nothing to show; close it.
        if (tab.hasNoPage && tab.openerId != null && tabs.any { it.id == tab.openerId })
            binding.root.post { closeTab(tab) }
    }

    /** Downloads a file of a page, [byUser] when the user chose to rather than the page. */
    private fun downloadFromTab(tab: Tab, url: String, contentDisposition: String, mimeType: String, byUser: Boolean) {
        val referrer = tab.url
        askBeforeDownload(tab, Downloads.fileNameFor(url, contentDisposition, mimeType), mimeType, byUser) {
            startDownload(tab, url, contentDisposition, mimeType, referrer)
        }
    }

    /**
     * Asks before a download goes into the Downloads folder: for each file after the first that the page in [tab]
     * downloads by itself, which could fill the folder or hide an app among the files, and for a file that can install
     * an app. Then [keep] or [refuse] it.
     */
    private fun askBeforeDownload(tab: Tab?, fileName: String, mimeType: String, byUser: Boolean, refuse: () -> Unit = {}, keep: () -> Unit) {
        val site = tab?.let { BrowserStore.hostOf(it.url) }
        if (tab != null && !byUser && !tab.allowsPageDownloads && tab.pageDownloadCount > 0) {
            if (tab.blocksPageDownloads) {
                Snackbar.make(binding.content, "Blocked a download of $site", Snackbar.LENGTH_LONG).show()
                refuse()
                return
            }
            var allowed = false
            val dialog = menuDialog()
                .setTitle("Let $site download several files?")
                .setMessage("It wants to download $fileName too.")
                .setPositiveButton("Allow") { _, _ -> allowed = true }
                .setNegativeButton("Block", null)
                .create()
            dialog.setOnDismissListener {
                if (allowed) {
                    tab.allowsPageDownloads = true
                    askBeforeDownload(tab, fileName, mimeType, byUser, refuse, keep)
                } else {
                    tab.blocksPageDownloads = true
                    refuse()
                }
            }
            dialog.show()
            dialog.holdAllowingButtons()
            return
        }
        if (tab != null && !byUser)
            tab.pageDownloadCount++
        if (Downloads.installsApp(fileName, mimeType)) {
            var accepted = false
            val dialog = menuDialog()
                .setTitle("Download $fileName?")
                .setMessage("This file can install an app on your phone. Only install apps from sources you trust.")
                .setPositiveButton("Download") { _, _ -> accepted = true }
                .setNegativeButton(android.R.string.cancel, null)
                .create()
            dialog.setOnDismissListener { if (accepted) keep() else refuse() }
            dialog.show()
            dialog.holdAllowingButtons()
            return
        }
        keep()
    }

    private fun startDownload(tab: Tab, url: String, contentDisposition: String, mimeType: String, referrer: String) {
        // FIXME: Have the Hub download links too, so that it sends the page's cookies.
        val cookies: String? = null
        val userAgent = WebViewImplementation.userAgent(!store.desktopSiteByDefault)
        try {
            val entry = downloads.start(downloadUrl(tab, url), contentDisposition, mimeType, cookies, userAgent, referrer, tab.isIncognito)
            Snackbar.make(binding.content, "Downloading ${entry.fileName}", Snackbar.LENGTH_LONG)
                .setAction(R.string.downloads) { showDownloads() }
                .show()
        } catch (e: Exception) {
            Snackbar.make(binding.content, "Couldn't download: ${e.message ?: url}", Snackbar.LENGTH_LONG).show()
        }
    }

    private fun openDownload(entry: Downloads.Entry) {
        if (!downloads.open(entry))
            Toast.makeText(this, "No app can open ${entry.fileName}", Toast.LENGTH_SHORT).show()
    }

    private fun showDownloads() {
        downloads.prune()
        showListScreen(getString(R.string.downloads), null, "No downloads yet.\nLong-press a link and choose “Download link”, or open a file.", {
            downloads.entries.map { entry ->
                val status = downloads.status(entry)
                val (subtitle, progress) = when (status?.state) {
                    Downloads.State.Done, null -> {
                        val size = if (status != null && status.totalBytes > 0) "${Downloads.formatBytes(status.totalBytes)} · " else ""
                        Pair("$size${hostOrData(entry.url)} · ${DateUtils.getRelativeTimeSpanString(entry.started)}", null)
                    }
                    Downloads.State.Failed -> Pair("Failed · ${hostOrData(entry.url)}", null)
                    Downloads.State.Paused -> Pair("Paused · ${Downloads.formatBytes(status.bytesSoFar)}", progressOf(status))
                    Downloads.State.Pending -> Pair("Waiting…", -1f)
                    Downloads.State.Running -> Pair(
                        if (status.totalBytes > 0) "${Downloads.formatBytes(status.bytesSoFar)} of ${Downloads.formatBytes(status.totalBytes)}"
                        else Downloads.formatBytes(status.bytesSoFar),
                        progressOf(status),
                    )
                }
                ListEntry(
                    title = entry.fileName,
                    url = entry.url,
                    subtitle = subtitle,
                    icon = if (entry.mimeType.startsWith("image/")) R.drawable.ic_image else R.drawable.ic_file,
                    progress = progress,
                    onOpen = { if (status?.state == Downloads.State.Done || status == null) openDownload(entry) },
                    removeConfirmation = "Delete ${entry.fileName}?",
                ) { downloads.delete(entry) }
            }
        }, null, liveRefresh = true)
    }

    private fun progressOf(status: Downloads.Status) = if (status.totalBytes > 0) status.bytesSoFar.toFloat() / status.totalBytes else -1f

    private fun hostOrData(url: String) = if (url.startsWith("data:")) "Saved from page" else BrowserStore.hostOf(url)

    // --- Tab switcher ---

    private fun switcherTabs() = tabs.filter { it.isIncognito == switcherShowsIncognito }

    /** What the tab switcher shows: a tab, or a group of tabs as one card. */
    private sealed class SwitcherItem {
        class TabItem(val tab: Tab) : SwitcherItem()
        class GroupItem(val group: TabGroup, val tabs: List<Tab>) : SwitcherItem()
    }

    /** The tabs of the open group, or the switcher's tabs with each group as one card where its first tab is. */
    private fun switcherItems(): List<SwitcherItem> {
        openGroup?.let { group -> return tabsIn(group).map { SwitcherItem.TabItem(it) } }
        val items = mutableListOf<SwitcherItem>()
        val shown = HashSet<Long>()
        for (tab in switcherTabs()) {
            val group = groupOf(tab)
            if (group == null)
                items.add(SwitcherItem.TabItem(tab))
            else if (shown.add(group.id))
                items.add(SwitcherItem.GroupItem(group, tabsIn(group)))
        }
        return items
    }

    private val switcherColumns get() = if (resources.configuration.screenWidthDp >= 600) 3 else 2

    private fun updateSwitcherColumns() {
        (binding.tabSwitcher.switcherGrid.layoutManager as? GridLayoutManager)?.spanCount = switcherColumns
    }

    private fun setupTabSwitcher() {
        val switcher = binding.tabSwitcher
        switcher.switcherGrid.layoutManager = GridLayoutManager(this, switcherColumns)
        switcher.switcherGrid.adapter = tabAdapter
        switcher.switcherNewTab.setOnClickListener {
            val group = openGroup
            hideTabSwitcher()
            val tab = createTab(null, activate = true, incognito = group?.isIncognito ?: switcherShowsIncognito)
            if (group != null && group in tabGroups) {
                moveTabToGroup(tab, group)
                updateTabCount()
            }
            if (!tab.isIncognito)
                binding.urlField.requestFocus()
        }
        switcher.switcherGroupBack.setOnClickListener { closeGroupView() }
        switcher.switcherGroupTitle.setOnClickListener { openGroup?.let { renameGroup(it) } }
        switcher.switcherSegmentNormal.setOnClickListener { setSwitcherMode(false) }
        switcher.switcherSegmentIncognito.setOnClickListener { setSwitcherMode(true) }
        switcher.switcherMenu.setOnClickListener { anchor ->
            val popup = androidx.appcompat.widget.PopupMenu(this, anchor)
            val group = openGroup
            if (group != null) {
                popup.menu.add(0, 4, 0, R.string.rename_group)
                popup.menu.add(0, 5, 1, R.string.ungroup)
                popup.menu.add(0, 6, 2, R.string.close_group)
            } else {
                popup.menu.add(0, 1, 0, if (switcherShowsIncognito) R.string.close_incognito_tabs else R.string.close_all_tabs)
                popup.menu.add(0, 3, 1, R.string.new_incognito_tab)
                popup.menu.add(0, 2, 2, R.string.settings)
            }
            popup.setOnMenuItemClickListener {
                when (it.itemId) {
                    1 -> closeAllTabs(switcherShowsIncognito)
                    2 -> showSettings()
                    3 -> {
                        hideTabSwitcher()
                        createTab(null, activate = true, incognito = true)
                    }
                    4 -> group?.let { renameGroup(it) }
                    5 -> group?.let { ungroup(it) }
                    6 -> group?.let { closeGroup(it) }
                }
                true
            }
            popup.show()
        }
        ItemTouchHelper(SwitcherTouchCallback()).attachToRecyclerView(switcher.switcherGrid)
    }

    /**
     * Touching and holding a card picks it up, as in Chrome. Dragging it moves it among the others; holding a tab over
     * the middle of another tab makes a group of the two, and over a group's card puts it in the group. Letting go
     * without moving shows the card's menu. Swiping a tab sideways closes it.
     */
    private inner class SwitcherTouchCallback : ItemTouchHelper.SimpleCallback(
        ItemTouchHelper.UP or ItemTouchHelper.DOWN or ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT,
        ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT,
    ) {
        private var dragged: RecyclerView.ViewHolder? = null
        private var mergeTarget: RecyclerView.ViewHolder? = null
        private var reordered = false
        private var farthest = 0f

        // A group closes from its card's button or its menu, which ask first, and not with a swipe.
        override fun getSwipeDirs(rv: RecyclerView, vh: RecyclerView.ViewHolder) =
            if (tabAdapter.tabAt(vh.bindingAdapterPosition) == null) 0 else super.getSwipeDirs(rv, vh)

        override fun onSwiped(vh: RecyclerView.ViewHolder, direction: Int) {
            tabAdapter.tabAt(vh.bindingAdapterPosition)?.let { closeTab(it, undoable = true) }
        }

        override fun onMove(rv: RecyclerView, vh: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder): Boolean {
            val from = vh.bindingAdapterPosition
            val to = target.bindingAdapterPosition
            if (from < 0 || to < 0)
                return false
            setMergeTarget(null)
            tabAdapter.move(from, to)
            reordered = true
            return true
        }

        override fun onSelectedChanged(vh: RecyclerView.ViewHolder?, actionState: Int) {
            super.onSelectedChanged(vh, actionState)
            if (actionState != ItemTouchHelper.ACTION_STATE_DRAG || vh == null)
                return
            dragged = vh
            reordered = false
            farthest = 0f
            vh.itemView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            vh.itemView.animate().scaleX(1.04f).scaleY(1.04f).setDuration(120).start()
        }

        override fun onChildDraw(c: Canvas, rv: RecyclerView, vh: RecyclerView.ViewHolder, dX: Float, dY: Float, actionState: Int, isCurrentlyActive: Boolean) {
            super.onChildDraw(c, rv, vh, dX, dY, actionState, isCurrentlyActive)
            if (actionState != ItemTouchHelper.ACTION_STATE_DRAG || vh !== dragged || !isCurrentlyActive)
                return
            farthest = maxOf(farthest, kotlin.math.hypot(dX, dY))
            setMergeTarget(findMergeTarget(rv, vh, dX, dY))
        }

        /** The card in the middle of which the dragged one's middle is, if dropping it there would group them. */
        private fun findMergeTarget(rv: RecyclerView, vh: RecyclerView.ViewHolder, dX: Float, dY: Float): RecyclerView.ViewHolder? {
            // Only a tab goes into a group, and only among all tabs: those of an open group are together already.
            if (openGroup != null || tabAdapter.tabAt(vh.bindingAdapterPosition) == null)
                return null
            val view = vh.itemView
            val x = view.left + dX + view.width / 2f
            val y = view.top + dY + view.height / 2f
            for (i in 0 until rv.childCount) {
                val child = rv.getChildAt(i)
                if (child === view)
                    continue
                val insetX = child.width / 4f
                val insetY = child.height / 4f
                if (x > child.x + insetX && x < child.x + child.width - insetX && y > child.y + insetY && y < child.y + child.height - insetY)
                    return rv.getChildViewHolder(child)
            }
            return null
        }

        /** Outlines the card that the dragged one would group with, which shows through the dragged one. */
        private val mergeOutline by lazy {
            android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dpf(12f)
                setStroke(dp(3), getColor(R.color.accent))
            }
        }

        private fun setMergeTarget(target: RecyclerView.ViewHolder?) {
            if (target === mergeTarget)
                return
            mergeTarget?.itemView?.let {
                it.overlay.remove(mergeOutline)
                it.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
            }
            mergeTarget = target
            dragged?.itemView?.animate()?.alpha(if (target != null) 0.6f else 1f)?.setDuration(120)?.start()
            target?.itemView?.let {
                mergeOutline.setBounds(0, 0, it.width, it.height)
                it.overlay.add(mergeOutline)
                it.animate().scaleX(0.94f).scaleY(0.94f).setDuration(120).start()
                it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            }
        }

        override fun clearView(rv: RecyclerView, vh: RecyclerView.ViewHolder) {
            super.clearView(rv, vh)
            vh.itemView.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(120).start()
            if (vh !== dragged)
                return
            dragged = null
            val target = mergeTarget?.bindingAdapterPosition?.let { tabAdapter.itemAt(it) }
            setMergeTarget(null)
            val tab = tabAdapter.tabAt(vh.bindingAdapterPosition)
            val item = tabAdapter.itemAt(vh.bindingAdapterPosition)
            val moved = reordered
            val stayed = farthest < dp(16)
            // The RecyclerView may be in the middle of a layout pass.
            rv.post {
                if (moved)
                    applySwitcherOrder()
                when {
                    tab != null && target is SwitcherItem.TabItem -> groupTabs(target.tab, tab)
                    tab != null && target is SwitcherItem.GroupItem -> moveTabToGroup(tab, target.group)
                    moved -> tabAdapter.refresh()
                    stayed && tab != null -> (rv.findViewHolderForAdapterPosition(tabAdapter.positionOf(tab)) as? TabCardAdapter.Holder)
                        ?.let { showTabGroupMenu(tab, it.title) }
                    stayed && item is SwitcherItem.GroupItem -> renameGroup(item.group)
                }
            }
        }
    }

    /** Puts the tabs in the order of the cards in the tab switcher, after the user moved some. */
    private fun applySwitcherOrder() {
        val shown = tabAdapter.shownTabs()
        val shownSet = shown.toHashSet()
        // The shown tabs take the places that they had among the others, in their new order.
        val ordered = shown.iterator()
        for (i in tabs.indices) {
            if (tabs[i] in shownSet && ordered.hasNext())
                tabs[i] = ordered.next()
        }
        keepGroupsTogether()
        saveTabs()
    }

    /** Makes a group of two tabs, as when one is dropped on the other: [moving] goes after [target]. */
    private fun groupTabs(target: Tab, moving: Tab) {
        if (target.isIncognito != moving.isIncognito)
            return
        val used = tabGroups.map { it.color }.toSet()
        val color = TabGroup.COLORS.indices.firstOrNull { it !in used } ?: (tabGroups.size % TabGroup.COLORS.size)
        val group = TabGroup(nextGroupId++, "", color, target.isIncognito)
        tabGroups.add(group)
        target.groupId = group.id
        moving.groupId = group.id
        tabs.remove(moving)
        tabs.add(tabs.indexOf(target) + 1, moving)
        afterGroupsChanged()
        Snackbar.make(binding.tabSwitcher.root, R.string.tab_group_created, Snackbar.LENGTH_LONG)
            .setAction(R.string.name_group) { if (group in tabGroups) renameGroup(group) }
            .show()
    }

    private fun setSwitcherMode(incognito: Boolean) {
        switcherShowsIncognito = incognito
        openGroup = null
        updateScreenshotPolicy()
        binding.tabSwitcher.switcherSegmentNormal.isSelected = !incognito
        binding.tabSwitcher.switcherSegmentIncognito.isSelected = incognito
        updateGroupView()
        tabAdapter.refresh()
        scrollSwitcherToActiveTab()
    }

    private fun scrollSwitcherToActiveTab() {
        val tab = activeTab ?: return
        binding.tabSwitcher.switcherGrid.scrollToPosition(tabAdapter.positionOf(tab).coerceAtLeast(0))
    }

    /** Shows the tabs of a group in the tab switcher. */
    private fun openGroupView(group: TabGroup) {
        openGroup = group
        updateGroupView()
        tabAdapter.refresh()
        scrollSwitcherToActiveTab()
    }

    private fun closeGroupView() {
        if (openGroup == null)
            return
        openGroup = null
        if (!::binding.isInitialized)
            return
        updateGroupView()
        tabAdapter.refresh()
        scrollSwitcherToActiveTab()
    }

    /** Puts the open group's name and color in the switcher's bar, or the normal and incognito tabs when none is. */
    private fun updateGroupView() {
        val switcher = binding.tabSwitcher
        val group = openGroup
        switcher.switcherGroupBack.isVisible = group != null
        switcher.switcherGroupTitle.isVisible = group != null
        switcher.switcherSegments.isVisible = group == null
        switcher.switcherNewTab.contentDescription = getString(if (group != null) R.string.new_tab_in_group else R.string.new_tab)
        if (group != null) {
            switcher.switcherGroupName.text = group.displayName(this, tabsIn(group).size)
            switcher.switcherGroupName.setTextColor(getColor(if (group.isIncognito) R.color.incognito_text else R.color.text_primary))
            switcher.switcherGroupColor.backgroundTintList = ColorStateList.valueOf(group.colorValue(this))
        }
    }

    private fun showTabSwitcher(incognito: Boolean = activeTab?.isIncognito == true) {
        stopEditingUrl()
        hideFindBar()
        activeTab?.captureThumbnail()
        updateTabCount()
        binding.tabSwitcher.root.isVisible = true
        updateScreenshotPolicy()
        setSwitcherMode(incognito)
        applyChromeColors()
    }

    private fun hideTabSwitcher() {
        binding.tabSwitcher.root.isVisible = false
        openGroup = null
        updateScreenshotPolicy()
        if (activeTab == null || tabs.isEmpty())
            createTab(null, activate = true)
        applyChromeColors()
        showWaitingPageDialogs()
    }

    private fun closeAllTabs(incognito: Boolean) {
        for (tab in tabs.filter { it.isIncognito == incognito }) {
            val index = tabs.indexOf(tab)
            waitingPageDialogs.remove(tab)
            tab.close()
            // Closing all incognito tabs is meant to leave nothing of them, so it can't be undone.
            if (!incognito)
                rememberClosedTab(tab, index, activeTab === tab)
            tabs.removeAt(index)
        }
        if (incognito) {
            forgetIncognito()
        }
        tabGroups.removeAll { it.isIncognito == incognito }
        if (activeTab?.let { it !in tabs } != false)
            activeTab = tabs.lastOrNull()
        tabAdapter.refresh()
        updateTabCount()
        saveTabs()
    }

    private inner class TabCardAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private var items = mutableListOf<SwitcherItem>()

        /** The tab at a position, or null for a group's card. */
        fun tabAt(position: Int) = (items.getOrNull(position) as? SwitcherItem.TabItem)?.tab

        fun itemAt(position: Int) = items.getOrNull(position)

        /** The tabs of the cards, in the order the cards are in. */
        fun shownTabs() = items.flatMap {
            when (it) {
                is SwitcherItem.TabItem -> listOf(it.tab)
                is SwitcherItem.GroupItem -> it.tabs
            }
        }

        /** Moves a card that the user drags, which only the switcher's order shows until the drag ends. */
        fun move(from: Int, to: Int) {
            items.add(to, items.removeAt(from))
            notifyItemMoved(from, to)
        }

        /** Where a tab is, or the group it's in. */
        fun positionOf(tab: Tab) = items.indexOfFirst {
            when (it) {
                is SwitcherItem.TabItem -> it.tab === tab
                is SwitcherItem.GroupItem -> tab in it.tabs
            }
        }

        @SuppressLint("NotifyDataSetChanged")
        fun refresh() {
            items = switcherItems().toMutableList()
            notifyDataSetChanged()
            binding.tabSwitcher.switcherEmpty.isVisible = items.isEmpty() && switcherShowsIncognito && openGroup == null
            if (openGroup != null)
                updateGroupView()
        }

        inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val favicon: ImageView = view.findViewById(R.id.card_favicon)
            val title: TextView = view.findViewById(R.id.card_title)
            val close: ImageButton = view.findViewById(R.id.card_close)
            val thumbnail: ImageView = view.findViewById(R.id.card_thumbnail)
        }

        inner class GroupHolder(view: View) : RecyclerView.ViewHolder(view) {
            val color: View = view.findViewById(R.id.group_color)
            val name: TextView = view.findViewById(R.id.group_name)
            val close: ImageButton = view.findViewById(R.id.group_close)
            val cells: List<ImageView> = listOf(R.id.group_cell_0, R.id.group_cell_1, R.id.group_cell_2, R.id.group_cell_3).map { view.findViewById(it) }
            val more: TextView = view.findViewById(R.id.group_more)
        }

        override fun getItemViewType(position: Int) = if (items[position] is SwitcherItem.GroupItem) VIEW_GROUP else VIEW_TAB

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            return if (viewType == VIEW_GROUP)
                GroupHolder(inflater.inflate(R.layout.item_tab_group_card, parent, false))
            else
                Holder(inflater.inflate(R.layout.item_tab_card, parent, false))
        }

        override fun getItemCount() = items.size

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val item = items[position]) {
                is SwitcherItem.TabItem -> bindTab(holder as Holder, item.tab)
                is SwitcherItem.GroupItem -> bindGroup(holder as GroupHolder, item.group, item.tabs)
            }
        }

        private fun bindTab(holder: Holder, tab: Tab) {
            val selected = tab === activeTab
            if (tab.isIncognito) {
                holder.itemView.setBackgroundResource(if (selected) R.drawable.bg_card_incognito_selected else R.drawable.bg_card_incognito)
                holder.title.setTextColor(getColor(R.color.incognito_text))
                holder.close.imageTintList = ColorStateList.valueOf(getColor(R.color.incognito_text_secondary))
            } else {
                holder.itemView.setBackgroundResource(if (selected) R.drawable.bg_card_selected else R.drawable.bg_card)
                holder.title.setTextColor(getColor(R.color.text_primary))
                holder.close.imageTintList = null
            }
            holder.title.text = tab.displayTitle
            holder.favicon.imageTintList = null
            when {
                tab.favicon != null -> holder.favicon.setImageBitmap(tab.favicon)
                tab.isIncognito -> {
                    holder.favicon.setImageResource(R.drawable.ic_incognito)
                    holder.favicon.imageTintList = ColorStateList.valueOf(getColor(R.color.incognito_text_secondary))
                }
                else -> holder.favicon.setImageResource(R.drawable.ic_public)
            }
            if (tab.isNewTabPage && tab.isIncognito) {
                holder.thumbnail.setImageResource(R.drawable.bg_brand_band)
                holder.thumbnail.scaleType = ImageView.ScaleType.FIT_XY
            } else {
                holder.thumbnail.scaleType = ImageView.ScaleType.MATRIX
                setTopCropImage(holder.thumbnail, if (tab.isNewTabPage) null else tab.thumbnail)
            }
            holder.itemView.setOnClickListener {
                activateTab(tab)
                hideTabSwitcher()
            }
            resetDragState(holder.itemView)
            // A touch and hold picks the card up (see SwitcherTouchCallback); a screen reader's shows the menu.
            holder.itemView.setOnLongClickListener {
                if (!isTouchExploring)
                    return@setOnLongClickListener false
                showTabGroupMenu(tab, holder.title)
                true
            }
            holder.close.setOnClickListener { closeTab(tab, undoable = true) }
        }

        private fun bindGroup(holder: GroupHolder, group: TabGroup, members: List<Tab>) {
            val selected = activeTab in members
            if (group.isIncognito) {
                holder.itemView.setBackgroundResource(if (selected) R.drawable.bg_card_incognito_selected else R.drawable.bg_card_incognito)
                holder.name.setTextColor(getColor(R.color.incognito_text))
                holder.close.imageTintList = ColorStateList.valueOf(getColor(R.color.incognito_text_secondary))
            } else {
                holder.itemView.setBackgroundResource(if (selected) R.drawable.bg_card_selected else R.drawable.bg_card)
                holder.name.setTextColor(getColor(R.color.text_primary))
                holder.close.imageTintList = null
            }
            val name = group.displayName(this@LadybirdActivity, members.size)
            holder.name.text = name
            holder.color.backgroundTintList = ColorStateList.valueOf(group.colorValue(this@LadybirdActivity))
            holder.itemView.contentDescription =
                getString(R.string.tab_group_description, name, resources.getQuantityString(R.plurals.open_tabs, members.size, members.size))
            // Four tabs fit; with more, the last cell says how many others there are.
            val overflow = members.size > holder.cells.size
            holder.cells.forEachIndexed { i, cell ->
                val tab = members.getOrNull(i)?.takeIf { !(overflow && i == holder.cells.size - 1) }
                // Empty cells keep their place, so the tabs stay in a grid.
                cell.visibility = if (tab != null || (i == holder.cells.size - 1 && overflow)) View.VISIBLE else View.INVISIBLE
                setTopCropImage(cell, tab?.takeIf { !it.isNewTabPage }?.thumbnail)
            }
            holder.more.isVisible = overflow
            holder.more.text = "+${members.size - (holder.cells.size - 1)}"
            holder.itemView.setOnClickListener { openGroupView(group) }
            resetDragState(holder.itemView)
            holder.itemView.setOnLongClickListener {
                if (!isTouchExploring)
                    return@setOnLongClickListener false
                renameGroup(group)
                true
            }
            holder.close.setOnClickListener { closeGroup(group) }
        }
    }

    /** A card that was dragged or dragged over is used again for another. */
    private fun resetDragState(view: View) {
        view.animate().cancel()
        view.overlay.clear()
        view.scaleX = 1f
        view.scaleY = 1f
        view.alpha = 1f
    }

    private val isTouchExploring get() =
        getSystemService(android.view.accessibility.AccessibilityManager::class.java)?.isTouchExplorationEnabled == true

    private fun setTopCropImage(view: ImageView, bitmap: Bitmap?) {
        view.setImageBitmap(bitmap)
        if (bitmap == null)
            return
        view.post {
            if (view.width == 0)
                return@post
            val scale = view.width.toFloat() / bitmap.width
            view.imageMatrix = Matrix().apply { setScale(scale, scale) }
        }
    }

    // --- Overflow menu ---

    private fun showMenu() {
        val tab = activeTab ?: return
        val content = layoutInflater.inflate(R.layout.view_menu, binding.root, false)
        val popup = PopupWindow(content, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, true)
        popup.elevation = dp(10).toFloat()
        popup.setBackgroundDrawable(getDrawable(R.drawable.bg_menu))
        menuPopup = popup

        fun iconButton(id: Int, enabled: Boolean, action: () -> Unit) {
            content.findViewById<ImageButton>(id).apply {
                isEnabled = enabled
                alpha = if (enabled) 1f else 0.38f
                setOnClickListener {
                    popup.dismiss()
                    action()
                }
            }
        }
        val hasPage = tab.view != null
        iconButton(R.id.menu_back, tab.canGoBack) { tab.view?.impl?.traverseHistory(-1) }
        iconButton(R.id.menu_forward, tab.canGoForward) { tab.view?.impl?.traverseHistory(1) }
        val bookmarkable = BrowserStore.isRecordable(tab.url)
        content.findViewById<ImageButton>(R.id.menu_bookmark).setImageResource(if (store.isBookmarked(tab.url)) R.drawable.ic_star else R.drawable.ic_star_border)
        iconButton(R.id.menu_bookmark, bookmarkable) {
            val added = store.toggleBookmark(tab.url, tab.title)
            Snackbar.make(binding.content, if (added) "Bookmarked" else "Bookmark removed", Snackbar.LENGTH_SHORT).show()
        }
        iconButton(R.id.menu_info, hasPage) { showPageInfo() }
        iconButton(R.id.menu_reload, hasPage) { tab.view?.impl?.reload() }

        val items = content.findViewById<LinearLayout>(R.id.menu_items)
        fun add(icon: Int, label: Int, action: () -> Unit): View {
            val row = menuRow(icon, getString(label)) {
                popup.dismiss()
                action()
            }
            items.addView(row)
            return row
        }
        fun divider() = items.addView(View(this).apply {
            setBackgroundColor(getColor(R.color.menu_divider))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply { setMargins(0, dp(4), 0, dp(4)) }
        })
        // An installed site's menu has what concerns its page, and a way to the browser.
        val isWebApp = tab.webApp != null
        // A custom tab's has the items of the app that opened it, and a way to keep the page in the browser.
        val customTab = tab.customTab
        if (customTab != null) {
            add(R.drawable.ic_open_in_new, R.string.open_in_browser) {
                tab.customTab = null
                showActiveTab()
                saveTabs()
            }
            for (item in customTab.menuItems) {
                items.addView(menuRow(0, item.title) {
                    popup.dismiss()
                    item.send(this, tab.pageUrl)
                })
            }
            divider()
        } else if (isWebApp) {
            add(R.drawable.ic_open_in_new, R.string.open_in_browser) {
                tab.webApp = null
                showActiveTab()
                saveTabs()
            }
            divider()
        } else {
            add(R.drawable.ic_add, R.string.new_tab) {
                createTab(null, activate = true)
                binding.urlField.requestFocus()
            }
            add(R.drawable.ic_incognito, R.string.new_incognito_tab) { createTab(null, activate = true, incognito = true) }
            divider()
            add(R.drawable.ic_history, R.string.history) { showHistory() }
            add(R.drawable.ic_download, R.string.downloads) { showDownloads() }
            add(R.drawable.ic_star_border, R.string.bookmarks) { showBookmarks() }
            divider()
        }
        if (hasPage) {
            add(R.drawable.ic_find_in_page, R.string.find_in_page) { showFindBar() }
            if (!tab.isReaderView)
                add(R.drawable.ic_list, R.string.reader_view) { openReaderView(tab) }
            if (tab.translation.translated)
                add(R.drawable.ic_public, R.string.show_original) { tab.view?.impl?.showOriginal() }
            else if (tab.translation.offered)
                add(R.drawable.ic_public, R.string.translate_page) { translatePage(tab) }
            if (customTab?.isShareable != false)
                add(R.drawable.ic_share, R.string.share) { shareUrl(tab.pageUrl, tab.title) }
            add(R.drawable.ic_content_copy, R.string.copy_link) { copyToClipboard(tab.pageUrl) }
            if (!tab.isIncognito && !isWebApp && customTab == null)
                add(R.drawable.ic_add_to_home_screen, R.string.add_to_home_screen) { addToHomeScreen(tab) }
            add(R.drawable.ic_print, R.string.print) { printPage(tab) }

            // Zoom: "−  100%  +" inline. Pinching the page changes the same zoom level.
            val zoomRow = menuRow(R.drawable.ic_zoom_in, getString(R.string.zoom)) {}
            zoomRow.isClickable = false
            val trailing = zoomRow.findViewById<LinearLayout>(R.id.menu_item_trailing)
            val percent = TextView(this).apply {
                setTextAppearance(R.style.TextAppearance_Ladybird_Emphasis)
                gravity = Gravity.CENTER
                minWidth = dp(48)
            }
            fun refreshPercent(level: Float) {
                percent.text = "${(level * 100).toInt()}%"
            }
            refreshPercent(tab.zoomLevel)
            fun zoomButton(icon: Int, direction: Int) = ImageButton(this).apply {
                setImageResource(icon)
                setBackgroundResource(android.R.drawable.list_selector_background)
                layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
                setOnClickListener {
                    val v = tab.view ?: return@setOnClickListener
                    tab.zoomLevel = v.zoom(direction)
                    refreshPercent(tab.zoomLevel)
                }
            }
            trailing.addView(zoomButton(R.drawable.ic_remove, -1))
            trailing.addView(percent)
            trailing.addView(zoomButton(R.drawable.ic_add, 1))
            items.addView(zoomRow)
        }
        if (isWebApp || customTab != null) {
            showMenuPopup(popup, content)
            return
        }
        val desktopRow = add(R.drawable.ic_desktop, R.string.desktop_site) {
            store.desktopSiteByDefault = !store.desktopSiteByDefault
            WebViewImplementation.setMobileUserAgent(!store.desktopSiteByDefault)
            for (t in tabs)
                t.view?.desktopLayout = store.desktopSiteByDefault
            tab.view?.impl?.reload()
        }
        desktopRow.findViewById<LinearLayout>(R.id.menu_item_trailing).addView(CheckBox(this).apply {
            isChecked = store.desktopSiteByDefault
            isClickable = false
        })
        add(R.drawable.ic_settings, R.string.settings) { showSettings() }

        showMenuPopup(popup, content)
    }

    /**
     * Shows the menu over its button. On a short screen, or with a large font or display size, the menu is taller than
     * the room below the button: it's then given that room's height, and its items scroll under the icon row.
     */
    private fun showMenuPopup(popup: PopupWindow, content: View) {
        val anchor = binding.menuButton
        val frame = android.graphics.Rect()
        anchor.getWindowVisibleDisplayFrame(frame)
        val location = IntArray(2)
        anchor.getLocationOnScreen(location)
        val top = location[1] + dp(4)
        val room = frame.bottom - top - dp(8)
        content.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        if (content.measuredHeight > room)
            popup.height = room
        popup.showAsDropDown(anchor, 0, -anchor.height + dp(4), Gravity.END)
    }

    private fun menuRow(icon: Int, label: String, action: () -> Unit): View {
        val row = layoutInflater.inflate(R.layout.item_menu, null, false)
        row.findViewById<ImageView>(R.id.menu_item_icon).apply {
            setImageResource(icon)
            imageTintList = ColorStateList.valueOf(getColor(R.color.menu_icon))
        }
        row.findViewById<TextView>(R.id.menu_item_text).text = label
        row.setOnClickListener { action() }
        row.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48))
        return row
    }

    // --- Menu actions ---

    /** What the page's site is allowed, and how it's connected to: from the icon by the address, and the menu. */
    private fun showPageInfo() {
        val tab = activeTab ?: return
        if (tab.url == Tab.NEW_TAB_URL)
            return
        val secure = tab.url.startsWith("https://")
        val host = BrowserStore.hostOf(tab.url)
        val origin = originOf(tab.url)
        val (rows, refresh) = SettingsPage.rows(this) {
            val settings = engineSettings
            if (origin != null && settings.contentBlockingEnabled) {
                toggle(R.drawable.ic_shield, "Block ads and trackers", "On this site", host !in settings.allowedSites) { block ->
                    val allowed = engineSettings.allowedSites
                    settings.setAllowedSites(if (block) allowed - host else allowed + host)
                    tab.view?.impl?.reload()
                }
            }
            if (origin != null) {
                val decisions = sitePermissionDecisions().filter { it.origin == origin }.associateBy { it.permission }
                for (permission in permissionNames) {
                    val decision = decisions[permission] ?: continue
                    link(permissionIcon(permission), permissionLabel(permission), decisionLabel(decision.decision)) {
                        chooseSitePermission(origin, permission, decision.decision)
                    }
                }
            }
        }
        settingsRefreshers.add(refresh)
        menuDialog()
            .setIcon(if (secure) R.drawable.ic_lock else R.drawable.ic_info)
            .setTitle(host)
            .setMessage(
                if (secure) "The connection is secure. What you send this site, such as passwords or card numbers, stays private."
                else "The connection isn't secure. Don't enter passwords or card numbers on this site."
            )
            .setView(rows)
            .setPositiveButton(android.R.string.ok, null)
            .setOnDismissListener { settingsRefreshers.remove(refresh) }
            .show()
    }

    private fun shareUrl(url: String, title: String?) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, url)
            if (!title.isNullOrBlank())
                putExtra(Intent.EXTRA_SUBJECT, title)
        }
        startActivity(Intent.createChooser(intent, null))
    }

    private enum class ImageAction { Copy, Share }

    /** What to do with the image that the page was asked for, which comes to onCopiedImage. */
    private var pendingImageAction: ImageAction? = null

    /** Asks the tab's page for the image of its last image context menu, which only reads its pixels then. */
    private fun requestContextMenuImage(tab: Tab, action: ImageAction) {
        val view = tab.view ?: return
        pendingImageAction = action
        view.impl.requestContextMenuImage()
    }

    private fun copyImage(tab: Tab) = requestContextMenuImage(tab, ImageAction.Copy)

    private fun shareImage(tab: Tab) = requestContextMenuImage(tab, ImageAction.Share)

    /** The PNG of an image that the browser copied. It's only taken when the user asked for an image. */
    private fun onCopiedImage(png: ByteArray) {
        val action = pendingImageAction ?: return
        pendingImageAction = null
        val uri = sharedImageUri(png)
        if (uri == null) {
            Toast.makeText(this, "Couldn't get the image", Toast.LENGTH_SHORT).show()
            return
        }
        when (action) {
            ImageAction.Copy -> {
                getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newUri(contentResolver, "Image", uri))
                Toast.makeText(this, "Image copied", Toast.LENGTH_SHORT).show()
            }
            ImageAction.Share -> shareImageUri(uri)
        }
    }

    /**
     * Writes the image where the FileProvider serves it from, and returns its address for other apps. Only the latest
     * image is kept: the one before can't still be needed.
     */
    private fun sharedImageUri(png: ByteArray): Uri? {
        val directory = File(cacheDir, "shared-images")
        directory.listFiles()?.forEach { it.delete() }
        if (!directory.isDirectory && !directory.mkdirs())
            return null
        val file = File(directory, "image-${System.currentTimeMillis()}.png")
        return try {
            file.writeBytes(png)
            FileProvider.getUriForFile(this, "$packageName.files", file)
        } catch (e: IOException) {
            null
        }
    }

    private fun shareImageUri(uri: Uri) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "image/png"
            putExtra(Intent.EXTRA_STREAM, uri)
            // The chooser and the app the user picks may read the image, and nothing else of the app's.
            clipData = ClipData.newRawUri(null, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, null))
    }

    private fun copyToClipboard(text: String) {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("URL", text))
        Toast.makeText(this, "Link copied", Toast.LENGTH_SHORT).show()
    }

    // --- Settings ---

    /** What shows a change on the settings on screen: their pages, and the page info. */
    private val settingsRefreshers = mutableListOf<() -> Unit>()

    private fun refreshSettingsPages() = settingsRefreshers.toList().forEach { it() }

    /** Shows a page of settings over what's on screen. [reopen] shows it again when the colors or text sizes change. */
    private fun openSettingsPage(title: String, emptyText: String? = null, reopen: () -> Unit, build: SettingsPage.Builder.() -> Unit) {
        val page = SettingsPage(this, isNight, title, emptyText, build)
        val refresh = { page.refresh() }
        settingsRefreshers.add(refresh)
        page.dialog.show()
        keepScreenOpen(page.dialog, reopen) {
            settingsRefreshers.remove(refresh)
            refreshSettingsPages()
        }
    }

    /** Whether the settings show the advanced ones, which they fold away each time they open. */
    private var showsAdvancedSettings = false
    private var versionTaps = 0

    private fun showSettings(advanced: Boolean = false) {
        showsAdvancedSettings = advanced
        versionTaps = 0
        openSettingsPage(getString(R.string.settings), reopen = { showSettings(showsAdvancedSettings) }) {
            val settings = engineSettings

            header("General")
            link(R.drawable.ic_search, "Search engine", store.searchEngine) { chooseSearchEngine() }
            link(R.drawable.ic_contrast, "Theme", themeName(store.theme)) { chooseTheme() }
            link(R.drawable.ic_play_circle, "Autoplay", autoplayName(settings.autoplayPolicy)) { chooseAutoplay() }
            toggle(R.drawable.ic_incognito, "Open links from other apps in incognito", checked = store.openExternalLinksInIncognito) {
                store.openExternalLinksInIncognito = it
            }
            toggle(R.drawable.ic_close, "Close tabs on exit", "Start without the tabs of the last time", store.closeTabsOnExit) {
                store.closeTabsOnExit = it
                saveTabs()
            }

            header("Privacy and security")
            toggle(R.drawable.ic_shield, "Block ads and trackers", null, settings.contentBlockingEnabled) {
                settings.setContentBlockingEnabled(it)
            }
            link(R.drawable.ic_list, "Filter lists", "${enabledFilterListCount(settings)} on · updated daily") { showFilterLists() }
            toggle(R.drawable.ic_lock, "Use secure connections first", "Use HTTPS, and ask before going on without it", store.httpsFirst) {
                store.httpsFirst = it
                nativeSetUpgradesToHttps(it)
            }
            toggle(R.drawable.ic_privacy, "Global Privacy Control", "Tell websites not to sell or share your data", settings.globalPrivacyControl) {
                settings.setGlobalPrivacyControl(it)
            }
            val dns = settings.dnsServer
            link(R.drawable.ic_dns, "DNS server", dns?.let { dnsServerName(it) } ?: "System DNS") { chooseDnsServer() }
            if (dns != null) {
                toggle(null, "Check DNSSEC signatures", checked = dns.dnssec) {
                    settings.setDnsServer(dns.copy(dnssec = it))
                }
            }
            val permittedSites = sitePermissionDecisions().map { it.origin }.distinct().size
            link(R.drawable.ic_public, "Site permissions", if (permittedSites == 0) "Camera, microphone, location, notifications" else resources.getQuantityString(R.plurals.sites, permittedSites, permittedSites)) {
                showSitePermissions()
            }
            link(R.drawable.ic_delete, "Clear browsing data", "History, cookies and site data, cached files") { showClearBrowsingData() }

            header("Advanced")
            if (!showsAdvancedSettings) {
                link(R.drawable.ic_keyboard_arrow_down, "Show advanced settings", "Sandbox, home network, certificates, new code, tabs") {
                    showsAdvancedSettings = true
                    refreshSettingsPages()
                }
            } else {
                val sandboxSummary = when {
                    store.sandbox != engineIsSandboxed -> "${if (store.sandbox) "On" else "Off"} once Ladybird is closed and opened again"
                    store.sandbox -> "Keep pages from your data on this phone"
                    else -> "Off: a page that breaks the engine can read your data"
                }
                toggle(R.drawable.ic_shield, "Sandbox", sandboxSummary, store.sandbox) { setSandbox(it) }
                toggle(R.drawable.ic_home, "Protect your home network", "Keep websites from devices on your network", store.guardLocalNetwork) {
                    store.guardLocalNetwork = it
                }
                toggle(R.drawable.ic_check_circle, "Require public certificates", "Refuse certificates missing from public logs", store.certificateTransparency) {
                    store.certificateTransparency = it
                }
                toggle(R.drawable.ic_code, "Block new code in pages", "Makes JavaScript and WebAssembly slower", store.forbidNewCode) { store.forbidNewCode = it }
                if (nativeSupportsMemoryTagging()) {
                    toggle(R.drawable.ic_memory, "Memory tagging (experimental)", "Closes pages that misuse memory", store.memoryTagging) {
                        store.memoryTagging = it
                    }
                }
                note("Changes to these take effect when the app is closed and opened again.")
                link(R.drawable.ic_tab, "Unload tabs you haven't looked at", "${unloadTabsName(settings.unloadTabsAfterMinutes)}. A tab reloads when you return to it.") {
                    chooseSetting("Unload tabs you haven't looked at", arrayOf("Never", "After 30 minutes", "After 1 hour", "After 2 hours", "After 4 hours", "After 8 hours"),
                        listOf(0, 30, 60, 120, 240, 480), settings.unloadTabsAfterMinutes) { settings.setUnloadTabsAfterMinutes(it) }
                }
            }

            if (store.developerTools) {
                header("Developer tools")
                val processes = mapOf("perTab" to "Never", "perOrigin" to "Same subdomain", "perSite" to "Same site")
                link(R.drawable.ic_memory, "Let tabs share a process", "${processes[settings.tabProcesses] ?: settings.tabProcesses}. Shared processes use less memory, but crash together.") {
                    chooseSetting("Let tabs share a process", processes.values.toTypedArray(), processes.keys.toList(), settings.tabProcesses) { settings.setTabProcesses(it) }
                }
                link(R.drawable.ic_speed, "Rendering", if (store.cpuPainting) "CPU" else "GPU (Vulkan)") { chooseRenderer() }
                toggle(R.drawable.ic_code, "WebGL", "Lets pages draw with the GPU. Takes effect when the app is opened again.", store.webgl) {
                    store.webgl = it
                }
                toggle(R.drawable.ic_speed, "Show frame rate", checked = store.showFrameRate) {
                    store.showFrameRate = it
                    updateFrameRateOverlay()
                }
                link(R.drawable.ic_close, "Hide developer tools") {
                    store.developerTools = false
                    refreshSettingsPages()
                }
            }

            header("About")
            link(R.drawable.ic_info, "About Ladybird", "Who makes it, and the licenses") { showAbout() }
            link(null, "Version", "${BuildConfig.VERSION_NAME} (alpha)") { countVersionTap() }
        }
    }

    /** Tapping the version five times shows the developer tools, as on Android itself. */
    private var versionToast: Toast? = null

    private fun countVersionTap() {
        fun say(text: String) {
            // Each message replaces the last, rather than waiting for it to go.
            versionToast?.cancel()
            versionToast = Toast.makeText(this, text, Toast.LENGTH_SHORT).also { it.show() }
        }
        if (store.developerTools) {
            say("The developer tools are on")
            return
        }
        versionTaps++
        when {
            versionTaps >= 5 -> {
                store.developerTools = true
                say("The developer tools are on")
                refreshSettingsPages()
            }
            versionTaps >= 2 -> say("${5 - versionTaps} more taps for the developer tools")
        }
    }

    private fun themeName(theme: Int) = when (theme) {
        WebViewImplementation.COLOR_SCHEME_DARK -> "Dark"
        WebViewImplementation.COLOR_SCHEME_LIGHT -> "Light"
        else -> "System default"
    }

    /** Asks which of [labels] a setting should be, and gives [onPick] the matching one of [values]. */
    private fun <T> chooseSetting(title: String, labels: Array<String>, values: List<T>, current: T, onPick: (T) -> Unit) {
        menuDialog()
            .setTitle(title)
            .setSingleChoiceItems(labels, values.indexOf(current)) { dialog, which ->
                dialog.dismiss()
                onPick(values[which])
                refreshSettingsPages()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .showAsScreen { chooseSetting(title, labels, values, current, onPick) }
    }

    private fun chooseAutoplay() {
        val settings = engineSettings
        chooseSetting("Autoplay", arrayOf("Allow audio and video", "Allow only muted video", "Block audio and video"),
            listOf("allow-audio-and-video", "block-audio", "block-audio-and-video"), settings.autoplayPolicy) { settings.setAutoplayPolicy(it) }
    }

    /** A dialog that looks like the menu: its surface, hairline border and corners. */
    private fun menuDialog(): MaterialAlertDialogBuilder {
        val shape = ShapeAppearanceModel.builder().setAllCorners(CornerFamily.ROUNDED, dpf(12f)).build()
        val background = MaterialShapeDrawable(shape).apply {
            fillColor = ColorStateList.valueOf(getColor(R.color.menu_bg))
            setStroke(dpf(1f), getColor(R.color.border))
        }
        return MaterialAlertDialogBuilder(this).setBackground(background)
    }

    private fun enabledFilterListCount(settings: EngineSettings) =
        settings.builtInLists.count { it.value } + settings.subscriptions.count { it.enabled }

    private fun dnsServerName(dns: EngineSettings.DnsServer) = DNS_PRESETS.firstOrNull { it.second == dns.copy(dnssec = false) }?.first
        ?: "${dns.server}${if (dns.overTls) " (encrypted)" else ""}"

    private fun unloadTabsName(minutes: Int) = when {
        minutes <= 0 -> "Keep background tabs loaded"
        minutes < 60 -> "Unload background tabs after $minutes minutes"
        minutes == 60 -> "Unload background tabs after 1 hour"
        minutes % 60 == 0 -> "Unload background tabs after ${minutes / 60} hours"
        else -> "Unload background tabs after $minutes minutes"
    }

    private fun autoplayName(policy: String) = when (policy) {
        "allow-audio-and-video" -> "Allowed"
        "block-audio-and-video" -> "Blocked"
        else -> "Muted only"
    }

    // --- Filter lists ---

    private fun showFilterLists() {
        openSettingsPage("Filter lists", reopen = { showFilterLists() }) {
            val settings = engineSettings
            header("Lists")
            for ((identifier, name, isLanguage) in EngineSettings.BUILT_IN_LISTS) {
                toggle(null, if (isLanguage) "Websites in $name" else name, checked = settings.builtInLists[identifier] == true) { on ->
                    settings.setBuiltInList(identifier, on)
                    if (on)
                        settings.downloadFilterLists()
                }
            }
            note("Downloaded when you turn them on, and updated daily.")

            header("Your own lists")
            for (subscription in settings.subscriptions) {
                link(R.drawable.ic_list, subscription.url, if (subscription.enabled) "On" else "Off") { changeSubscription(subscription) }
            }
            link(R.drawable.ic_add, "Subscribe to a list…") { subscribeToFilterList() }

            header("Your own rules")
            val rules = settings.customFilters.lines().count { it.isNotBlank() }
            link(R.drawable.ic_code, "Your own filter rules", if (rules == 0) "None" else "$rules rules") { editCustomFilters() }

            header("Sites where nothing is blocked")
            val allowed = settings.allowedSites
            if (allowed.isEmpty())
                note("None. To stop blocking on a site, tap the icon by its address.")
            for (site in allowed) {
                link(R.drawable.ic_public, site, "Tap to block on it again") {
                    settings.setAllowedSites(engineSettings.allowedSites - site)
                    refreshSettingsPages()
                }
            }
        }
    }

    private fun subscribeToFilterList() {
        val settings = engineSettings
        promptForText("Subscribe to a filter list", "Address of the list (https://…)", "") { url ->
            val trimmed = url.trim()
            val subscriptions = settings.subscriptions
            if (!trimmed.startsWith("https://") && !trimmed.startsWith("http://")) {
                Toast.makeText(this, "The address must start with https://", Toast.LENGTH_LONG).show()
            } else if (subscriptions.none { it.url == trimmed }) {
                val identifier = "android-" + Integer.toHexString(trimmed.hashCode()).trimStart('-')
                settings.setSubscriptions(subscriptions + EngineSettings.Subscription(identifier, trimmed, true))
                settings.downloadFilterLists()
            }
            refreshSettingsPages()
        }
    }

    private fun changeSubscription(subscription: EngineSettings.Subscription) {
        val settings = engineSettings
        menuDialog()
            .setTitle(subscription.url)
            .setItems(arrayOf(if (subscription.enabled) "Turn off" else "Turn on", "Remove")) { _, action ->
                val subscriptions = settings.subscriptions
                settings.setSubscriptions(
                    if (action == 0) subscriptions.map { if (it.identifier == subscription.identifier) it.copy(enabled = !it.enabled) else it }
                    else subscriptions.filter { it.identifier != subscription.identifier }
                )
                if (action == 0 && !subscription.enabled)
                    settings.downloadFilterLists()
                refreshSettingsPages()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .showAsScreen { changeSubscription(subscription) }
    }

    private fun editCustomFilters() {
        val settings = engineSettings
        val field = EditText(this).apply {
            setText(settings.customFilters)
            hint = "One rule per line, as in Adblock Plus lists,\nsuch as ||ads.example.com^ or example.com##.banner"
            minLines = 6
            gravity = Gravity.TOP or Gravity.START
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 13f
        }
        val container = FrameLayout(this).apply {
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(field)
        }
        menuDialog()
            .setTitle("Your own filter rules")
            .setView(container)
            .setPositiveButton("Save") { _, _ ->
                settings.setCustomFilters(field.text.toString().trimEnd())
                refreshSettingsPages()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun chooseDnsServer() {
        val settings = engineSettings
        val current = settings.dnsServer
        val labels = (listOf("System DNS") + DNS_PRESETS.map { it.first } + listOf("Custom server…")).toTypedArray()
        val selected = when {
            current == null -> 0
            else -> DNS_PRESETS.indexOfFirst { it.second == current.copy(dnssec = false) }.let { if (it >= 0) it + 1 else labels.size - 1 }
        }
        menuDialog()
            .setTitle("DNS server")
            .setSingleChoiceItems(labels, selected) { dialog, which ->
                dialog.dismiss()
                when (which) {
                    0 -> settings.setDnsServer(null)
                    labels.size - 1 -> {
                        promptForText("Custom DNS server", "Address, such as 1.1.1.1 or 1.1.1.1:853", current?.let { "${it.server}:${it.port}" } ?: "") { text ->
                            val server = text.trim().substringBeforeLast(':').ifEmpty { text.trim() }
                            val port = text.trim().substringAfterLast(':', "").toIntOrNull()
                            if (server.isNotEmpty()) {
                                val overTls = port == null || port == 853
                                settings.setDnsServer(EngineSettings.DnsServer(server, port ?: 853, overTls, current?.dnssec ?: false))
                            }
                            refreshSettingsPages()
                        }
                        return@setSingleChoiceItems
                    }
                    else -> settings.setDnsServer(DNS_PRESETS[which - 1].second.copy(dnssec = current?.dnssec ?: false))
                }
                refreshSettingsPages()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .showAsScreen { chooseDnsServer() }
    }

    // --- Site permissions ---

    private data class SitePermission(val origin: String, val permission: String, val decision: String)

    /** The decisions the user made for sites, as the Hub keeps them. */
    private fun sitePermissionDecisions(): List<SitePermission> = runCatching {
        val array = JSONArray(nativeSitePermissionDecisions())
        (0 until array.length()).map { index ->
            val entry = array.getJSONObject(index)
            SitePermission(entry.getString("origin"), entry.getString("permission"), entry.getString("decision"))
        }
    }.getOrDefault(emptyList())

    private val permissionNames = listOf("camera", "microphone", "geolocation", "notifications")

    private fun permissionLabel(permission: String) = when (permission) {
        "camera" -> "Camera"
        "microphone" -> "Microphone"
        "geolocation" -> "Location"
        "notifications" -> "Notifications"
        else -> permission
    }

    private fun permissionIcon(permission: String) = when (permission) {
        "camera" -> R.drawable.ic_camera
        "microphone" -> R.drawable.ic_mic
        "geolocation" -> R.drawable.ic_location
        "notifications" -> R.drawable.ic_notifications
        else -> R.drawable.ic_public
    }

    private fun decisionLabel(decision: String) = when (decision) {
        "allow" -> "Allowed"
        "allow-once" -> "Allowed this time"
        "block" -> "Blocked"
        else -> "Ask every time"
    }

    /** A site's origin as the user knows it: without the scheme, unless that's all it has. */
    private fun siteName(origin: String) = origin.substringAfter("://").ifEmpty { origin }

    /** The origin of a web page's address, written the way the engine writes origins. */
    private fun originOf(url: String): String? {
        val uri = Uri.parse(url)
        val scheme = uri.scheme?.lowercase()?.takeIf { it == "http" || it == "https" } ?: return null
        val host = uri.host?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        val port = uri.port.takeIf { it != -1 && it != (if (scheme == "https") 443 else 80) }
        return "$scheme://$host${port?.let { ":$it" } ?: ""}"
    }

    private fun showSitePermissions() {
        openSettingsPage("Site permissions", "Sites that you allow or block the camera, microphone, location or notifications for show here.", { showSitePermissions() }) {
            val bySite = sitePermissionDecisions().groupBy { it.origin }.toSortedMap(compareBy { siteName(it) })
            for ((origin, decisions) in bySite) {
                header(siteName(origin))
                for (decision in decisions.sortedBy { permissionNames.indexOf(it.permission) })
                    link(permissionIcon(decision.permission), permissionLabel(decision.permission), decisionLabel(decision.decision)) {
                        chooseSitePermission(origin, decision.permission, decision.decision)
                    }
            }
        }
    }

    private fun chooseSitePermission(origin: String, permission: String, current: String) {
        chooseSetting("${permissionLabel(permission)} on ${siteName(origin)}", arrayOf("Allow", "Block", "Ask every time"), listOf("allow", "block", ""), current) {
            nativeSetSitePermissionDecision(origin, permission, it)
        }
    }

    // --- Full screen and picture-in-picture ---

    /** The tab whose page fills the screen, such as with a video. */
    private var fullscreenTab: Tab? = null

    override fun onTabFullscreenWindow(tab: Tab, enter: Boolean) {
        if (!enter) {
            if (tab === fullscreenTab)
                exitFullscreen(byUser = false)
            return
        }
        // Only the tab on screen goes full screen. A request of another came after the user moved on.
        if (tab !== activeTab || binding.tabSwitcher.root.isVisible) {
            tab.view?.impl?.takeIf { it.isInitialized }?.denyFullscreenWindow()
            return
        }
        if (fullscreenTab !== tab) {
            hideFindBar()
            if (isEditingUrl)
                stopEditingUrl()
            fullscreenTab = tab
            applyFullscreenChrome(true)
            // Without the toolbar, a page could draw one of its own with any address; say whose page fills the screen. A
            // toast, which Android draws over everything, as a snackbar doesn't show over the page in full screen.
            Toast.makeText(this, "${BrowserStore.hostOf(tab.url)} is full screen. Go back to leave.", Toast.LENGTH_LONG).show()
        }
        // The page lays itself out for the screen once the window has its new size.
        binding.root.post { tab.view?.impl?.takeIf { it.isInitialized && tab === fullscreenTab }?.setIsFullscreen(true) }
    }

    /** Puts the toolbar and Android's bars back. [byUser]: the user left, rather than the page. */
    private fun exitFullscreen(byUser: Boolean) {
        val tab = fullscreenTab ?: return
        fullscreenTab = null
        tab.view?.impl?.takeIf { it.isInitialized }?.let {
            if (byUser)
                it.exitFullscreen()
            it.setIsFullscreen(false)
        }
        applyFullscreenChrome(false)
    }

    private fun applyFullscreenChrome(fullscreen: Boolean) {
        binding.toolbarContainer.isVisible = !fullscreen
        WindowCompat.getInsetsController(window, window.decorView).apply {
            if (fullscreen) {
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                hide(WindowInsetsCompat.Type.systemBars())
            } else {
                show(WindowInsetsCompat.Type.systemBars())
            }
        }
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = if (fullscreen) WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
        }
        if (fullscreen)
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        ViewCompat.requestApplyInsets(binding.root)
        updatePictureInPictureParams()
    }

    /** A page in full screen that plays, such as a video, goes on in a small window when the user leaves the app. */
    private fun canEnterPictureInPicture() =
        fullscreenTab != null && MediaPlayback.shared?.state?.playing == true && packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)

    private fun pictureInPictureParams(): PictureInPictureParams {
        val builder = PictureInPictureParams.Builder()
        // The shape of most videos: the page is laid out again at the window's size, so the video fills it. The Hub
        // doesn't say how large the video itself is.
        builder.setAspectRatio(Rational(16, 9))
        val state = MediaPlayback.shared?.state
        if (state != null) {
            val action = if (state.playing) MediaPlayback.PAUSE else MediaPlayback.PLAY
            val icon = if (state.playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
            val title = if (state.playing) "Pause" else "Play"
            builder.setActions(listOf(RemoteAction(Icon.createWithResource(this, icon), title, title, MediaPlaybackService.actionIntent(this, action))))
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setAutoEnterEnabled(canEnterPictureInPicture())
            builder.setSeamlessResizeEnabled(true)
        }
        return builder.build()
    }

    private fun updatePictureInPictureParams() {
        if (packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE))
            runCatching { setPictureInPictureParams(pictureInPictureParams()) }
    }

    // --- Reader view ---

    /** Opens the page's article in a tab of its own, which Back closes. */
    private fun openReaderView(tab: Tab) {
        tab.requestPageContent { content ->
            if (content == null || content.html.isEmpty() || !BrowserStore.isRecordable(content.url)) {
                Snackbar.make(binding.content, "This page can't be shown in reader view", Snackbar.LENGTH_LONG).show()
                return@requestPageContent
            }
            if (isDestroyed)
                return@requestPageContent
            val reader = createTab(null, activate = true, opener = tab)
            reader.title = content.title
            reader.loadReaderView(this, Reader.page(this, content), content.url)
            showActiveTab()
        }
    }

    // --- Home screen shortcuts ---

    /**
     * Puts the page on the home screen. A site with a web app manifest is installed as an app, which opens without the
     * browser's address bar; another page gets a shortcut that opens it in a tab.
     */
    private fun addToHomeScreen(tab: Tab) {
        val shortcuts = getSystemService(android.content.pm.ShortcutManager::class.java)
        if (shortcuts?.isRequestPinShortcutSupported != true) {
            Snackbar.make(binding.content, "Your home screen doesn't take shortcuts", Snackbar.LENGTH_LONG).show()
            return
        }
        tab.requestPageContent { content ->
            val manifestUrl = content?.manifestUrl
            if (content == null || manifestUrl == null || !WebApps.isSecure(content.url)) {
                addPageShortcut(tab, shortcuts)
                return@requestPageContent
            }
            Thread {
                val manifest = WebApps.fetchManifest(manifestUrl, content.url)
                val icon = manifest?.let { WebApps.fetchIcon(it, content.url) }
                runOnUiThread {
                    if (isDestroyed)
                        return@runOnUiThread
                    if (manifest == null)
                        addPageShortcut(tab, shortcuts)
                    else
                        installWebApp(manifest.app, icon ?: shortcutBitmap(tab), shortcuts)
                }
            }.start()
        }
    }

    private fun installWebApp(app: WebApp, icon: Bitmap, shortcuts: android.content.pm.ShortcutManager) {
        val field = EditText(this).apply {
            setText(app.shortName)
            hint = "Name"
            isSingleLine = true
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(ImageView(this@LadybirdActivity).apply {
                setImageBitmap(icon)
                clipToOutline = true
                outlineProvider = object : android.view.ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: android.graphics.Outline) = outline.setOval(0, 0, view.width, view.height)
                }
                layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(16) }
            })
            addView(field, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        menuDialog()
            .setTitle(R.string.install_app)
            .setMessage(BrowserStore.hostOf(app.startUrl))
            .setView(content)
            .setPositiveButton("Install") { _, _ ->
                val label = field.text.toString().trim().ifBlank { app.shortName }
                val installed = app.copy(name = if (label == app.shortName) app.name else label, shortName = label)
                webApps.add(installed, icon)
                val intent = Intent(this, LadybirdActivity::class.java)
                    .setAction(Intent.ACTION_VIEW)
                    .setData(android.net.Uri.parse(installed.startUrl))
                    .putExtra(EXTRA_SHORTCUT_TOKEN, store.shortcutToken)
                    .putExtra(EXTRA_WEB_APP, installed.id)
                val info = android.content.pm.ShortcutInfo.Builder(this, "app:${installed.id.hashCode()}")
                    .setShortLabel(installed.shortName)
                    .setLongLabel(installed.name)
                    .setIcon(Icon.createWithAdaptiveBitmap(icon))
                    .setIntent(intent)
                    .build()
                // A site installed before keeps its icon on the home screen, which gets the new name and icon.
                if (shortcuts.pinnedShortcuts.any { it.id == info.id })
                    shortcuts.updateShortcuts(listOf(info))
                else
                    shortcuts.requestPinShortcut(info, null)
                // The tab becomes the app's, as in other browsers.
                activeTab?.takeIf { it.webApp == null && !it.isIncognito && installed.isInScope(it.url) }?.let {
                    it.webApp = installed
                    showActiveTab()
                    saveTabs()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun addPageShortcut(tab: Tab, shortcuts: android.content.pm.ShortcutManager) {
        val url = tab.url
        val icon = Icon.createWithAdaptiveBitmap(shortcutBitmap(tab))
        promptForText(getString(R.string.add_to_home_screen), "Name", tab.title.ifBlank { BrowserStore.hostOf(url) }) { name ->
            val intent = Intent(this, LadybirdActivity::class.java)
                .setAction(Intent.ACTION_VIEW)
                .setData(android.net.Uri.parse(url))
                .putExtra(EXTRA_SHORTCUT_TOKEN, store.shortcutToken)
            val label = name.trim().ifBlank { BrowserStore.hostOf(url) }
            val info = android.content.pm.ShortcutInfo.Builder(this, "site:${url.hashCode()}:${System.currentTimeMillis()}")
                .setShortLabel(label)
                .setLongLabel(label)
                .setIcon(icon)
                .setIntent(intent)
                .build()
            shortcuts.requestPinShortcut(info, null)
        }
    }

    /** The site's icon on a plain background, or its first letter, for the launcher to cut to its shape. */
    private fun shortcutBitmap(tab: Tab): Bitmap {
        // Adaptive icons are 108 dp, of which the launcher shows the middle 72 dp or less.
        val size = 432
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bitmap)
        val favicon = tab.favicon
        if (favicon != null && favicon.width > 0) {
            canvas.drawColor(android.graphics.Color.WHITE)
            val side = size * 0.4f
            val left = (size - side) / 2
            val paint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(favicon, null, android.graphics.RectF(left, left, left + side, left + side), paint)
        } else {
            canvas.drawColor(getColor(R.color.brand_indigo))
            val letter = BrowserStore.hostOf(tab.url).removePrefix("www.").take(1).uppercase().ifEmpty { "?" }
            val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = android.graphics.Color.WHITE
                textSize = size * 0.3f
                textAlign = android.graphics.Paint.Align.CENTER
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            }
            canvas.drawText(letter, size / 2f, size / 2f - (paint.descent() + paint.ascent()) / 2, paint)
        }
        return bitmap
    }

    // --- Printing ---

    private var nextScreenshotRequest = 1L
    private val screenshotRequests = mutableMapOf<Long, Tab>()

    private fun printPage(tab: Tab) {
        val impl = tab.view?.impl?.takeIf { it.isInitialized } ?: return
        val id = nextScreenshotRequest++
        screenshotRequests[id] = tab
        Snackbar.make(binding.content, "Preparing the page…", Snackbar.LENGTH_SHORT).show()
        impl.takeFullScreenshot(id)
    }

    override fun onTabSearchText(tab: Tab, text: String) {
        // Always a search: text that the page chose, such as a data: or file: address, must not open as one.
        val url = WebViewImplementation.searchURL(text.take(500), store.searchEngine) ?: return
        createTab(url, activate = true, opener = tab)
    }

    override fun onTabFullScreenshot(tab: Tab, requestId: Long, path: String?) {
        val requested = screenshotRequests.remove(requestId)
        val file = path?.let { File(it) }
        if (requested == null || file == null || !file.exists()) {
            file?.delete()
            if (requested != null)
                Snackbar.make(binding.content, "Couldn't prepare the page for printing", Snackbar.LENGTH_LONG).show()
            return
        }
        val name = tab.title.ifBlank { BrowserStore.hostOf(tab.url) }
        val printManager = getSystemService(android.print.PrintManager::class.java)
        // No print job where Android can't show its print dialog, such as when its Print Spooler is turned off.
        if (runCatching { printManager.print(name, PagePrintAdapter(this, file, name), null) }.getOrNull() == null) {
            file.delete()
            Snackbar.make(binding.content, "Android's printing is turned off. Turn on Print Spooler in Settings › Apps.", Snackbar.LENGTH_LONG).show()
        }
    }

    // --- Clearing browsing data ---

    private fun showClearBrowsingData(onCleared: () -> Unit = {}) {
        val ranges = listOf("Last hour" to 3_600_000L, "Last 24 hours" to 86_400_000L, "Last 7 days" to 604_800_000L, "All time" to 0L)
        var range = ranges.lastIndex
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(4), dp(8), 0)
        }
        val rangeRow = layoutInflater.inflate(R.layout.item_settings, content, false)
        rangeRow.findViewById<ImageView>(R.id.settings_item_icon).setImageResource(R.drawable.ic_history)
        rangeRow.findViewById<TextView>(R.id.settings_item_title).text = "Time range"
        val rangeSummary = rangeRow.findViewById<TextView>(R.id.settings_item_summary)
        rangeSummary.text = ranges[range].first
        rangeRow.setOnClickListener {
            menuDialog()
                .setTitle("Time range")
                .setSingleChoiceItems(ranges.map { it.first }.toTypedArray(), range) { dialog, which ->
                    dialog.dismiss()
                    range = which
                    rangeSummary.text = ranges[range].first
                }
                .show()
        }
        content.addView(rangeRow)
        fun option(text: String) = CheckBox(this).apply {
            this.text = text
            isChecked = true
            setTextAppearance(R.style.TextAppearance_Ladybird_Body)
            setPadding(dp(12), 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply { marginStart = dp(12) }
            content.addView(this)
        }
        val history = option("Browsing history")
        val siteData = option("Cookies and site data, which signs you out of most sites")
        val cache = option("Cached images and files")
        menuDialog()
            .setTitle("Clear browsing data")
            .setView(content)
            .setPositiveButton("Clear") { _, _ ->
                val span = ranges[range].second
                val since = if (span == 0L) 0L else System.currentTimeMillis() - span
                if (history.isChecked) {
                    if (since == 0L) store.clearHistory() else store.clearHistorySince(since)
                    if (activeTab?.isNewTabPage == true)
                        refreshNewTabPage()
                }
                if (history.isChecked || siteData.isChecked || cache.isChecked) {
                    nativeClearBrowsingData(since, history.isChecked, cache.isChecked, siteData.isChecked)
                    Snackbar.make(binding.content, "Browsing data cleared", Snackbar.LENGTH_SHORT).show()
                    onCleared()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun promptForText(title: String, hint: String, initial: String, onDone: (String) -> Unit) {
        val field = EditText(this).apply {
            setText(initial)
            this.hint = hint
            isSingleLine = true
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
        }
        val container = FrameLayout(this).apply {
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(field)
        }
        menuDialog()
            .setTitle(title)
            .setView(container)
            .setPositiveButton(android.R.string.ok) { _, _ -> onDone(field.text.toString()) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showAbout() {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(28), dp(24), dp(8))
        }
        content.addView(ImageView(this).apply {
            setImageResource(R.drawable.ladybird_logo_full)
            adjustViewBounds = true
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36))
        })
        content.addView(TextView(this).apply {
            text = getString(R.string.tagline)
            setTextAppearance(R.style.TextAppearance_Ladybird_Muted)
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(0, dp(14), 0, 0)
        })
        content.addView(TextView(this).apply {
            text = "Version ${BuildConfig.VERSION_NAME} (alpha)"
            setTextAppearance(R.style.TextAppearance_Ladybird_Emphasis)
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, 0)
        })
        content.addView(TextView(this).apply {
            text = "Using a novel engine based on web standards, with no code borrowed from other browsers.\n\n" +
                "This is an unofficial Android port, made outside the Ladybird project, which doesn't support it.\n\n" +
                "Ladybird for Android is a hobby project, made in spare time by kleops9 together with Claude Code, " +
                "Anthropic's AI coding assistant. There's no guarantee of support, though reports and suggestions are " +
                "welcome.\n\n" +
                "ladybird.org · github.com/kleops9/ladybird-android"
            setTextAppearance(R.style.TextAppearance_Ladybird_Body)
            gravity = Gravity.CENTER
            setPadding(0, dp(16), 0, 0)
        })
        menuDialog()
            .setView(content)
            .setNeutralButton("Licenses") { _, _ -> openInNewTab("about:licenses") }
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    /** Turning the sandbox off is confirmed, as it lets pages that break the engine read the app's data. */
    private fun setSandbox(on: Boolean) {
        if (on) {
            store.sandbox = true
            refreshSettingsPages()
            return
        }
        menuDialog()
            .setTitle("Turn off the sandbox?")
            .setMessage(
                "Pages would run as Ladybird itself. A page that breaks the engine could then read your cookies, saved " +
                    "passwords and history, and use the permissions that you gave Ladybird, such as the camera.\n\n" +
                    "Turn it off only to find out whether it keeps a page from working, and turn it on again afterwards. " +
                    "It takes effect once Ladybird is closed and opened again."
            )
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("Turn off") { _, _ -> store.sandbox = false }
            // The switch shows the setting again, whether it was turned off or not.
            .setOnDismissListener { refreshSettingsPages() }
            .show()
    }

    private fun chooseRenderer() {
        val labels = arrayOf("GPU (Vulkan)", "CPU")
        menuDialog()
            .setTitle("Rendering")
            .setSingleChoiceItems(labels, if (store.cpuPainting) 1 else 0) { dialog, which ->
                dialog.dismiss()
                val cpu = which == 1
                if (cpu == store.cpuPainting)
                    return@setSingleChoiceItems
                store.cpuPainting = cpu
                refreshSettingsPages()
                Snackbar.make(binding.content, "Pages render on the ${if (cpu) "CPU" else "GPU"} once the app is closed and opened again", Snackbar.LENGTH_LONG).show()
            }
            .showAsScreen { chooseRenderer() }
    }

    private fun chooseSearchEngine() {
        val names = WebViewImplementation.searchEngineNames()
        chooseSetting("Search engine", names, names.toList(), store.searchEngine) { store.searchEngine = it }
    }

    private fun chooseTheme() {
        val labels = arrayOf("System default", "Light", "Dark")
        val values = listOf(WebViewImplementation.COLOR_SCHEME_AUTO, WebViewImplementation.COLOR_SCHEME_LIGHT, WebViewImplementation.COLOR_SCHEME_DARK)
        chooseSetting("Theme", labels, values, store.theme) {
            if (store.theme != it) {
                store.theme = it
                applyNightMode()
            }
        }
    }

    // --- History, bookmarks and downloads screens ---

    private data class ListEntry(
        val title: String,
        val url: String,
        val subtitle: String,
        /** An icon instead of the site's first letter. */
        val icon: Int? = null,
        /** Progress from 0 to 1, or a negative number for "in progress, size unknown". */
        val progress: Float? = null,
        /** What tapping does; by default, open the URL. */
        val onOpen: (() -> Unit)? = null,
        /** Ask before removing (removing deletes something). */
        val removeConfirmation: String? = null,
        val onRemove: () -> Unit,
    )

    private fun showHistory() {
        showListScreen(getString(R.string.history), "Clear data", "Your history is empty", {
            store.history.map { h ->
                ListEntry(h.title.ifBlank { h.url }, h.url,
                    "${BrowserStore.hostOf(h.url)} · ${DateUtils.getRelativeTimeSpanString(h.lastVisit)}") { store.removeHistory(h) }
            }
        }, { refresh -> showClearBrowsingData(onCleared = refresh) })
    }

    private fun showBookmarks() {
        showListScreen(getString(R.string.bookmarks), null, "No bookmarks yet. Tap ☆ in the menu to bookmark a page.", {
            store.bookmarks.map { b -> ListEntry(b.title.ifBlank { b.url }, b.url, BrowserStore.stripScheme(b.url)) { store.removeBookmark(b) } }
        }, null)
    }

    @SuppressLint("NotifyDataSetChanged")
    /** [action] is given what shows the list again, for once it has changed. */
    private fun showListScreen(title: String, actionLabel: String?, emptyText: String, load: () -> List<ListEntry>, action: ((refresh: () -> Unit) -> Unit)?, liveRefresh: Boolean = false, query: String = "") {
        val dialog = Dialog(this, R.style.Theme_Ladybird_FullScreenDialog)
        dialog.setContentView(R.layout.dialog_list_screen)
        dialog.window?.let {
            WindowCompat.setDecorFitsSystemWindows(it, false)
            WindowCompat.getInsetsController(it, it.decorView).apply {
                isAppearanceLightStatusBars = !isNight
                isAppearanceLightNavigationBars = !isNight
            }
        }
        val root = dialog.findViewById<View>(R.id.list_screen_root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
        dialog.findViewById<TextView>(R.id.list_title).text = title
        dialog.findViewById<View>(R.id.list_back).setOnClickListener { dialog.dismiss() }
        val empty = dialog.findViewById<TextView>(R.id.list_empty)
        empty.text = emptyText
        val search = dialog.findViewById<EditText>(R.id.list_search)
        val recycler = dialog.findViewById<RecyclerView>(R.id.list_recycler)
        recycler.layoutManager = LinearLayoutManager(this)

        lateinit var refresh: () -> Unit
        val adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            var entries = listOf<ListEntry>()
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
                object : RecyclerView.ViewHolder(LayoutInflater.from(parent.context).inflate(R.layout.item_list_entry, parent, false)) {}

            override fun getItemCount() = entries.size
            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                val e = entries[position]
                val v = holder.itemView
                val letter = v.findViewById<TextView>(R.id.entry_letter)
                val icon = v.findViewById<ImageView>(R.id.entry_icon)
                letter.isVisible = e.icon == null
                icon.isVisible = e.icon != null
                if (e.icon != null) {
                    icon.setImageResource(e.icon)
                    icon.imageTintList = ColorStateList.valueOf(getColor(R.color.accent))
                } else {
                    letter.text = BrowserStore.hostOf(e.url).firstOrNull()?.uppercase() ?: "?"
                }
                v.findViewById<TextView>(R.id.entry_title).text = e.title
                v.findViewById<TextView>(R.id.entry_subtitle).text = e.subtitle
                val progress = v.findViewById<LinearProgressIndicator>(R.id.entry_progress)
                progress.isVisible = e.progress != null
                if (e.progress != null) {
                    progress.isIndeterminate = e.progress < 0
                    if (e.progress >= 0)
                        progress.setProgressCompat((e.progress * 1000).toInt(), false)
                }
                v.setOnClickListener {
                    val open = e.onOpen
                    if (open != null) {
                        open()
                    } else {
                        dialog.dismiss()
                        navigate(e.url)
                    }
                }
                v.findViewById<View>(R.id.entry_remove).setOnClickListener {
                    val confirmation = e.removeConfirmation
                    if (confirmation != null) {
                        menuDialog()
                            .setTitle(confirmation)
                            .setMessage("The file will be removed from your device.")
                            .setPositiveButton("Delete") { _, _ ->
                                e.onRemove()
                                refresh()
                            }
                            .setNegativeButton(android.R.string.cancel, null)
                            .show()
                    } else {
                        e.onRemove()
                        refresh()
                    }
                }
            }
        }
        refresh = {
            val q = search.text.toString().trim().lowercase()
            adapter.entries = load().filter { q.isEmpty() || it.title.lowercase().contains(q) || it.url.lowercase().contains(q) }
            adapter.notifyDataSetChanged()
            empty.isVisible = adapter.entries.isEmpty()
        }
        recycler.adapter = adapter
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) = refresh()
        })

        val actionButton = dialog.findViewById<com.google.android.material.button.MaterialButton>(R.id.list_action)
        if (actionLabel != null && action != null) {
            actionButton.text = actionLabel
            actionButton.setOnClickListener { action(refresh) }
        } else {
            actionButton.isVisible = false
        }
        search.setText(query)
        refresh()

        if (liveRefresh) {
            // Keep progress current while the screen is open.
            val ticker = object : Runnable {
                override fun run() {
                    if (!dialog.isShowing)
                        return
                    refresh()
                    root.postDelayed(this, 1000)
                }
            }
            dialog.setOnShowListener { root.postDelayed(ticker, 1000) }
        }
        dialog.show()
        keepScreenOpen(dialog, reopen = { showListScreen(title, actionLabel, emptyText, load, action, liveRefresh, search.text.toString()) })
    }

    // --- Screens that are dialogs ---

    /** The lists, settings and choices on screen, the one on top last, each with what shows it again. */
    private val openScreens = mutableListOf<Pair<Dialog, () -> Unit>>()

    private fun MaterialAlertDialogBuilder.showAsScreen(reopen: () -> Unit) = keepScreenOpen(show(), reopen)

    /** Has [reopen] show [dialog] again when the colors or text sizes it was made with change. */
    private fun keepScreenOpen(dialog: Dialog, reopen: () -> Unit, onClosed: (() -> Unit)? = null) {
        openScreens.add(dialog to reopen)
        dialog.setOnDismissListener {
            openScreens.removeAll { it.first === dialog }
            onClosed?.invoke()
        }
    }

    // --- Back navigation ---

    private fun handleBack() {
        val tab = activeTab
        when {
            fullscreenTab != null -> exitFullscreen(byUser = true)
            binding.tabSwitcher.root.isVisible && openGroup != null -> closeGroupView()
            binding.tabSwitcher.root.isVisible -> hideTabSwitcher()
            isFinding -> hideFindBar()
            isEditingUrl -> stopEditingUrl()
            tab != null && tab.view != null && tab.canGoBack -> tab.view?.impl?.traverseHistory(-1)
            tab != null && tab.customTab != null -> closeCustomTab(tab)
            // A tab opened by another tab (a link with target=_blank, window.open) closes and returns to its opener.
            tab != null && tab.openerId != null && tabs.any { it.id == tab.openerId } -> closeTab(tab)
            else -> moveTaskToBack(true)
        }
    }

    // --- Utilities ---

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun dpf(value: Float) = value * resources.displayMetrics.density

    private fun showKeyboard(view: View) {
        view.post { getSystemService(InputMethodManager::class.java).showSoftInput(view, InputMethodManager.SHOW_IMPLICIT) }
    }

    private fun hideKeyboard(view: View) {
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(view.windowToken, 0)
    }

    private fun scheduleEventLoop() {
        mainExecutor.execute {
            execMainEventLoop()
        }
    }

    // --- Calls from the Hub (through native code) ---

    /** A page or the Hub asked for a URL to open in a new tab, as for a link that the user opened in one. */
    private fun openUrlInNewTabFromHub(url: String, activate: Boolean, isPrivate: Boolean) {
        val tab = createTab(url, activate = activate, incognito = isPrivate)
        if (activate)
            showActiveTab()
        else
            onTabStateChanged(tab)
    }

    private fun setClipboardText(text: String) = copyToClipboard(text)

    private fun clipboardText(): String {
        val clip = getSystemService(ClipboardManager::class.java).primaryClip ?: return ""
        if (clip.itemCount == 0)
            return ""
        return clip.getItemAt(0).coerceToText(this)?.toString() ?: ""
    }

    /** status is a WebView::FileDownloader::DownloadStatus: 0 in progress, 1 paused, 2 completed, 3 canceled, 4 failed. */
    private fun onDownloadChanged(id: Long, url: String, destination: String, status: Int, downloaded: Long, total: Long, isPrivate: Boolean) {
        if (!hubDownloadsAnnounced.contains(id) && status == 0) {
            hubDownloadsAnnounced.add(id)
            // The Hub doesn't say which page started the download: take it for the one on screen.
            activeTab?.let { hubDownloadTabs[id] = it }
            Snackbar.make(binding.content, "Downloading ${File(destination).name}", Snackbar.LENGTH_SHORT).show()
        }
        when (status) {
            2 -> {
                hubDownloadsAnnounced.remove(id)
                val file = File(destination)
                val tab = hubDownloadTabs.remove(id) ?: activeTab
                // The file stays among the app's own until it may go into the Downloads folder.
                askBeforeDownload(tab, file.name, "", byUser = false, refuse = { file.delete() }) {
                    try {
                        val entry = downloads.importFile(file, url, isPrivate)
                        Snackbar.make(binding.content, "Downloaded ${entry.fileName}", Snackbar.LENGTH_LONG)
                            .setAction("Open") { openDownload(entry) }
                            .show()
                    } catch (e: Exception) {
                        Snackbar.make(binding.content, "Couldn't save ${file.name}: ${e.message}", Snackbar.LENGTH_LONG).show()
                    }
                }
            }
            3, 4 -> {
                hubDownloadsAnnounced.remove(id)
                hubDownloadTabs.remove(id)
                if (status == 4)
                    Snackbar.make(binding.content, "Couldn't download ${File(destination).name}", Snackbar.LENGTH_LONG).show()
            }
        }
    }

    /** Media started playing in the first tab or stopped playing in the last one. */
    private fun onMediaPlayingChanged(isAnyPlaying: Boolean) {
        val focus = audioFocus ?: AudioFocus(applicationContext, { current?.nativePauseAllMedia(it) }, { current?.nativeResumePausedMedia() })
            .also { audioFocus = it }
        focus.onPlayingChanged(isAnyPlaying)
    }

    /** What plays now, for Android's media controls, or nothing. See AndroidApplication::media_session_changed(). */
    private fun onMediaSessionChanged(hasSession: Boolean, title: String?, artist: String?, album: String?, artwork: IntArray?,
        artworkWidth: Int, artworkHeight: Int, playing: Boolean, durationMs: Long, positionMs: Long, rate: Float, actions: Int) {
        val playback = MediaPlayback.shared ?: MediaPlayback(applicationContext) { action, seekOffset, seekTime ->
            nativeMediaSessionAction(action, seekOffset, seekTime)
        }.also { MediaPlayback.shared = it }
        if (!hasSession) {
            playback.update(null)
            current?.updatePictureInPictureParams()
            return
        }
        val bitmap = artwork?.let { Bitmap.createBitmap(it, artworkWidth, artworkHeight, Bitmap.Config.ARGB_8888) }
        playback.update(MediaPlayback.State(title.orEmpty(), artist.orEmpty(), album.orEmpty(), bitmap, playing, durationMs, positionMs, rate, actions))
        current?.updatePictureInPictureParams()
    }

    private val hubDownloadsAnnounced = mutableSetOf<Long>()
    /** The tab on screen when each download of the Hub started, whose page is taken for the one that started it. */
    private val hubDownloadTabs = mutableMapOf<Long, Tab>()

    /** One of Geolocation's REQUEST_* kinds, with the ID of the request or watch. */
    private fun onGeolocationRequest(kind: Int, id: Long) {
        when (kind) {
            Geolocation.REQUEST_START -> geolocation.start()
            Geolocation.REQUEST_POSITION -> geolocation.requestPosition(id)
            Geolocation.REQUEST_CANCEL_POSITION -> geolocation.cancelPositionRequest(id)
            Geolocation.REQUEST_WATCH -> geolocation.startWatching(id)
            Geolocation.REQUEST_STOP_WATCHING -> geolocation.stopWatching(id)
        }
    }

    private fun locationAuthorization(): Int = geolocation.authorization

    /**
     * WebView::CaptureAuthorization of a WebView::CaptureDevice (0 the microphone, 1 the camera): 0 not asked yet,
     * 1 authorized, 2 denied.
     */
    private fun captureAuthorization(device: Int): Int = when {
        checkSelfPermission(capturePermission(device)) == PackageManager.PERMISSION_GRANTED -> 1
        captureDeniedThisSession[device] -> 2
        else -> 0
    }

    private fun capturePermission(device: Int) =
        if (device == CAPTURE_DEVICE_CAMERA) Manifest.permission.CAMERA else Manifest.permission.RECORD_AUDIO

    /**
     * A site that the user allowed the microphone or the camera starts to capture, which Android must allow the app as
     * well. If Android takes it back later, such as when it was allowed only once, it ends the app's process, and the
     * engine asks again when it starts.
     */
    @Suppress("unused") // Called from native code.
    private fun onCaptureAuthorizationRequest(device: Int) {
        withAndroidPermission(arrayOf(capturePermission(device))) { granted ->
            if (!granted)
                captureDeniedThisSession[device] = true
            val activity = current ?: this
            val authorization = activity.captureAuthorization(device)
            reportedCaptureAuthorizations[device] = authorization
            activity.nativeCaptureAuthorizationChanged(device, authorization)
        }
    }

    private val siteNotifications: SiteNotifications
        get() = sharedSiteNotifications ?: SiteNotifications(applicationContext) { id, event ->
            current?.nativeNotificationEvent(id, event)
        }.also { sharedSiteNotifications = it }

    private fun onShowNotification(id: Long, replaces: Long, title: String, body: String, attribution: String, silent: Int, renotify: Boolean, pixels: IntArray?, width: Int, height: Int) {
        val icon = pixels?.let { Bitmap.createBitmap(it, width, height, Bitmap.Config.ARGB_8888) }
        siteNotifications.show(id, replaces, title, body, attribution, silent, renotify, icon)
    }

    private fun onCloseNotification(id: Long) = siteNotifications.close(id)

    @Suppress("unused") // Called from native code.
    private fun onIsolatedLauncherTaken() {
        isolatedProcesses?.taken()
    }

    // --- Passkeys ---

    /** Tells the engine whether the user can confirm it's them, and gives it the passkeys the first time. */
    private fun givePasskeysToEngine() {
        val credentials = if (passkeysGiven) null else Passkeys.load(this)
        nativePasskeysState(Passkeys.canVerifyUser(this), credentials)
        if (credentials != null)
            passkeysGiven = true
    }

    @Suppress("unused") // Called from native code.
    private fun onPasskeyVerifyUser(verificationId: Long, action: String) {
        Passkeys.verifyUser(this, verificationId, action) { verified -> nativePasskeyUserVerified(verificationId, verified) }
    }

    @Suppress("unused") // Called from native code.
    private fun onPasskeyCancelUserVerification(verificationId: Long) = Passkeys.cancelVerification(verificationId)

    @Suppress("unused") // Called from native code.
    private fun onPasskeysSave(credentialsJson: ByteArray) = Passkeys.save(this, credentialsJson)

    private val passkeyPrompts = mutableMapOf<Tab, Dialog>()

    override fun onTabPasskeyChoice(tab: Tab, answerId: Long, kind: Int, rpId: String, options: Array<String>) {
        onTabDismissPasskeyPrompt(tab)
        var chosen = -1
        val builder = menuDialog()
        val isAccountChoice = kind == PASSKEY_ACCOUNT || kind == PASSKEY_ACCOUNT_OR_SECURITY_KEY || kind == PASSKEY_ACCOUNT_FOR_FORM_CONTROL
        if (isAccountChoice && options.isEmpty()) {
            builder.setTitle("No passkey for $rpId")
                .setMessage("Ladybird has no passkey for this site on this device.")
                .setPositiveButton(android.R.string.ok, null)
        } else {
            val title = when (kind) {
                PASSKEY_AUTHENTICATOR -> "Create a passkey for $rpId"
                PASSKEY_OTHER_WAYS_TO_SIGN_IN, PASSKEY_OTHER_WAYS_TO_CREATE -> "Ladybird couldn't confirm it's you"
                else -> "Sign in to $rpId with a passkey"
            }
            builder.setTitle(title)
                .setItems(options) { dialog, which ->
                    chosen = which
                    dialog.dismiss()
                }
                .setNegativeButton(if (kind == PASSKEY_ACCOUNT_FOR_FORM_CONTROL) "Type instead" else getString(android.R.string.cancel), null)
        }
        lateinit var dialog: Dialog
        dialog = builder.create().showForPage({
            if (passkeyPrompts[tab] === dialog)
                passkeyPrompts.remove(tab)
            tab.view?.impl?.answerPasskeyChoice(answerId, chosen)
        }) { onTabPasskeyChoice(tab, answerId, kind, rpId, options) }
        passkeyPrompts[tab] = dialog
    }

    override fun onTabDismissPasskeyPrompt(tab: Tab) {
        val dialog = passkeyPrompts.remove(tab) ?: return
        pageDialogs.remove(dialog)
        dialog.dismiss()
    }

    // --- Translating pages ---

    /** Asked once, when the engine starts. The translator outlives the activity, as the engine does. */
    @Suppress("unused") // Called from native code.
    private fun hasTranslator(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || !PageTranslator.isAvailable(applicationContext))
            return false
        if (sharedTranslator == null) {
            sharedTranslator = PageTranslator(applicationContext, object : PageTranslator.Replies {
                override fun languageDetected(requestId: Long, language: String?) = nativeTranslatorLanguageDetected(requestId, language)
                override fun targetLanguagesReady(requestId: Long, languages: Array<String>, needsDownload: BooleanArray, downloading: BooleanArray) =
                    nativeTranslatorTargetLanguagesReady(requestId, languages, needsDownload, downloading)
                override fun translationFinished(requestId: Long, texts: Array<String>?, tokens: IntArray, keepAsIs: BooleanArray) =
                    nativeTranslatorTranslationFinished(requestId, texts, tokens, keepAsIs)
                override fun languagesChanged() = nativeTranslatorLanguagesChanged()
            })
        }
        return true
    }

    /** The languages of Android's settings, which pages in are not offered translation. */
    @Suppress("unused") // Called from native code.
    private fun preferredLanguages(): Array<String> {
        val locales = android.os.LocaleList.getDefault()
        return Array(locales.size()) { locales[it].toLanguageTag() }
    }

    @Suppress("unused") private fun onTranslatorDetectLanguage(requestId: Long, declared: String?, text: String) {
        val translator = sharedTranslator ?: return nativeTranslatorLanguageDetected(requestId, declared)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            translator.detectLanguage(requestId, declared, text)
    }

    @Suppress("unused") private fun onTranslatorTargetLanguages(requestId: Long, source: String, candidates: Array<String>) {
        val translator = sharedTranslator ?: return nativeTranslatorTargetLanguagesReady(requestId, emptyArray(), BooleanArray(0), BooleanArray(0))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            translator.targetLanguages(requestId, source, candidates)
    }

    @Suppress("unused") private fun onTranslatorCreateSession(sessionId: Long, source: String, target: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            sharedTranslator?.createSession(sessionId, source, target)
    }

    @Suppress("unused") private fun onTranslatorCloseSession(sessionId: Long) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            sharedTranslator?.closeSession(sessionId)
    }

    @Suppress("unused") private fun onTranslatorTranslate(requestId: Long, sessionId: Long, texts: Array<String>, tokens: IntArray, keepAsIs: BooleanArray) {
        val translator = sharedTranslator ?: return nativeTranslatorTranslationFinished(requestId, null, IntArray(0), BooleanArray(0))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            translator.translate(requestId, sessionId, texts, tokens, keepAsIs)
    }

    @Suppress("unused") private fun onTranslatorOpenSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            sharedTranslator?.openLanguageSettings()
    }

    private fun languageName(tag: String) = java.util.Locale.forLanguageTag(tag).let { it.getDisplayName(it).replaceFirstChar { c -> c.titlecase(it) } }

    /** Translates the page into the language the user reads, after Android downloads it if it must. */
    private fun translatePage(tab: Tab) {
        val impl = tab.view?.impl?.takeIf { it.isInitialized } ?: return
        val targets = tab.translation.targets
        fun translate(target: Tab.TranslationTarget) {
            if (!target.needsDownload) {
                impl.translateTo(target.language)
                return
            }
            menuDialog()
                .setTitle("Download ${languageName(target.language)}?")
                .setMessage(if (target.downloading) "Android is downloading what it needs to translate this page. Try again once it's done." else "Android needs to download the languages to translate this page on the phone. Nothing you read is sent anywhere.")
                .setPositiveButton(if (target.downloading) "Open settings" else "Download") { _, _ ->
                    if (target.downloading) onTranslatorOpenSettings() else impl.downloadTranslationLanguages(target.language)
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
        when (targets.size) {
            0 -> Snackbar.make(binding.content, "Android can't translate this page's language", Snackbar.LENGTH_LONG).show()
            1 -> translate(targets[0])
            else -> menuDialog()
                .setTitle(R.string.translate_page)
                .setItems(targets.map { languageName(it.language) }.toTypedArray()) { _, which -> translate(targets[which]) }
                .show()
        }
    }

    // --- Links that other apps open ---

    private var nextExternalUrlHandler = 1L
    private val externalUrlHandlers = mutableMapOf<Long, Intent>()

    private fun onResolveExternalUrl(requestId: Long, url: String) {
        val resolution = ExternalApps.resolve(this, url)
        if (resolution == null) {
            nativeExternalUrlHandlerResolved(requestId, -1, "")
            noAppOpens(url)
            return
        }
        val handler = nextExternalUrlHandler++
        externalUrlHandlers[handler] = resolution.intent
        nativeExternalUrlHandlerResolved(requestId, handler, resolution.applicationName ?: "another app")
    }

    private fun onLaunchExternalUrl(handler: Long, requestId: Long, url: String) {
        val intent = externalUrlHandlers[handler] ?: ExternalApps.intentFor(this, url)
        val launched = intent != null && runCatching { startActivity(intent) }.isSuccess
        if (!launched)
            noAppOpens(url)
        nativeExternalUrlLaunched(requestId, launched)
    }

    private fun onReleaseExternalUrlHandler(handler: Long) {
        externalUrlHandlers.remove(handler)
    }

    /** Opens the web page that an intent: link names instead, or says that no app opens the link. */
    private fun noAppOpens(url: String) {
        val fallback = ExternalApps.fallbackUrl(url)
        if (fallback != null) {
            activeTab?.load(this, fallback)
            return
        }
        if (ExternalApps.intentFor(this, url) != null)
            Snackbar.make(binding.content, "No app on this phone opens this link", Snackbar.LENGTH_LONG).show()
    }

    private fun onConfirmExternalUrl(viewId: Long, answerId: Long, url: String, initiator: String, applicationName: String, isPrivate: Boolean) {
        val site = Uri.parse(initiator).host?.takeIf { it.isNotEmpty() }
        val app = applicationName
        var accepted = false
        val message = buildString {
            append(if (site != null) "$site wants to open " else "Open ")
            append(when (val scheme = Uri.parse(url).scheme?.lowercase()) {
                null -> "a link"
                "intent" -> "an app link"
                else -> (if (scheme.first() in "aeiou") "an " else "a ") + "$scheme: link"
            })
            append(" in $app.")
            if (isPrivate)
                append(" The app will see it outside of incognito.")
        }
        lateinit var dialog: Dialog
        dialog = menuDialog()
            .setTitle(if (app == "another app") "Open in another app?" else "Open in $app?")
            .setMessage(message)
            .setPositiveButton("Open") { _, _ -> accepted = true }
            .setNegativeButton(android.R.string.cancel, null)
            .create()
            .showForPage({ nativeAnswerView(viewId, answerId, accepted) }) {
                onConfirmExternalUrl(viewId, answerId, url, initiator, applicationName, isPrivate)
            }
        dialog.holdAllowingButtons()
    }

    private val geolocation: Geolocation
        get() = sharedGeolocation ?: Geolocation(applicationContext, object : Geolocation.Callbacks {
            override fun onAuthorizationChanged(authorization: Int) {
                current?.nativeGeolocationAuthorizationChanged(authorization)
            }
            override fun onPosition(id: Long, values: DoubleArray) {
                current?.nativeGeolocationPosition(id, values)
            }
            override fun onError(id: Long, type: Int, message: String) {
                current?.nativeGeolocationError(id, type, message)
            }
            override fun requestPermission(): Boolean {
                val activity = current ?: return false
                activity.locationPermission.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                return true
            }
        }).also { sharedGeolocation = it }

    private external fun initNativeCode(
        nativeLibraryDir: String, resourceDir: String, dataDir: String, cacheDir: String, downloadsDir: String,
        certificatesPath: String, tag: String, timerService: TimerExecutorService, darkMode: Boolean
    ): Boolean

    private external fun setDarkMode(dark: Boolean)
    private external fun nativeSettingsJson(): String
    private external fun nativeUpdateSettings(changes: String)
    private external fun nativeSitePermissionDecisions(): String
    private external fun nativeSetSitePermissionDecision(origin: String, permission: String, decision: String)
    private external fun nativeClearBrowsingData(sinceMilliseconds: Long, history: Boolean, cachedFiles: Boolean, siteData: Boolean)
    private external fun nativePauseAllMedia(resumeLater: Boolean)
    private external fun nativeSetUpgradesToHttps(upgrades: Boolean)
    private external fun nativeResumePausedMedia()
    private external fun nativeGeolocationAuthorizationChanged(authorization: Int)
    private external fun nativeCaptureAuthorizationChanged(device: Int, authorization: Int)
    private external fun nativeDefaultBrowserStatusChanged(status: Int)
    private external fun nativeDefaultBrowserMakeDefaultFinished(failed: Boolean)
    private external fun nativeNotificationEvent(id: Long, event: Int)
    private external fun nativeGeolocationPosition(id: Long, values: DoubleArray)
    private external fun nativeGeolocationError(id: Long, type: Int, message: String)

    /** The engine's own settings, which the Hub keeps, as on desktop. */
    private val engineSettings by lazy { EngineSettings({ nativeSettingsJson() }, { nativeUpdateSettings(it) }) }

    private external fun execMainEventLoop()

    companion object {
        /** The colors of the new tab page's tiles, the brand's, one picked for each site by its host. */
        private val TILE_COLORS = intArrayOf(R.color.tile_1, R.color.tile_2, R.color.tile_3, R.color.tile_4, R.color.tile_5, R.color.tile_6)

        /** The kinds of cards in the tab switcher. */
        private const val VIEW_TAB = 0
        private const val VIEW_GROUP = 1
        /** How long closing tabs can be undone for, as in Chrome. */
        private const val UNDO_CLOSE_DURATION_MS = 5000

        // Used to load the 'ladybird' library on application startup.
        init {
            System.loadLibrary("ladybird")
        }

        private var hasSetUpEngineEnvironment = false
        /** Whether the engine that runs now was started with the sandbox, which a change of the setting waits for. */
        private var engineIsSandboxed = true

        // The engine outlives the activity, and these go with it.
        private val timerService = TimerExecutorService()
        private val session = Session()
        @SuppressLint("StaticFieldLeak") // It only holds the application's context.
        private var audioFocus: AudioFocus? = null
        /** The activity on screen. It's cleared when that is destroyed. */
        @SuppressLint("StaticFieldLeak")
        private var current: LadybirdActivity? = null
        @SuppressLint("StaticFieldLeak") // It only holds the application's context.
        private var sharedGeolocation: Geolocation? = null
        @SuppressLint("StaticFieldLeak") // It only holds the application's context.
        private var sharedSiteNotifications: SiteNotifications? = null
        /** What waits for the user to answer Android's prompt for a permission. */
        private var pendingAndroidPermission: ((Boolean) -> Unit)? = null
        private val waitingAndroidPermissions = ArrayDeque<Pair<Array<String>, (Boolean) -> Unit>>()
        /** This start of the app asked the user to make it the default browser already. */
        private var askedToBeDefaultBrowser = false
        private const val ANSWERED_WITHOUT_ASKING_MILLIS = 500L
        // WebView::DefaultBrowserStatus.
        private const val DEFAULT_BROWSER_UNAVAILABLE = 1
        private const val DEFAULT_BROWSER_NOT_DEFAULT = 2
        private const val DEFAULT_BROWSER_DEFAULT = 3
        /** WebView::CaptureDevice: the microphone and the camera. */
        private const val CAPTURE_DEVICE_CAMERA = 1
        private val CAPTURE_DEVICES = 0..CAPTURE_DEVICE_CAMERA
        /** The user turned the app away from a device. Android may not ask them again, so the app doesn't this session. */
        private val captureDeniedThisSession = BooleanArray(CAPTURE_DEVICES.count())
        private val reportedCaptureAuthorizations = IntArray(CAPTURE_DEVICES.count()) { -1 }
        /** On an intent of a shortcut that the user put on the home screen. */
        /** How long the buttons that allow something ignore taps after the dialog shows (holdAllowingButtons()). */
        private const val DIALOG_BUTTON_DELAY_MS = 500L
        private const val MAX_ENGINE_LOG_BYTES = 8L * 1024 * 1024
        /** What shortcuts carried before [EXTRA_SHORTCUT_TOKEN], which any app could send. */
        private const val EXTRA_FROM_SHORTCUT = "org.serenityos.ladybird.FROM_SHORTCUT"
        private const val EXTRA_SHORTCUT_TOKEN = "org.serenityos.ladybird.SHORTCUT_TOKEN"
        /** A web address in shared text, which ends at the first space. */
        private val SHARED_LINK = Regex("""https?://\S+""", RegexOption.IGNORE_CASE)
        /** How much of shared text without a web address is searched for. */
        private const val MAX_SHARED_SEARCH_LENGTH = 1000
        private const val EXTRA_WEB_APP = "org.serenityos.ladybird.WEB_APP"

        private var sharedTranslator: PageTranslator? = null

        /** The isolated processes kept ready for the Hub's helpers, which outlive the activity as the Hub does. */
        private var isolatedProcesses: IsolatedHelperService.Pool? = null

        @JvmStatic private external fun nativeAddIsolatedLauncher(fd: Int)

        /** Whether the engine has the passkeys, which it keeps while it runs and so outlives the activity. */
        private var passkeysGiven = false

        // Kinds of passkey choice, mirrored from LibWebView's PasskeyChoiceKind.
        private const val PASSKEY_ACCOUNT = 0
        private const val PASSKEY_ACCOUNT_OR_SECURITY_KEY = 1
        private const val PASSKEY_ACCOUNT_FOR_FORM_CONTROL = 2
        private const val PASSKEY_AUTHENTICATOR = 3
        private const val PASSKEY_OTHER_WAYS_TO_SIGN_IN = 4
        private const val PASSKEY_OTHER_WAYS_TO_CREATE = 5

        @JvmStatic private external fun nativePasskeysState(canVerifyUser: Boolean, credentialsJson: ByteArray?)
        @JvmStatic private external fun nativePasskeyUserVerified(verificationId: Long, verified: Boolean)

        @JvmStatic private external fun nativeTranslatorLanguageDetected(requestId: Long, language: String?)
        @JvmStatic private external fun nativeTranslatorTargetLanguagesReady(requestId: Long, languages: Array<String>, needsDownload: BooleanArray, downloading: BooleanArray)
        @JvmStatic private external fun nativeTranslatorTranslationFinished(requestId: Long, texts: Array<String>?, tokens: IntArray, keepAsIs: BooleanArray)
        @JvmStatic private external fun nativeTranslatorLanguagesChanged()

        /** An action from Android's media controls, a MediaPlayback action, for what plays now. */
        @JvmStatic
        private external fun nativeMediaSessionAction(action: Int, seekOffset: Double, seekTime: Double)

        /** Which app opens a link, as the Hub asked: a negative handler for none. */
        @JvmStatic
        private external fun nativeExternalUrlHandlerResolved(requestId: Long, handler: Long, applicationName: String)
        @JvmStatic
        private external fun nativeExternalUrlLaunched(requestId: Long, launched: Boolean)
        /** The user's yes or no to what a view asked. */
        @JvmStatic
        private external fun nativeAnswerView(viewId: Long, answerId: Long, answer: Boolean)

        /** The tab whose page waits for the files that the user picks. */
        private var pendingFilePickerTab: Tab? = null

        /** The colors that the color picker offers, as Material's palette has them, then grays. */
        private val COLOR_SWATCHES = intArrayOf(
            0xfff44336.toInt(), 0xffe91e63.toInt(), 0xff9c27b0.toInt(), 0xff673ab7.toInt(),
            0xff3f51b5.toInt(), 0xff2196f3.toInt(), 0xff03a9f4.toInt(), 0xff00bcd4.toInt(),
            0xff009688.toInt(), 0xff4caf50.toInt(), 0xff8bc34a.toInt(), 0xffcddc39.toInt(),
            0xffffeb3b.toInt(), 0xffffc107.toInt(), 0xffff9800.toInt(), 0xffff5722.toInt(),
            0xff795548.toInt(), 0xff607d8b.toInt(), 0xff000000.toInt(), 0xff424242.toInt(),
            0xff9e9e9e.toInt(), 0xffe0e0e0.toInt(), 0xfff5f5f5.toInt(), 0xffffffff.toInt(),
        )

        private external fun nativeSupportsMemoryTagging(): Boolean
        private external fun nativeSetEnvironment(name: String, value: String?)

        private const val MAXIMUM_UPGRADED_HOSTS = 500
        /** How long after a request to a host a page that fails to load is taken to have failed for its upgrade. */
        private const val UPGRADE_MILLIS = 120_000L

        /** The ends of names that aren't on the internet, as in RequestServerManager::upgrades_to_https(). */
        private val LOCAL_SUFFIXES = listOf(".localhost", ".local", ".internal", ".home.arpa", ".lan", ".test", ".onion")

        /** Public DNS resolvers that answer over TLS, by the addresses their certificates name. */
        private val DNS_PRESETS = listOf(
            "Cloudflare (1.1.1.1, encrypted)" to EngineSettings.DnsServer("1.1.1.1", 853, overTls = true, dnssec = false),
            "Quad9 (9.9.9.9, encrypted)" to EngineSettings.DnsServer("9.9.9.9", 853, overTls = true, dnssec = false),
            "Google (8.8.8.8, encrypted)" to EngineSettings.DnsServer("8.8.8.8", 853, overTls = true, dnssec = false),
        )
    }
}
