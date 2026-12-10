// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.LruCache
import android.util.Size
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.chromium.base.Callback
import org.chromium.base.supplier.NonNullObservableSupplier
import org.chromium.base.supplier.NullableObservableSupplier
import org.chromium.base.supplier.ObservableSuppliers
import org.chromium.cc.mojom.RootScrollOffsetUpdateFrequency
import org.chromium.chrome.browser.aeri.AeriPreferences.BarStyle
import org.chromium.chrome.browser.aeri.AeriPreferences.BarVisibility
import org.chromium.chrome.browser.aeri.AeriUi.Icon
import org.chromium.chrome.browser.aeri.BrowserController.BrowserMode
import org.chromium.chrome.browser.aeri.BrowserController.BrowserState
import org.chromium.chrome.browser.browser_controls.BottomControlsStacker.LayerScrollBehavior
import org.chromium.chrome.browser.night_mode.WebContentsThemeClient
import org.chromium.chrome.browser.tab.Tab
import org.chromium.chrome.browser.tab.TabObserver
import org.chromium.chrome.browser.toolbar.bottom.BottomControlsContentDelegate
import org.chromium.chrome.browser.toolbar.bottom.BottomControlsCoordinator.BottomControlsVisibilityController
import org.chromium.components.browser_ui.bottomsheet.BottomSheetContent
import org.chromium.components.browser_ui.site_settings.SiteSettingsDelegate
import org.chromium.components.browser_ui.bottomsheet.BottomSheetController
import org.chromium.components.browser_ui.bottomsheet.BottomSheetObserver
import org.chromium.components.embedder_support.util.UrlUtilities
import org.chromium.content_public.browser.GestureListenerManager
import org.chromium.content_public.browser.GestureStateListener
import org.chromium.content_public.browser.JavaScriptCallback
import org.chromium.content_public.browser.LoadUrlParams
import org.chromium.content_public.browser.NavigationHandle
import org.chromium.content_public.browser.RenderCoordinates
import org.chromium.content_public.browser.WebContents
import org.chromium.ui.base.PageTransition
import org.chromium.url.GURL
import org.json.JSONTokener
import kotlin.coroutines.resume

/** Native controls in Chromium's bottom app bar slot. */
class AeriToolbar(
    private val activity: Activity,
    private val container: FrameLayout,
    private val controller: BrowserController,
    private val visibleTab: NullableObservableSupplier<Tab>,
    private val omniboxFocused: NonNullObservableSupplier<Boolean>,
    private val sheets: BottomSheetController,
    private val pageActions: PageActions,
    private val overviewActions: OverviewActions,
    private val searchActions: SearchActions,
    private val settingsActions: AeriSettingsActions,
    private val onBarBehaviorChanged: Runnable,
    private val onReady: Runnable,
    restoredOverview: Boolean,
    private var restoredFocus: Int?,
    restoredSetupStep: Int?,
) : BottomControlsContentDelegate {
    companion object {
        @JvmStatic
        fun createStartupCover(context: Context): View = FrameLayout(context).apply {
            background = AeriUi.backdrop(context)
            isClickable = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            addView(ImageView(context).apply {
                setImageResource(R.drawable.aeri_launcher)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, FrameLayout.LayoutParams(AeriUi.dp(context, 96), AeriUi.dp(context, 96), Gravity.CENTER))
        }

        @JvmStatic
        fun dismissStartupCover(cover: View) {
            val parent = cover.parent as? ViewGroup ?: return
            cover.isClickable = false
            val activity = cover.context as? Activity
            if (activity != null && AeriAppEntry.isWebLink(activity.intent)) {
                parent.removeView(cover)
                AeriAppEntry.reveal(activity)
                return
            }
            if (!cover.isLaidOut || !cover.isAttachedToWindow || !ValueAnimator.areAnimatorsEnabled() ||
                activity?.isFinishing == true || activity?.isDestroyed == true) {
                parent.removeView(cover)
                return
            }
            cover.animate().alpha(0f).translationY(-AeriUi.dp(cover.context, 12).toFloat())
                .setDuration(160L).setInterpolator(PathInterpolator(0.2f, 0f, 0f, 1f))
                .withEndAction { parent.removeView(cover) }.start()
        }
    }

    enum class Action { FIND, SHARE, ZOOM_IN, ZOOM_OUT, DESKTOP_SITE }

    data class PageOptions(
        val canFind: Boolean,
        val canShare: Boolean,
        val canPin: Boolean,
        val pinned: Boolean,
        val canTranslate: Boolean,
        val canSetSiteOptions: Boolean,
        val desktopSite: Boolean,
        val zoomPercent: Long?,
    )

    interface PageActions {
        fun siteSettingsDelegate(tab: Tab): SiteSettingsDelegate
        fun read(): PageOptions
        fun togglePin()
        fun run(action: Action)
    }

    interface OverviewActions {
        fun findTab(id: Int): Tab?
        fun favicon(tab: Tab): Bitmap?
        fun capture(tab: Tab, completed: Runnable?)
        fun loadThumbnail(id: Int, size: Size, result: Callback<Bitmap>)
        fun captureLive(tab: Tab, result: AeriPageCapture.Result)
        fun evaluatePageScript(tab: Tab, script: String, result: JavaScriptCallback)
        fun openAiTab(url: String, parent: Tab?): Tab?
        fun defaultSearchUrl(tab: Tab, query: String): String?
        fun isDefaultSearchResult(tab: Tab, query: String): Boolean
        fun setAiPreview(tab: Tab, url: String?): Boolean
        fun isReaderPage(tab: Tab): Boolean
        fun openReaderMode(tab: Tab)
        fun setFoldBackdrop(shown: Boolean)
        fun liveBounds(): Rect?
        fun awaitBrowsingFrame(id: Int, result: Runnable)
        fun pageColorChanged(tab: Tab, sampledColor: Int)
        fun siteAppearanceColorChanged(tab: Tab, color: Int)
        fun showBrowsing()
        fun setSnackbarHost(view: ViewGroup?, bottomMargin: NonNullObservableSupplier<Int>)
        fun openDownloads()
    }

    private data class LivePreview(val url: GURL, val frame: AeriPageCapture.Frame)

    private val previews = object : LruCache<Int, LivePreview>(26 * 1024 * 1024) {
        override fun sizeOf(key: Int, value: LivePreview) = value.frame.bitmap.allocationByteCount
    }
    private val tinyPreviews = LruCache<Int, Bitmap>(4)
    private val swipePreviews = LruCache<Int, Pair<GURL, Bitmap>>(2)
    private val pendingSwipePreviews = mutableSetOf<Int>()
    private var swipeFrameWait: TabFrameWait? = null
    private var stackIds = emptyList<Int>()
    private var stackThumbnailsStarted = false
    private var shownBackgroundLinkTab: Int? = null
    private val ui = Handler(Looper.getMainLooper())
    private var openingOverview = false
    private var enteringFrame: AeriPageCapture.Frame? = null
    private var enteringFloatingBar: AeriPageCapture.Frame? = null
    private var readySignaled = false
    private var pendingNewSearch: BrowserMode? = null
    private var overview: AeriTabOverview? = null
    private var tabsRequested = restoredOverview
    data class Suggestion(val label: String, val value: String, val icon: Bitmap?, val isQuery: Boolean)

    fun interface SuggestionResults {
        fun update(query: String, autocomplete: List<Suggestion>, history: List<Suggestion>, isFinal: Boolean)
    }

    interface SuggestionSession {
        fun update(query: String)
        fun loadFavicon(url: GURL, sizePx: Int, onMiss: Runnable, result: Callback<Bitmap>)
        fun close()
    }

    interface SearchActions {
        fun navigate(query: String, newTab: Boolean, mode: BrowserMode, eventTime: Long): Boolean
        fun bookmarks(query: String): List<Suggestion>
        fun loadPins(result: Callback<List<Suggestion>>)
        fun createSuggestions(mode: BrowserMode, results: SuggestionResults): SuggestionSession?
        fun isIncognitoAvailable(): Boolean
        fun canRecognizeSpeech(): Boolean
        fun recognizeSpeech(result: Callback<String>): Boolean
    }

    private var search: AeriSearch? = null
    private var settings: AeriSettings? = null
    private var bookmarkLibrary: AeriBookmarkLibrary? = null
    private var searchOrigin: BrowserController.BrowserTabId? = null
    private var searchMode: BrowserMode? = null
    private var switchingSearchMode = false
    private var privateMode = false
    private var destroyRequested = false
    private val context = container.context
    private val preferences = AeriPreferences(context)
    private val bookmarks by lazy { AeriBookmarks(context) }
    private val spaces by lazy { AeriTabSpaces(context, bookmarks) }
    private var closingSpace: Pair<String, BrowserController.BrowserTabId>? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val tabSwipe = AeriTabSwipe(
        activity, context, overviewActions::liveBounds,
        onDragStart = { observedTab?.let(::capturePreview) },
        destination = ::adjacentPage,
        preview = ::swipePreview,
        select = ::selectFromSwipe,
    )
    private val row = tabSwipe.bar
    private val classicBarSlide = AeriBarSlide { progress ->
        // Keep the toolbar's viewport reservation while the real controls slide.
        visibilityController?.setCompositedViewSuppressed(progress > 0f)
        row.translationY = maxOf(row.height, heightPx) * progress
        row.visibility = if (progress < 1f) View.VISIBLE else View.INVISIBLE
    }
    private val tabs = AeriTabStack(context, {
        if (usingFloatingBar) AeriUi.color(context, AeriUi.GROUP) else getBackgroundColor()
    }, ::showTabs)
    private val add = AeriUi.button(context, Icon.PLUS, R.string.aeri_new_tab, AeriUi.PILL) { startNewTab() }
    private val info = AeriUi.button(context, Icon.UP, R.string.aeri_page_info) { showPageInfo() }
    private val floatingBar by lazy { AeriFloatingBar(activity, row, tabs, add, info, ::editCurrentAddress) }
    private var usingFloatingBar = false
    private var pageFullscreen = false
    private var floatingPageUrl: GURL? = null
    private val updatePrompt = AeriUpdatePrompt(activity, scope) {
        readySignaled && !destroyRequested && rawState()?.mode == BrowserMode.REGULAR &&
            pendingSetupStep == null && pendingShare == null && pendingNewSearch == null &&
            settings == null && overview == null && !openingOverview && bookmarkLibrary == null &&
            search == null && pageInfo == null && shareSheet == null && sheets.currentSheetContent == null &&
            !pageFullscreen && !barFolded && elementZap == null && !omniboxFocused.get()
    }
    private val updateFocusListener = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
        if (focused) updatePrompt.schedule()
    }
    private var pageInfo: AeriPageInfo? = null
    private var shareSheet: AeriModalSheet? = null
    private var pendingShare: String? = null
    private var pendingSetupStep = restoredSetupStep
    private var barFolded = false
    private var contextMenu: AeriLinkMenu? = null
    private val contextMenuVisibility = AeriLinkMenu.VisibilityListener { menu, showing ->
        if (showing) {
            contextMenu = menu
            renderAiSwitch()
        } else if (contextMenu === menu) {
            contextMenu = null
            // A menu action can hand off to a preview sheet in the same frame.
            row.postOnAnimation { if (!destroyRequested) renderAiSwitch() }
        }
    }
    private var switchingAiMode = false
    private var aiModeCover: View? = null
    private val aiSwitch = AeriAiSwitch(activity, { if (usingFloatingBar) floatingBar.addressSurface else row }, ::selectAiMode)
    private val pinch = AeriPinch(
        activity,
        bounds = {
            if (overview == null && search == null && pageInfo == null && settings == null &&
                siteSettings == null && summaryTab() != null
            ) overviewActions.liveBounds() else null
        },
        atMinimumZoom = {
            val contents = summaryTab()?.webContents
            val coordinates = contents?.let(RenderCoordinates::fromWebContents)
            coordinates != null && coordinates.minPageScaleFactor > 0f &&
                coordinates.pageScaleFactor <= coordinates.minPageScaleFactor + 0.001f
        },
        capture = { result ->
            summaryTab()?.let { tab -> overviewActions.captureLive(tab, result) }
        },
        captureBar = ::captureFoldBar,
        summarize = ::summarizePage,
        onBarHidden = ::setBarFolded,
    )
    private val progress = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
        isIndeterminate = true
        indeterminateTintList = ColorStateList.valueOf(AeriUi.MUTED)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = View.GONE
    }
    private val chatAccount = AeriChatAccountUi(activity, scope)
    private val reader = AeriReader(context)
    private val sitePolicy by lazy { AeriSitePolicy.get(context) }
    private val elementRules by lazy { AeriElementRules(context) }
    private var elementZap: AeriElementZap? = null
    private var siteAppearanceSheet: AeriSiteAppearanceSheet? = null
    private var previewSiteAppearance: Pair<Tab, AeriSiteAppearance>? = null
    private var siteSettings: AeriSiteSettings? = null
    private var stopObservingFilters: (() -> Unit)? = null
    private val translator = AeriTranslate(activity, visibleTab::get)
    private val readerShortcut by lazy { AeriUi.button(context, Icon.SETTINGS, R.string.aeri_reader_appearance) {
        visibleTab.get()?.takeIf(overviewActions::isReaderPage)?.let(::showReaderAppearance)
    }.apply { outlineProvider = null } }
    private val readerHeaderInset = dp(24)
    private val readerShortcutLayerDelegate = lazy { FrameLayout(context).apply {
        addView(readerShortcut, FrameLayout.LayoutParams(MATCH_PARENT, dp(AeriUi.TARGET), Gravity.TOP)
            .apply { topMargin = readerHeaderInset })
    } }
    private val readerShortcutLayer by readerShortcutLayerDelegate
    private var readerContents: WebContents? = null
    private var readerGestures: GestureListenerManager? = null
    private val readerScroll = object : GestureStateListener() {
        override fun onScrollOffsetOrExtentChanged(scrollOffsetY: Int, scrollExtentY: Int) {
            positionReaderShortcut(scrollOffsetY)
        }

        override fun onDestroyed() {
            readerContents = null
            readerGestures = null
        }
    }
    private val sheetObserver = object : BottomSheetObserver {
        override fun onSheetContentChanged(newContent: BottomSheetContent?) {
            renderAiSwitch()
            updatePrompt.schedule()
        }
    }
    private val captureCurrent = Runnable {
        if (activity.window.decorView.windowVisibility == View.VISIBLE) {
            observedTab?.takeUnless { it.isHidden }?.let { capturePreview(it) }
        }
    }
    private val tabObserver = object : TabObserver {
        override fun onFaviconUpdated(tab: Tab, icon: Bitmap?, iconUrl: GURL?) = renderStack()

        override fun onDidStartNavigationInPrimaryMainFrame(tab: Tab, navigationHandle: NavigationHandle) {
            if (!navigationHandle.isSameDocument) {
                reader.dismissMenu()
                previewSiteAppearance = null
                siteAppearanceSheet?.dismiss(animate = false)
                elementZap?.dismiss()
            }
        }

        override fun onDidFinishNavigationInPrimaryMainFrame(tab: Tab, navigation: NavigationHandle) {
            if (!navigation.hasCommitted()) return
            // The new document may need to clear the previous site's native Dark override.
            applySiteAppearance(tab)
        }

        override fun onPageLoadFinished(tab: Tab, url: GURL) {
            applyReaderAppearance(tab)
            applySiteAppearance(tab, refresh = true)
            scheduleCapture()
        }
        override fun onUrlUpdated(tab: Tab) {
            elementZap?.dismiss()
            pinch.onPageChanged()
            siteSettings?.dismiss()
            siteAppearanceSheet?.dismiss(animate = false)
            translator.dismiss()
            if (usingFloatingBar && floatingPageUrl != tab.url) floatingBar.reset()
            applyBarBehavior()
            renderStack()
            renderAiSwitch()
        }
        override fun onContentChanged(tab: Tab) {
            if (AeriAiTabs.forTab(tab) != null) previews.remove(tab.id)
            if (tab === observedTab) AeriAiTabs.bindPageActions(tab, ::unfoldSummary, ::openConversations)
            renderAiSwitch()
            scheduleCapture()
        }
        override fun didFirstVisuallyNonEmptyPaint(tab: Tab) = scheduleCapture()
        override fun onBackgroundColorChanged(tab: Tab, color: Int) {
            // An older preview's sampled header no longer describes this page. Let the
            // status bar use the renderer's new color without copying the viewport again.
            overviewActions.pageColorChanged(tab, Color.TRANSPARENT)
            if (tab === visibleTab.get() && supportsSiteAppearance(tab)) {
                val site = sitePolicy.site(tab.url, tab.isOffTheRecord) ?: return
                if (usesRendererAppearanceColor(siteAppearance(tab, site))) {
                    updateSiteAppearanceColor(tab, color)
                }
            }
        }
    }
    private var observedTab: Tab? = null
    private var appearanceRequest = 0L
    private val onVisibleTabChanged = Callback<Tab?> { tab ->
        if (tab !== observedTab) {
            reader.dismissMenu()
            elementZap?.dismiss()
            pinch.onPageChanged()
            AeriAiTabs.bindPageActions(observedTab, null, null)
            siteSettings?.dismiss()
            siteAppearanceSheet?.dismiss(animate = false)
            translator.dismiss()
        }
        observedTab?.removeObserver(tabObserver)
        observedTab = tab
        tab?.let {
            it.addObserver(tabObserver)
            AeriAiTabs.bindPageActions(it, ::unfoldSummary, ::openConversations)
            applyReaderAppearance(it)
            applySiteAppearance(it)
        }
        applyBarBehavior()
        renderStack()
        scheduleCapture()
        updateVisibility()
        refreshSpacePreview()
    }
    private val onOmniboxFocusChanged = Callback<Boolean> {
        activeState()?.let(::renderScreen)
        updateVisibility()
    }
    private var visibilityController: BottomControlsVisibilityController? = null
    private var isVisible = false
    private var isDockedBarVisible = false

    val heightPx = dp(AeriUi.STRIP_HEIGHT)

    init {
        AeriUi.setDictationAction(add, ::startDictation)
        row.addView(tabs)
        row.addView(add)
        row.addView(progress, FrameLayout.LayoutParams(MATCH_PARENT, dp(2), Gravity.TOP))
        attachClassicBar()
        container.visibility = View.GONE
    }

    private fun attachClassicBar() {
        row.setPadding(0, 0, 0, 0)
        row.setBackgroundColor(getBackgroundColor())
        tabs.layoutParams = FrameLayout.LayoutParams(dp(60), MATCH_PARENT,
            Gravity.START or Gravity.CENTER_VERTICAL).apply { marginStart = dp(AeriUi.MARGIN) }
        tabs.background = AeriUi.ripple(context, Color.TRANSPARENT, 26)
        add.layoutParams = FrameLayout.LayoutParams(dp(80), dp(AeriUi.TARGET), Gravity.CENTER)
        info.setImageDrawable(AeriUi.icon(context, Icon.UP))
        row.addView(info, FrameLayout.LayoutParams(dp(AeriUi.TARGET), dp(AeriUi.TARGET),
            Gravity.END or Gravity.CENTER_VERTICAL).apply { marginEnd = dp(AeriUi.MARGIN) })
        container.addView(row, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }

    override fun initializeWithNative(
        visibilityController: BottomControlsVisibilityController,
        onModelTokenChange: Callback<Any>,
    ) {
        stopObservingFilters = AeriAdBlock.get(context).observe {
            observedTab?.let(::applySiteAppearance)
        }
        this.visibilityController = visibilityController
        visibilityController.setBottomControlsHeight(heightPx)
        activity.window.decorView.setTag(R.id.aeri_context_menu_visibility_listener, contextMenuVisibility)
        AeriAppEntry.setExternalLinkHandler(activity, Runnable(::showExternalBrowsing))
        activity.window.decorView.viewTreeObserver.addOnWindowFocusChangeListener(updateFocusListener)
        sheets.addObserver(sheetObserver)
        visibleTab.addSyncObserver(onVisibleTabChanged)
        onVisibleTabChanged.onResult(visibleTab.get())
        omniboxFocused.addSyncObserver(onOmniboxFocusChanged)
        scope.launch {
            controller.state.collect { raw ->
                if (raw is BrowserState.Ready) {
                    if (keepSpaceAfterClose(raw)) return@collect
                    if (raw.mode == BrowserMode.REGULAR) spaces.update(raw, raw.tabs.toSet())
                    val incognito = raw.mode == BrowserMode.INCOGNITO
                    if (privateMode != incognito) {
                        privateMode = incognito
                        AeriUi.coverUnfocusedWindow(activity, activity.window, incognito)
                        floatingBar.setPrivateMode(incognito)
                        applyAppearance()
                    }
                    val state = inSpace(raw)
                    if (raw.activePage?.tabId in raw.newTabIds && state.tabs.isNotEmpty()) {
                        val target = state.tabs.last()
                        if (controller.selectTab(target) == BrowserController.BrowserCommandResult.SUBMITTED) return@collect
                    }
                    val activePage = state.activePage
                    if (!switchingSearchMode && search?.isSubmitting == false &&
                        (searchOrigin != activePage?.tabId || searchMode != state.mode)
                    ) {
                        search?.dismiss()
                    }
                    if (activePage == null) pageInfo?.dismiss()
                    else pageInfo?.render(activePage)
                    updateProgress()
                    renderScreen(state)
                    renderStack()
                    if (!readySignaled) {
                        readySignaled = true
                        updateVisibility()
                        onReady.run()
                        ui.post {
                            if (!destroyRequested) {
                                renderStack()
                                prefetchSwipePreviews()
                                showPendingEntry()
                            }
                        }
                    } else prefetchSwipePreviews()
                }
                updateVisibility()
                onModelTokenChange.onResult(raw)
            }
        }
    }

    override fun destroy() {
        destroyRequested = true
        AeriAppEntry.setExternalLinkHandler(activity, null)
        AeriUi.coverUnfocusedWindow(activity, activity.window, false)
        val decor = activity.window.decorView
        decor.viewTreeObserver.removeOnWindowFocusChangeListener(updateFocusListener)
        updatePrompt.destroy()
        if (decor.getTag(R.id.aeri_context_menu_visibility_listener) === contextMenuVisibility) {
            decor.setTag(R.id.aeri_context_menu_visibility_listener, null)
        }
        classicBarSlide.move(covered = false, animate = false)
        ui.removeCallbacksAndMessages(null)
        previews.evictAll()
        tinyPreviews.evictAll()
        swipePreviews.evictAll()
        pendingSwipePreviews.clear()
        swipeFrameWait?.cancel()
        tabSwipe.clear()
        chatAccount.dismiss()
        scope.cancel()
        elementZap?.dismiss()
        translator.dismiss()
        shareSheet?.dismiss(animate = false)
        siteAppearanceSheet?.dismiss(animate = false)
        siteSettings?.dismiss()
        stopObservingFilters?.invoke()
        stopObservingFilters = null
        search?.dismiss(animate = false)
        search = null
        settings?.dismiss()
        settings = null
        bookmarkLibrary?.closeNow()
        bookmarkLibrary = null
        pinch.clear()
        aiSwitch.destroy()
        sheets.removeObserver(sheetObserver)
        observeReaderScroll(null)
        reader.dismissMenu()
        if (readerShortcutLayerDelegate.isInitialized()) {
            (readerShortcutLayer.parent as? ViewGroup)?.removeView(readerShortcutLayer)
        }
        clearAiModeCover()
        overview?.dismiss()
        overview = null
        pageInfo?.dismiss(animate = false)
        pageInfo = null
        visibleTab.removeObserver(onVisibleTabChanged)
        omniboxFocused.removeObserver(onOmniboxFocusChanged)
        AeriAiTabs.bindPageActions(observedTab, null, null)
        observedTab?.removeObserver(tabObserver)
        observedTab = null
        if (usingFloatingBar) floatingBar.detach()
        container.removeView(row)
        visibilityController = null
    }

    override fun getScrollBehavior(): Int =
        if (barVisibility() == BarVisibility.FIXED) LayerScrollBehavior.NEVER_SCROLL_OFF
        else LayerScrollBehavior.DEFAULT_SCROLL_OFF

    private fun barVisibility(): BarVisibility {
        val site = visibleTab.get()?.let { sitePolicy.site(it.url, it.isOffTheRecord) }
        val preference = preferences.barVisibility
        return when (sitePolicy.bottomBar(site)) {
            AeriSitePolicy.BottomBar.BROWSER_DEFAULT -> preference
            AeriSitePolicy.BottomBar.ALWAYS_VISIBLE -> BarVisibility.FIXED
            AeriSitePolicy.BottomBar.COLLAPSE -> when {
                preference != BarVisibility.FIXED -> preference
                usingFloatingBar -> BarVisibility.ADDRESS_PILL
                else -> BarVisibility.HIDDEN
            }
        }
    }

    private fun applyBarBehavior() {
        val floating = preferences.barStyle == BarStyle.FLOATING
        if (usingFloatingBar != floating) {
            usingFloatingBar = floating
            tabSwipe.acceptEmptySpace = !floating
            if (floating) {
                classicBarSlide.move(covered = false, animate = false)
                row.background = null
                info.setImageDrawable(AeriUi.icon(context, Icon.MORE))
                floatingBar.attach()
            } else {
                floatingBar.detach()
                attachClassicBar()
            }
            updateProgress()
            renderStack()
        }
        updateVisibility()
        onBarBehaviorChanged.run()
    }

    fun setPageFullscreen(fullscreen: Boolean) {
        pageFullscreen = fullscreen
        renderBottomBar()
    }

    override fun getBackgroundColor(): Int = AeriUi.barSurface(context, privateMode)

    override fun getHandleBackPressChangedSupplier() = ObservableSuppliers.alwaysFalse()

    fun isTabsRequested() = tabsRequested

    fun focusedTabId(): Int? = overview?.focusId() ?: restoredFocus

    private fun adjacentTabId(state: BrowserState.Ready, offset: Int): Int? {
        val current = state.activePage?.tabId ?: return null
        val currentIndex = state.tabs.indexOf(current)
        if (currentIndex < 0) return null
        return state.tabs.getOrNull(currentIndex + offset)?.value
    }

    private fun adjacentPage(offset: Int): AeriTabSwipe.Page? {
        if (destroyRequested || overview != null || openingOverview || search != null || pageInfo != null) {
            return null
        }
        val state = activeState() ?: return null
        val id = adjacentTabId(state, offset) ?: return null
        val tab = overviewActions.findTab(id) ?: return null
        if (UrlUtilities.isNtpUrl(tab.url)) return null
        return swipePage(tab)
    }

    private fun swipePage(tab: Tab): AeriTabSwipe.Page {
        val color = tab.backgroundColor.takeIf { Color.alpha(it) == 255 } ?: AeriUi.SURFACE
        return AeriTabSwipe.Page(tab.id, color, overviewActions.favicon(tab))
    }

    private fun swipePreview(id: Int): Bitmap? = livePreview(id)?.frame?.bitmap
        ?: swipePreviews.get(id)?.takeIf { overviewActions.findTab(id)?.url == it.first }?.second

    private fun prefetchSwipePreviews() {
        val state = activeState() ?: return
        if (destroyRequested || state.mode == BrowserMode.INCOGNITO) return
        val viewport = overviewActions.liveBounds() ?: return
        val width = viewport.width().coerceAtMost(720)
        val size = Size(width, viewport.height() * width / viewport.width())
        for (offset in listOf(-1, 1)) {
            val id = adjacentTabId(state, offset) ?: continue
            val tab = overviewActions.findTab(id) ?: continue
            val url = tab.url
            if (tab.isNativePage || swipePreview(id) != null || !pendingSwipePreviews.add(id)) continue
            ui.postDelayed({ pendingSwipePreviews.remove(id) }, 1200L)
            overviewActions.loadThumbnail(id, size, Callback { bitmap ->
                pendingSwipePreviews.remove(id)
                if (destroyRequested || overviewActions.findTab(id)?.url != url) return@Callback
                swipePreviews.put(id, url to bitmap)
                tabSwipe.refresh(id)
            })
        }
    }

    private fun selectFromSwipe(id: Int, onPresented: Runnable): Boolean {
        if (destroyRequested || overview != null || search != null || pageInfo != null) return false
        val tab = overviewActions.findTab(id) ?: return false
        val wait = if (!tab.isNativePage && swipePreview(id) != null) TabFrameWait(tab, onPresented) else null
        swipeFrameWait = wait
        wait?.start()
        if (controller.selectTab(BrowserController.BrowserTabId(id)) !=
            BrowserController.BrowserCommandResult.SUBMITTED
        ) {
            wait?.cancel()
            return false
        }
        if (wait == null) overviewActions.awaitBrowsingFrame(id, onPresented)
        else wait.checkCurrentFrame()
        return true
    }

    /** Frozen tabs can present a blank compositor frame while their document restores. */
    private inner class TabFrameWait(private val tab: Tab, private val onPresented: Runnable, private val timeoutMs: Long = 2200L) : TabObserver {
        private var needsPaint = tab.isFrozen || tab.needsReload() || tab.isLoading
        private var active = true
        private val timeout = Runnable { finish() }

        fun start() {
            tab.addObserver(this)
            ui.postDelayed(timeout, timeoutMs)
        }

        fun checkCurrentFrame() {
            if (active && !needsPaint && !tab.isLoading) {
                overviewActions.awaitBrowsingFrame(tab.id, Runnable {
                    if (active && !needsPaint && !tab.isLoading) {
                        cancel()
                        onPresented.run()
                    }
                })
            }
        }

        override fun onRestoreStarted(tab: Tab) {
            needsPaint = true
        }

        override fun didFirstVisuallyNonEmptyPaint(tab: Tab) = finish()

        override fun onLoadStopped(tab: Tab, toDifferentDocument: Boolean) = finish()

        override fun onDestroyed(tab: Tab) {
            cancel()
            onPresented.run()
        }

        private fun finish() {
            if (!active) return
            cancel()
            overviewActions.awaitBrowsingFrame(tab.id, onPresented)
        }

        fun cancel() {
            active = false
            tab.removeObserver(this)
            ui.removeCallbacks(timeout)
            if (swipeFrameWait === this) swipeFrameWait = null
        }
    }

    private fun showTabs() {
        val state = activeState() ?: return
        if (overview != null || openingOverview || destroyRequested) return
        val source = visibleTab.get()
        if (source == null || source.isOffTheRecord || !ValueAnimator.areAnimatorsEnabled()) {
            openOverview(state, null)
            return
        }
        openingOverview = true
        val fallback = Runnable {
            if (openingOverview) openOverview(state, livePreview(source.id)?.frame)
        }
        ui.postDelayed(fallback, 120)
        overviewActions.captureLive(source) { frame ->
            if (destroyRequested || visibleTab.get() !== source) {
                openingOverview = false
                ui.removeCallbacks(fallback)
                return@captureLive
            }
            if (frame != null) {
                frame.bitmap.prepareToDraw()
                rememberPreview(source, frame)
            }
            if (openingOverview) {
                ui.removeCallbacks(fallback)
                openOverview(activeState() ?: state, frame ?: livePreview(source.id)?.frame)
            }
        }
    }

    private fun openOverview(state: BrowserState.Ready, frame: AeriPageCapture.Frame?) {
        openingOverview = false
        restoredFocus = state.activePage?.tabId?.value
        enteringFrame = frame
        enteringFloatingBar = if (usingFloatingBar && ValueAnimator.areAnimatorsEnabled()) {
            floatingBar.capture()
        } else null
        tabsRequested = true
        renderScreen(state)
        updateVisibility()
    }

    private fun canReuseNewTab(): Boolean {
        val raw = rawState() ?: return false
        val page = raw.activePage ?: return false
        return page.tabId in raw.newTabIds && !page.canGoBack &&
            (raw.mode == BrowserMode.INCOGNITO || spaces.spaceOf(page.tabId) == spaces.selected)
    }

    private fun renderScreen(state: BrowserState.Ready) {
        if (destroyRequested || activity.isFinishing || activity.isDestroyed) return
        if (bookmarkLibrary?.openingPage == true) return
        val screen = AeriScreen.resolve(state, tabsRequested)
        if (screen == AeriScreen.PAGE || omniboxFocused.get()) {
            overview?.let { current ->
                overview = null
                current.dismiss()
            }
            return
        }
        // A newly created dialog would cover the Search dialog and its keyboard.
        if (overview == null && search != null) return
        val current = overview ?: AeriTabOverview(
            activity, overviewActions, restoredFocus, enteringFrame, enteringFloatingBar,
            previewFor = { livePreview(it)?.frame?.bitmap },
            captureBar = ::captureOverviewBar,
            onCarouselReady = { id ->
                // Keep Chromium’s disk thumbnail for session restore. Do the second readback
                // after the shared page image has landed in the carousel.
                visibleTab.get()?.takeIf { it.id == id }?.let { tab ->
                    overviewActions.capture(tab, Runnable {
                        if (livePreview(id) == null) overview?.refreshThumbnail(id)
                    })
                }
            },
            onSearch = ::startNewTab,
            onDictate = ::startDictation,
            onBookmarks = { dragging -> showBookmarks(dragging = dragging) },
            onHistory = { openSettings(AeriSettings.Screen.HISTORY) },
            onConversations = ::openConversations,
            onReadLater = { openSettings(AeriSettings.Screen.READ_LATER) },
            onRecentlyClosed = { openSettings(AeriSettings.Screen.RECENTLY_CLOSED) },
            onDownloads = overviewActions::openDownloads,
            onSettings = { openSettings(AeriSettings.Screen.SETTINGS) },
            onCloseAll = ::closeVisibleTabs,
            privateModeAvailable = searchActions.isIncognitoAvailable(),
            onPrivateMode = { enter -> changeMode(if (enter) BrowserMode.INCOGNITO else BrowserMode.REGULAR) },
            onBack = ::closeOverview,
            onSelect = { id ->
                val selected = controller.selectTab(id) == BrowserController.BrowserCommandResult.SUBMITTED
                if (selected) overviewActions.showBrowsing()
                selected
            },
            onClose = ::closeOverviewTab,
            onDismissed = { dismissed ->
                if (overview === dismissed) {
                    restoredFocus = dismissed.focusId()
                    overview = null
                    updateVisibility()
                }
                dismissed.releaseCards()
            },
        ).also {
            overview = it
            restoredFocus = null
            enteringFrame = null
            enteringFloatingBar = null
            it.show()
        }
        val previous = current.previewTab
        current.render(state, screen == AeriScreen.EMPTY, spaces.selected)
        if (previous != current.previewTab) refreshSpacePreview()
    }

    private fun closeOverview() {
        tabsRequested = false
        openingOverview = false
        enteringFrame = null
        enteringFloatingBar = null
        overview?.let { current ->
            overview = null
            current.dismiss()
        }
        updateVisibility()
    }

    private fun showExternalBrowsing() {
        pendingNewSearch = null
        search?.dismiss(animate = false)
        pageInfo?.dismiss(animate = false)
        bookmarkLibrary?.closeNow()
        restoredFocus = null
        closeOverview()
        overviewActions.showBrowsing()
    }

    private fun changeMode(mode: BrowserMode): Boolean {
        if (mode == BrowserMode.INCOGNITO && !searchActions.isIncognitoAvailable()) return false
        return controller.selectMode(mode) == BrowserController.BrowserCommandResult.SUBMITTED
    }

    private fun changeSearchMode(mode: BrowserMode): Boolean {
        switchingSearchMode = true
        try {
            if (!changeMode(mode)) return false
            searchMode = mode
            searchOrigin = activeState()?.activePage?.tabId
            return true
        } finally {
            switchingSearchMode = false
        }
    }

    @SuppressLint("UseKtx") // The Chromium target exposes AndroidX Core without its KTX helpers.
    private fun captureStrip(): Bitmap? {
        if (row.width <= 0 || row.height <= 0 || !row.isShown) return null
        return Bitmap.createBitmap(row.width, row.height, Bitmap.Config.ARGB_8888).also {
            row.draw(Canvas(it))
        }
    }

    private fun captureOverviewBar(): AeriTabOverview.BarSnapshot? = if (usingFloatingBar) {
        floatingBar.capture()?.let { AeriTabOverview.BarSnapshot.Floating(it) }
    } else {
        AeriTabOverview.BarSnapshot.Docked(captureStrip())
    }

    private fun captureFoldBar(): AeriPageCapture.Frame? {
        if (usingFloatingBar) return floatingBar.capture()
        val bitmap = captureStrip() ?: return null
        val position = IntArray(2)
        row.getLocationOnScreen(position)
        return AeriPageCapture.Frame(bitmap, Rect(
            position[0], position[1], position[0] + bitmap.width, position[1] + bitmap.height))
    }

    private fun startNewTab() = showSearch(createTab = true)

    fun requestNewSearch(incognito: Boolean) {
        pendingNewSearch = if (incognito) BrowserMode.INCOGNITO else BrowserMode.REGULAR
        ui.post(::showPendingEntry)
    }

    fun receiveSharedText(text: String) {
        pendingShare = text.take(16_384)
        ui.post(::showPendingEntry)
    }

    @Suppress("DEPRECATION") // The int-flags overload works on the minimum Android version.
    fun offerFirstRunSetup() {
        if (setupStepToSave() != null) return
        val savedStep = preferences.setupStep
        if (savedStep == null) {
            if (preferences.setupCompleted) return
            val install = activity.packageManager.getPackageInfo(activity.packageName, 0)
            if (install.firstInstallTime != install.lastUpdateTime) return
        }
        pendingSetupStep = savedStep ?: 0
        ui.post(::showPendingEntry)
    }

    fun setupStepToSave(): Int? = settings?.setupStepForRestore() ?: pendingSetupStep

    private fun showPendingEntry() {
        if (!readySignaled || destroyRequested || activity.isFinishing || activity.isDestroyed) return
        pendingNewSearch?.let { mode ->
            pendingNewSearch = null
            if (mode == BrowserMode.INCOGNITO && !searchActions.isIncognitoAvailable()) return
            search?.dismiss(animate = false)
            showSearch(createTab = true, initialMode = mode)
            return
        }
        val shared = pendingShare
        if (shared != null) {
            pendingShare = null
            pendingSetupStep = null
            showSharedText(shared)
        } else if (settings == null) {
            val step = pendingSetupStep ?: return
            pendingSetupStep = null
            openSettings(AeriSettings.Screen.SETUP, step)
        }
    }

    private fun showSharedText(text: String) {
        search?.dismiss(animate = false)
        pageInfo?.dismiss(animate = false)
        shareSheet?.dismiss(animate = false)
        settings?.dismiss()
        val link = android.util.Patterns.WEB_URL.matcher(text).let { match ->
            var url: GURL? = null
            while (match.find() && url == null) {
                val candidate = GURL(match.group().trimEnd('.', ',', ';', ':', '!', '?'))
                if (candidate.isValid && UrlUtilities.isHttpOrHttps(candidate) && candidate.host.isNotEmpty()) {
                    url = candidate
                }
            }
            url
        }
        val sheet = AeriModalSheet(activity, R.string.aeri_share_into) {
            shareSheet = null
            renderAiSwitch()
        }
        val content = AeriUi.text(activity, 16f).apply {
            this.text = link?.host ?: text.trim().take(320)
            maxLines = 3
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(AeriUi.MARGIN), dp(12), dp(AeriUi.MARGIN), dp(12))
        }
        sheet.body.addView(content)
        fun action(icon: Icon, label: Int, activate: () -> Unit) {
            val button = AeriUi.text(activity, 16f).apply {
                setText(label)
                gravity = Gravity.CENTER_VERTICAL
                minHeight = dp(AeriUi.TARGET)
                setPaddingRelative(dp(AeriUi.MARGIN), 0, dp(AeriUi.MARGIN), 0)
                setCompoundDrawablesRelativeWithIntrinsicBounds(AeriUi.icon(activity, icon), null, null, null)
                compoundDrawablePadding = dp(14)
                background = AeriUi.ripple(activity, AeriUi.GROUP, 18)
                isFocusable = true
                setOnClickWithHaptic {
                    sheet.dismiss(animate = false)
                    activate()
                }
            }
            sheet.body.addView(button, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(6)
                marginStart = dp(AeriUi.MARGIN)
                marginEnd = dp(AeriUi.MARGIN)
            })
        }
        if (link == null) {
            action(Icon.SEARCH, R.string.aeri_share_search) {
                showSearch(createTab = true, initialMode = BrowserMode.REGULAR, prefill = text)
            }
        } else {
            fun open(mode: BrowserMode) {
                if (searchActions.navigate(link.spec, true, mode, SystemClock.uptimeMillis())) {
                    overviewActions.showBrowsing()
                    closeOverview()
                }
            }
            action(Icon.GLOBE, R.string.aeri_share_open) { open(BrowserMode.REGULAR) }
            if (searchActions.isIncognitoAvailable()) {
                action(Icon.EYES, R.string.aeri_share_private) { open(BrowserMode.INCOGNITO) }
            }
            action(Icon.PIN, R.string.aeri_pin) {
                searchActions.loadPins(Callback { pins ->
                    if (!destroyRequested && pins.none { it.value == link.spec }) {
                        val existing = preferences.orderedPins(pins)
                        val added = settingsActions.importPins(listOf(AeriSettingsActions.Pin(link.host, link.spec)))
                        if (added != null) preferences.pinOrder = existing.map { it.value } + added
                    }
                })
            }
        }
        shareSheet = sheet
        if (!sheet.show()) shareSheet = null
        renderAiSwitch()
    }

    private fun openConversations() {
        if (rawState()?.mode == BrowserMode.REGULAR) openSettings(AeriSettings.Screen.CONVERSATIONS)
    }

    private fun openSettings(screen: AeriSettings.Screen, setupStep: Int? = null) {
        if (settings != null || destroyRequested || activity.isFinishing || activity.isDestroyed) return
        val overlay = AeriSettings(
            activity, preferences, settingsActions, searchActions,
            showConversationHistory = rawState()?.mode == BrowserMode.REGULAR,
            conversationAction = ::conversationAction,
            openConversation = ::openSavedConversation,
            isChatGptSignedIn = { AeriChatAuth.isSignedIn(context) },
            chatGptAccountLabel = { AeriChatAuth.activeLabel(context) },
            onAiPreferenceChanged = { AeriAiTabs.refreshChatAccess() },
            onChatGptAccountAction = { connected, refresh ->
                chatAccount.manage(connected) {
                    AeriAiTabs.refreshChatAccess()
                    refresh()
                }
            },
            openPage = ::openSavedPage,
            openDownloads = overviewActions::openDownloads,
            showUpdate = { release, pending -> updatePrompt.show(release, pending) },
            onTabRestored = {
                overviewActions.showBrowsing()
                closeOverview()
            },
            onAppearanceChanged = ::applyAppearance,
            onBarBehaviorChanged = ::applyBarBehavior,
            onHiddenElementsChanged = { visibleTab.get()?.let { applySiteAppearance(it) } },
            onClosed = {
                settings = null
                AeriAiTabs.refreshChatAccess()
                renderAiSwitch()
                updatePrompt.schedule()
            },
        )
        settings = overlay
        renderAiSwitch()
        overlay.show(screen, setupStep)
    }

    private fun navigateSavedPage(url: String): Boolean =
        selectOpenPin(url, BrowserMode.REGULAR) ||
            searchActions.navigate(url, true, BrowserMode.REGULAR, SystemClock.uptimeMillis())

    private fun openSavedPage(url: String) {
        if (navigateSavedPage(url)) {
            overviewActions.showBrowsing()
            closeOverview()
        }
    }

    private fun liveConversation(id: String): Tab? {
        val state = rawState()?.takeIf { it.mode == BrowserMode.REGULAR } ?: return null
        val owners = AeriAiTabs.tabsForConversation(id)
        return state.tabs.asSequence().filter { it.value in owners }.mapNotNull { overviewActions.findTab(it.value) }
            .firstOrNull { tab ->
                val session = AeriAiTabs.forTab(tab)
                session != null && !tab.isOffTheRecord && !tab.isClosing && !tab.isDestroyed &&
                    (tab.url.spec == session.url || tab.nativePage?.host == AeriAiTabs.HOST ||
                        tab.url.spec == session.webUrl)
            }
    }

    private fun conversationAction(item: AeriAiHistory.Item): Int? {
        if (rawState()?.mode != BrowserMode.REGULAR) return null
        if (liveConversation(item.id) != null) return R.string.aeri_chat_return_to_tab
        val enabled = if (item.summary) preferences.summarizePages else preferences.searchForMe
        return R.string.aeri_chat_resume.takeIf {
            enabled && item.external && externalAiContext() != null && AeriChatAuth.isSignedIn(context)
        }
    }

    private fun openSavedConversation(talk: AeriAiHistory.Talk): Boolean {
        if (destroyRequested || rawState()?.mode != BrowserMode.REGULAR) return false
        liveConversation(talk.item.id)?.let { tab ->
            val id = BrowserController.BrowserTabId(tab.id)
            if (rawState()?.activePage?.tabId != id &&
                controller.selectTab(id) != BrowserController.BrowserCommandResult.SUBMITTED) return false
            spaces.select(spaces.spaceOf(id))
            val session = AeriAiTabs.forTab(tab) ?: return false
            if (tab.nativePage?.host != AeriAiTabs.HOST && tab.url.spec == session.webUrl &&
                !overviewActions.setAiPreview(tab, session.url)) return false
            overviewActions.showBrowsing()
            closeOverview()
            return true
        }
        val item = talk.item
        if (conversationAction(item) != R.string.aeri_chat_resume) return false
        val session = AeriAiTabs.Session(
            query = if (item.summary) null else item.title,
            article = if (item.summary) item.title else null,
            folded = null,
            externalContext = externalAiContext(),
        )
        if (!session.resume(talk)) {
            session.destroy()
            return false
        }
        return openAi(session, visibleTab.get()?.takeUnless { it.isOffTheRecord }) != null
    }

    private fun showBookmarks(draft: AeriBookmarks.Link? = null, dragging: Boolean = false): AeriBookmarkLibrary? {
        if (bookmarkLibrary != null || destroyRequested || activeState()?.mode != BrowserMode.REGULAR) return null
        bookmarks.addStarterBookmarks(activity)
        val library = AeriBookmarkLibrary(activity, bookmarks, settingsActions, searchActions, draft,
            initialSpace = spaces.selected,
            overview = overview.takeIf { draft == null },
            liveBounds = overviewActions::liveBounds,
            currentLink = {
                visibleTab.get()?.takeUnless { it.isOffTheRecord || it.isNativePage || it.isShowingErrorPage }
                    ?.let { AeriBookmarks.link(it.url.spec, it.title.orEmpty()) }
            },
            onSelectSpace = ::activateSpace,
            onRemoveSpace = { id ->
                rawState()?.takeIf { it.mode == BrowserMode.REGULAR }?.let { spaces.remove(id, it.tabs) }
                refreshSpaceLayout()
            },
            onMoveTab = { destination ->
                val tab = rawState()?.takeIf { it.mode == BrowserMode.REGULAR }?.activePage?.tabId
                if (tab == null) false else {
                    spaces.move(tab, destination)
                    spaces.select(destination)
                    refreshSpaceLayout()
                    true
                }
            },
            onNewTab = ::startNewTab,
            preparePage = { url, ready ->
                val accepted = if (url == null) visibleTab.get() != null else navigateSavedPage(url)
                if (accepted) {
                    overviewActions.showBrowsing()
                    val tab = visibleTab.get()
                    when {
                        tab == null -> ui.post { ready() }
                        url != null && (tab.isLoading || tab.isFrozen || tab.needsReload()) -> {
                            TabFrameWait(tab, Runnable(ready), 550L).apply { start(); checkCurrentFrame() }
                        }
                        else -> overviewActions.awaitBrowsingFrame(tab.id, Runnable(ready))
                    }
                }
                accepted
            },
            finishPage = ::closeOverview,
            updateBar = ::renderBottomBar,
        ) {
            bookmarkLibrary = null
            renderAiSwitch()
        }
        if (overview != null && draft == null) tabsRequested = true
        bookmarkLibrary = library
        renderAiSwitch()
        if (!library.show(dragging)) {
            bookmarkLibrary = null
            renderAiSwitch()
            return null
        }
        refreshSpacePreview()
        return library
    }

    private fun refreshSpacePreview() {
        val library = bookmarkLibrary ?: return
        val tab = visibleTab.get()?.takeUnless { it.isOffTheRecord || it.isNativePage }
        val cached = tab?.id?.let(::livePreview)
        library.setPreview(tab?.id, cached?.frame?.bitmap)
        if (tab != null && cached == null) {
            val url = tab.url
            overviewActions.captureLive(tab) { frame ->
                if (frame != null && bookmarkLibrary === library && visibleTab.get() === tab &&
                    url == tab.url && livePreview(tab.id) == null
                ) {
                    rememberPreview(tab, frame)
                }
            }
        }
    }

    private fun activateSpace(id: String) {
        val state = rawState()?.takeIf { it.mode == BrowserMode.REGULAR } ?: return
        if (spaces.selected == id) return
        closingSpace = null
        val tab = spaces.recentIn(id, state.tabs)
        spaces.select(id)
        val result = if (tab == null) controller.createTab(BrowserMode.REGULAR) else controller.selectTab(tab)
        if (result != BrowserController.BrowserCommandResult.SUBMITTED) {
            spaces.select(state.activePage?.tabId?.let(spaces::spaceOf) ?: AeriBookmarks.HOME_ID)
            refreshSpaceLayout()
        }
    }

    private fun refreshSpaceLayout() {
        activeState()?.let(::renderScreen)
        renderStack()
        updateVisibility()
        refreshSpacePreview()
    }

    private fun closeOverviewTab(id: BrowserController.BrowserTabId) {
        val state = activeState()
        val raw = rawState()
        val keep = state?.mode == BrowserMode.REGULAR && state.tabs.singleOrNull() == id &&
            (raw?.tabs?.size ?: 0) > 1
        if (keep) closingSpace = spaces.selected to id
        if (controller.closeTab(id) != BrowserController.BrowserCommandResult.SUBMITTED && keep) closingSpace = null
    }

    private fun closeVisibleTabs() {
        val state = activeState() ?: return
        val raw = rawState() ?: return
        if (state.mode != BrowserMode.REGULAR || bookmarks.spaces().size == 1) {
            controller.closeAllTabs()
            return
        }
        if (raw.tabs.size > state.tabs.size) {
            closingSpace = state.activePage?.tabId?.let { spaces.selected to it }
        }
        if (controller.closeTabs(state.tabs) != BrowserController.BrowserCommandResult.SUBMITTED) closingSpace = null
    }

    private fun keepSpaceAfterClose(raw: BrowserState.Ready): Boolean {
        val pending = closingSpace ?: return false
        if (raw.activePage?.tabId == pending.second) return false
        closingSpace = null
        if (raw.mode != BrowserMode.REGULAR) return false
        if (pending.second in raw.tabs || raw.activePage?.tabId?.let(spaces::spaceOf) == pending.first) return false
        spaces.select(pending.first)
        val next = spaces.recentIn(pending.first, raw.tabs)
        return (if (next == null) controller.createTab(BrowserMode.REGULAR) else controller.selectTab(next)) ==
            BrowserController.BrowserCommandResult.SUBMITTED
    }

    private fun applyAppearance() {
        val pill = AeriUi.barPill(context, privateMode)
        if (usingFloatingBar) {
            floatingBar.applyAppearance()
            tabs.background = AeriUi.ripple(context,
                if (privateMode) AeriUi.barSurface(context, true) else AeriUi.GROUP, 24)
        } else {
            row.setBackgroundColor(getBackgroundColor())
        }
        add.background = AeriUi.ripple(context, pill, 26)
        add.imageTintList = ColorStateList.valueOf(
            if (privateMode) AeriUi.INCOGNITO_ICON else AeriUi.onPill(context),
        )
        tabs.invalidate()
        overview?.applyAppearance()
        applyBarBehavior()
    }

    private fun startDictation(): Boolean {
        if (activeState()?.mode != BrowserMode.REGULAR || search != null || destroyRequested ||
            !searchActions.canRecognizeSpeech()
        ) return false
        showSearch(createTab = true, dictate = true)
        return true
    }

    @JvmOverloads
    fun editCurrentAddress(prefill: String? = null) = showSearch(createTab = false, prefill = prefill)

    fun showMenu() {
        val state = activeState() ?: return
        if (overview != null || state.activePage == null) {
            openSettings(AeriSettings.Screen.SETTINGS)
        } else {
            showPageInfo()
        }
    }

    fun openInternalPage(destination: AeriInternalPages.Destination) {
        openInternalPage(destination, null)
    }

    private fun openInternalPage(destination: AeriInternalPages.Destination, mode: BrowserMode?) {
        when (destination) {
            AeriInternalPages.Destination.DOWNLOADS -> overviewActions.openDownloads()
            AeriInternalPages.Destination.HISTORY -> openSettings(AeriSettings.Screen.HISTORY)
            AeriInternalPages.Destination.PINS -> showBookmarks()
            AeriInternalPages.Destination.SETTINGS -> openSettings(AeriSettings.Screen.SETTINGS)
            AeriInternalPages.Destination.NEW_TAB -> showSearch(createTab = true, initialMode = mode)
            AeriInternalPages.Destination.UNAVAILABLE -> openSettings(AeriSettings.Screen.UNAVAILABLE)
        }
    }

    private fun showSearch(
        createTab: Boolean, dictate: Boolean = false, initialMode: BrowserMode? = null, prefill: String? = null,
    ) {
        if (search != null || destroyRequested || activity.isFinishing || activity.isDestroyed) return
        if (initialMode != null && !changeMode(initialMode)) return
        val state = activeState() ?: return
        val page = state.activePage
        val reuseTab = (!createTab && page != null) || canReuseNewTab()
        if (createTab && !reuseTab && overview == null) {
            visibleTab.get()?.takeUnless { it.isOffTheRecord || it.isNativePage }?.let {
                capturePreview(it)
                overviewActions.capture(it, null)
            }
        }
        searchOrigin = page?.tabId
        searchMode = state.mode
        var pendingInternalPage: Pair<AeriInternalPages.Destination, BrowserMode>? = null
        val initialText = prefill ?: if (createTab || page == null) "" else page.url
        val overlay = AeriSearch(
            activity,
            initialText,
            initialMode ?: state.mode,
            searchActions,
            onModeChanged = ::changeSearchMode,
            querySuggestions = { query, mode, autocomplete, history ->
                suggestions(query, mode, autocomplete, history)
            },
            submit = { query, eventTime, pinned, mode, complete ->
                val destination = AeriInternalPages.forAddress(query)
                if (destination != null) {
                    pendingInternalPage = destination to mode
                    complete(true)
                } else {
                    fun navigate(): Boolean {
                        val accepted = (pinned && selectOpenPin(query, mode)) ||
                            searchActions.navigate(query, !reuseTab || state.mode != mode, mode, eventTime)
                        if (accepted) {
                            overviewActions.showBrowsing()
                            closeOverview()
                        }
                        return accepted
                    }
                    val source = visibleTab.get()?.takeIf { it.isUserInteractable }
                    if (!pinned && mode == BrowserMode.REGULAR &&
                        AeriAppLinkPrompt.showForAddress(activity, source, query, Runnable { navigate() })
                    ) {
                        complete(true)
                    } else {
                        val accepted = navigate()
                        val tabId = visibleTab.get()?.id.takeIf { accepted }
                        if (tabId == null) complete(accepted)
                        else overviewActions.awaitBrowsingFrame(tabId, Runnable { complete(true) })
                    }
                }
            },
            research = if (preferences.searchForMe) ::research else null,
            onClosed = { closed ->
                if (search === closed) search = null
                activeState()?.let(::renderScreen)
                renderAiSwitch()
                pendingInternalPage?.let { (destination, mode) ->
                    if (!destroyRequested && !activity.isFinishing && !activity.isDestroyed) {
                        openInternalPage(destination, mode)
                    }
                }
            },
        )
        search = overlay
        renderAiSwitch()
        overlay.show(dictate)
    }

    private fun selectOpenPin(url: String, mode: BrowserMode): Boolean {
        val state = activeState()?.takeIf { it.mode == mode } ?: return false
        val ids = listOfNotNull(state.activePage?.tabId) + state.tabs.asReversed()
        val match = ids.firstOrNull { id ->
            val tab = overviewActions.findTab(id.value)
            tab != null && !tab.isClosing && (tab.url.spec == url || tab.originalUrl.spec == url)
        } ?: return false
        return match == state.activePage?.tabId ||
            controller.selectTab(match) == BrowserController.BrowserCommandResult.SUBMITTED
    }

    private fun suggestions(
        query: String,
        mode: BrowserMode,
        autocomplete: List<Suggestion>,
        history: List<Suggestion>,
    ): List<Suggestion> {
        val state = activeState() ?: return emptyList()
        val offTheRecord = mode == BrowserMode.INCOGNITO
        if (query.isEmpty() && offTheRecord) return emptyList()
        if (query.isEmpty() && history.isNotEmpty()) return history.distinctBy(Suggestion::value)
        val ids = if (state.mode == mode) listOfNotNull(state.activePage?.tabId) + state.tabs.asReversed()
            else emptyList()
        val openTabs = ids.asSequence().distinct().mapNotNull { id ->
            val tab = overviewActions.findTab(id.value) ?: return@mapNotNull null
            val url = tab.url
            if (!UrlUtilities.isHttpOrHttps(url)) return@mapNotNull null
            val title = tab.title.ifBlank { url.host }
            if (!title.contains(query, ignoreCase = true) &&
                !url.spec.contains(query, ignoreCase = true)
            ) return@mapNotNull null
            Suggestion(title, url.spec, overviewActions.favicon(tab), isQuery = false)
        }
        val savedPages = if (offTheRecord || query.isEmpty()) emptySequence()
            else (bookmarks.matching(query, 6).map { Suggestion(it.title, it.url, null, false) } +
                searchActions.bookmarks(query)).asSequence()
        val typed = if (query.isEmpty()) emptySequence() else sequenceOf(
            Suggestion(query, query, null, isQuery = !UrlUtilities.isHttpOrHttps(GURL(query))),
        )
        return (typed + autocomplete.asSequence() + history.asSequence() + openTabs + savedPages)
            .distinctBy(Suggestion::value).toList()
    }

    private fun showPageInfo() {
        val page = activeState()?.activePage ?: return
        if (pageInfo != null) return
        val tab = visibleTab.get()
        val reading = tab != null && overviewActions.isReaderPage(tab)
        val contents = tab?.takeIf {
            !reading && !it.isNativePage && UrlUtilities.isHttpOrHttps(it.url)
        }?.webContents
        val readArticle = tab?.takeIf { !it.isNativePage && UrlUtilities.isHttpOrHttps(it.url) }
            ?.let { original -> { overviewActions.openReaderMode(original) } }
        val sheet = AeriPageInfo(context, sheets, controller, page, pageActions, ::editCurrentAddress,
            { openSettings(AeriSettings.Screen.BLOCKING) },
            openSiteSettings = { tab?.let(::showSiteSettings) },
            openTranslate = tab?.takeIf(translator::canTranslate)?.let { original ->
                { translator.show(original) }
            },
            summarize = summaryTab()?.let { { summarizePage(null) } },
            readArticle = readArticle,
            readingList = tab?.takeIf { !it.isOffTheRecord && !it.isNativePage && !it.isShowingErrorPage }
                ?.let { AeriReadingList(context) },
            addBookmark = tab?.takeIf { !it.isOffTheRecord && !it.isNativePage && !it.isShowingErrorPage }
                ?.let { { link -> showBookmarks(link) } },
            openSiteAppearance = tab?.takeIf(::supportsSiteAppearance)
                ?.let { current -> { showSiteAppearance(current) } },
            zapElement = tab?.takeIf { contents != null && !it.isShowingErrorPage }
                ?.let { current -> { showElementZap(current) } },
            readerAppearance = tab?.takeIf { reading }?.let { article ->
                { showReaderAppearance(article) }
            },
            exitReader = if (reading && page.canGoBack) ({ controller.goBack() }) else null,
            blockingPaused = contents != null && AeriAdBlockBridge.isBlockingPaused(contents),
            reloadWithoutBlocking = contents?.takeIf(AeriAdBlockBridge::canReloadWithoutBlocking)
                ?.takeIf { AeriAdBlock.get(context).enabled }?.let { original ->
                    {
                        if (visibleTab.get()?.webContents === original) {
                            AeriAdBlockBridge.reloadWithoutBlocking(original)
                        }
                    }
                },
        ) {
            if (pageInfo === it) pageInfo = null
            renderAiSwitch()
        }
        pageInfo = sheet
        renderAiSwitch()
        sheets.requestShowContent(sheet, /* animate= */ true)
    }

    private fun showSiteSettings(tab: Tab) {
        if (siteSettings != null || tab !== visibleTab.get() || activity.isFinishing || activity.isDestroyed) return
        val site = sitePolicy.site(tab.url, tab.isOffTheRecord) ?: return
        val sheet = AeriSiteSettings(activity, sheets, tab, site, sitePolicy, AeriAdBlock.get(context), elementRules,
            siteSettingsDelegate = pageActions.siteSettingsDelegate(tab),
            isCurrent = { visibleTab.get() === tab && tab.url.origin.spec == site.origin && !tab.isDestroyed },
            openSiteAppearance = if (supportsSiteAppearance(tab)) ({ showSiteAppearance(tab) }) else null,
            appearanceChanged = { applySiteAppearance(tab) },
            barChanged = ::applyBarBehavior,
            onClose = { siteSettings = null; renderAiSwitch() },
        )
        siteSettings = sheet
        if (!sheets.requestShowContent(sheet, /* animate= */ true)) {
            sheet.dismiss()
            siteSettings = null
        }
        renderAiSwitch()
    }

    private fun showElementZap(tab: Tab) {
        if (elementZap != null || tab !== visibleTab.get()) return
        val url = tab.url
        val contents = tab.webContents ?: return
        val site = sitePolicy.site(url, tab.isOffTheRecord) ?: return
        val overlay = AeriElementZap(activity, tab, site, elementRules, overviewActions,
            isCurrent = {
                !destroyRequested && tab === visibleTab.get() && !tab.isDestroyed && tab.url == url &&
                    tab.webContents === contents && !contents.isDestroyed
            },
            applyRules = { applySiteAppearance(tab, showSavedElements = true) },
            onClose = { elementZap = null; renderAiSwitch() },
        )
        elementZap = overlay
        if (!overlay.show()) elementZap = null
        renderAiSwitch()
    }

    private fun supportsSiteAppearance(tab: Tab): Boolean =
        !tab.isDestroyed && !tab.isNativePage && !tab.isShowingErrorPage &&
            UrlUtilities.isHttpOrHttps(tab.url) && !overviewActions.isReaderPage(tab) &&
            tab.webContents?.isDestroyed == false

    private fun showSiteAppearance(tab: Tab) {
        if (siteAppearanceSheet != null || tab !== visibleTab.get() || !supportsSiteAppearance(tab)) return
        val site = sitePolicy.site(tab.url, tab.isOffTheRecord) ?: return
        val contents = tab.webContents
        val initial = sitePolicy.appearance(site)
        fun isCurrent() = !destroyRequested && tab === visibleTab.get() && supportsSiteAppearance(tab) &&
            tab.webContents === contents && tab.url.origin.spec == site.origin

        val sheet = AeriSiteAppearanceSheet(
            activity, tab.url.host, initial,
            preview = { draft ->
                if (isCurrent()) {
                    val previous = previewSiteAppearance?.second ?: initial
                    previewSiteAppearance = tab to draft
                    if (previous.base != draft.base) {
                        applySiteAppearance(tab)
                    } else {
                        val script = AeriDocumentAppearance.appearanceScript(
                            site.origin.trimEnd('/'), draft, context,
                        )
                        applyDocumentAppearance(tab, draft, script)
                    }
                }
            },
            save = { if (isCurrent()) sitePolicy.setAppearance(site, it) },
            onClose = {
                siteAppearanceSheet = null
                previewSiteAppearance = null
                if (isCurrent()) applySiteAppearance(tab)
                renderAiSwitch()
            },
        )
        siteAppearanceSheet = sheet
        if (!sheet.show()) siteAppearanceSheet = null
        renderAiSwitch()
    }

    private fun updateSiteColorScheme(contents: WebContents, url: GURL, base: AeriSiteAppearance.Base) {
        WebContentsThemeClient.setAeriColorScheme(
            contents, url.origin.takeUnless { base == AeriSiteAppearance.Base.ORIGINAL },
            base == AeriSiteAppearance.Base.DARK,
        )
    }

    private fun siteAppearance(tab: Tab, site: AeriSitePolicy.Site) =
        previewSiteAppearance?.takeIf { it.first === tab }?.second ?: sitePolicy.appearance(site)

    private fun usesRendererAppearanceColor(appearance: AeriSiteAppearance) =
        appearance.base == AeriSiteAppearance.Base.DARK && appearance.tint(context) == null

    private fun applySiteAppearance(tab: Tab, showSavedElements: Boolean = false, refresh: Boolean = false) {
        if (tab !== visibleTab.get() || tab.isDestroyed) return
        val site = sitePolicy.site(tab.url, tab.isOffTheRecord)
        val appearance = if (site != null && supportsSiteAppearance(tab)) {
            siteAppearance(tab, site)
        } else {
            AeriSiteAppearance.DEFAULT
        }
        val contents = tab.webContents?.takeUnless { it.isDestroyed } ?: return
        updateSiteColorScheme(contents, tab.url, appearance.base)
        if (site == null || tab.isNativePage) return
        val night = sitePolicy.enabled(site, AeriSitePolicy.Option.NIGHT_SHADE) &&
            appearance.base == AeriSiteAppearance.Base.ORIGINAL
        val paused = AeriAdBlockBridge.isBlockingPaused(contents)
        val notices = !paused && sitePolicy.enabled(site, AeriSitePolicy.Option.COOKIE_NOTICES)
        val ads = !paused && sitePolicy.enabled(site, AeriSitePolicy.Option.ADS)
        val selectors = if (notices) AeriAdBlock.get(context).cookieSelectors(tab.url) else emptyList()
        val adUpdate = AeriAdBlockBridge.takeAdCosmeticUpdate(contents, tab.url.spec,
            ads && supportsSiteAppearance(tab))
        val hidden = if (!paused || showSavedElements) elementRules.selectors(site) else emptyList()
        val script = AeriDocumentAppearance.script(
            site.origin.trimEnd('/'), night, selectors, adUpdate, hidden, appearance, context, refresh,
        )
        applyDocumentAppearance(tab, appearance, script)
    }

    private fun applyDocumentAppearance(tab: Tab, appearance: AeriSiteAppearance, script: String) {
        val request = ++appearanceRequest
        val url = tab.url
        val contents = tab.webContents
        val rendererColor = usesRendererAppearanceColor(appearance)
        overviewActions.evaluatePageScript(tab, script) { result ->
            if (request != appearanceRequest || destroyRequested || tab !== visibleTab.get() ||
                tab.isDestroyed || tab.url != url || tab.webContents !== contents
            ) return@evaluatePageScript
            val color = if (rendererColor) tab.backgroundColor else
                result.toIntOrNull()?.takeIf { it in 0..0xffffff }?.or(Color.BLACK) ?: Color.TRANSPARENT
            updateSiteAppearanceColor(tab, color)
        }
    }

    private fun updateSiteAppearanceColor(tab: Tab, color: Int) {
        overviewActions.siteAppearanceColorChanged(tab, color)
        siteAppearanceSheet?.syncStatusBarIcons()
    }

    private fun showReaderAppearance(tab: Tab) {
        if (tab !== visibleTab.get() || !overviewActions.isReaderPage(tab)) return
        reader.showMenu(readerShortcut, activity.window.decorView, { applyReaderAppearance(tab) },
            if (activeState()?.activePage?.canGoBack == true) ({ controller.goBack() }) else null)
    }

    private fun applyReaderAppearance(tab: Tab) {
        if (tab !== visibleTab.get() || !overviewActions.isReaderPage(tab)) return
        overviewActions.evaluatePageScript(tab, reader.appearanceScript()) { _ -> }
        overviewActions.pageColorChanged(tab, reader.pageColor())
        readerShortcut.imageTintList = ColorStateList.valueOf(reader.textColor())
    }

    fun onPinchTouch(event: MotionEvent): Boolean {
        if (destroyRequested) return false
        if (usingFloatingBar) floatingBar.onPageTouch(event, overviewActions::liveBounds)
        return preferences.summarizePages && pinch.onTouch(event)
    }

    private fun summaryTab() = visibleTab.get()?.takeIf { tab ->
        preferences.summarizePages && !tab.isOffTheRecord && !tab.isNativePage && !tab.isDestroyed &&
            !tab.isShowingErrorPage && UrlUtilities.isHttpOrHttps(tab.url) && tab.webContents != null &&
            (preferences.aiProvider != AeriPreferences.AiProvider.CHATGPT || AeriChatContext.canSharePage(tab.url.spec))
    }

    private fun summarizePage(frame: AeriFoldPreview.Preview?) {
        val tab = summaryTab() ?: run {
            frame?.presented?.invoke()
            return
        }
        val url = tab.url
        scope.launch {
            val text = articleText(tab)
            if (visibleTab.get() !== tab || tab.url != url || !preferences.summarizePages) {
                frame?.presented?.invoke()
                return@launch
            }
            val bitmap = livePreview(tab.id)?.frame?.bitmap ?: if (frame == null) {
                withTimeoutOrNull(400L) {
                    suspendCancellableCoroutine { result ->
                        overviewActions.captureLive(tab) { image ->
                            if (result.isActive) result.resume(image?.bitmap)
                        }
                    }
                }
            } else null
            if (visibleTab.get() !== tab || tab.url != url) {
                frame?.presented?.invoke()
                return@launch
            }
            val preview = frame ?: bitmap?.let { AeriFoldPreview.Preview(it) }
            val source = AeriAiTabs.SummarySource(tab.id, url)
            val session = AeriAiTabs.Session(null, tab.title, preview, source, externalAiContext())
            if (openAi(session, tab) != null) {
                session.start(text?.takeIf { it.length >= 100 }?.let { AeriAi.Evidence(tab.title, it) })
            } else frame?.presented?.invoke()
        }
    }

    private fun unfoldSummary(exit: AeriAiTabs.SummaryExit) {
        if (destroyRequested || !ValueAnimator.areAnimatorsEnabled()) return
        val source = overviewActions.findTab(exit.source.tabId) ?: return
        if (source.isDestroyed || source.isClosing || source.url != exit.source.url) return
        val viewport = overviewActions.liveBounds() ?: return
        pinch.unfold(AeriPageCapture.Frame(exit.bitmap, viewport), exit.card, exit.outgoing) { reveal ->
            if (source === visibleTab.get() && !source.isDestroyed && source.url == exit.source.url) {
                overviewActions.awaitBrowsingFrame(source.id, reveal)
            } else {
                reveal.run()
            }
        }
    }

    private suspend fun articleText(tab: Tab): String? {
        val url = tab.url
        return withTimeoutOrNull(3500L) {
            suspendCancellableCoroutine { result ->
                overviewActions.evaluatePageScript(
                    tab,
                    """
                    (() => {
                      const main = document.querySelector('article, main, [role="main"]') || document.body;
                      if (!main) return '';
                      const excluded = 'script, style, noscript, template, svg, nav, form, dialog, input, ' +
                          'textarea, select, iframe, [role="textbox"], [role="dialog"], [hidden], ' +
                          '[aria-hidden="true"], [inert], [contenteditable]';
                      if (main.closest(excluded)) return '';
                      let visited = 0;
                      const nodes = document.createTreeWalker(main, NodeFilter.SHOW_ELEMENT | NodeFilter.SHOW_TEXT, {
                        acceptNode(node) {
                          if (++visited > 6000) return NodeFilter.FILTER_REJECT;
                          if (node.nodeType !== Node.ELEMENT_NODE) return NodeFilter.FILTER_ACCEPT;
                          if (node.matches(excluded)) return NodeFilter.FILTER_REJECT;
                          const style = getComputedStyle(node);
                          return style.display === 'none' || style.visibility !== 'visible' || style.opacity === '0'
                              ? NodeFilter.FILTER_REJECT : NodeFilter.FILTER_ACCEPT;
                        }
                      });
                      let text = '';
                      for (let node; visited < 6000 && text.length < 8500 && (node = nodes.nextNode());) {
                        if (node.nodeType === Node.TEXT_NODE) text += node.nodeValue.replace(/\s+/g, ' ');
                        else if (node.matches('p, li, h1, h2, h3, h4, blockquote, br')) text += '\n';
                      }
                      return text.trim().slice(0, 8500);
                    })();
                    """.trimIndent(),
                ) { value ->
                    if (result.isActive) {
                        val text = if (tab.url == url && visibleTab.get() === tab) {
                            runCatching { JSONTokener(value).nextValue() as? String }.getOrNull()
                        } else null
                        result.resume(text)
                    }
                }
            }
        }
    }

    private fun externalAiContext() = context.applicationContext.takeIf {
        preferences.aiProvider == AeriPreferences.AiProvider.CHATGPT
    }

    private fun research(query: String, complete: (Boolean) -> Unit) {
        if (!preferences.searchForMe) {
            complete(false)
            return
        }
        val external = externalAiContext()
        val session = AeriAiTabs.Session(query, null, null, externalContext = external)
        val tab = openAi(session, visibleTab.get()?.takeUnless { it.isOffTheRecord })
        if (tab == null) {
            complete(false)
            return
        }
        session.start(null)
        scope.launch {
            val presented = withTimeoutOrNull(3000) { session.awaitPresentation() } == true
            if (!presented && !tab.isDestroyed && !tab.isClosing) {
                controller.closeTab(BrowserController.BrowserTabId(tab.id))
            }
            complete(presented)
        }
    }

    private fun openAi(session: AeriAiTabs.Session, parent: Tab?): Tab? {
        if (destroyRequested || activity.isFinishing || activity.isDestroyed) {
            session.destroy()
            return null
        }
        val tab = AeriAiTabs.open(session) { url -> overviewActions.openAiTab(url, parent) } ?: return null
        overviewActions.showBrowsing()
        closeOverview()
        return tab
    }

    private fun selectAiMode(web: Boolean) {
        val tab = visibleTab.get() ?: return
        val session = AeriAiTabs.forTab(tab) ?: return
        val query = session.query ?: return
        if (switchingAiMode || web == (tab.nativePage?.host != AeriAiTabs.HOST)) return
        val engine = if (!web || tab.url.spec != session.url) null
            else overviewActions.defaultSearchUrl(tab, query) ?: return
        switchingAiMode = true
        overviewActions.captureLive(tab) { frame ->
            if (destroyRequested || visibleTab.get() !== tab) {
                switchingAiMode = false
                return@captureLive
            }
            clearAiModeCover()
            if (frame != null && ValueAnimator.areAnimatorsEnabled()) coverAiMode(frame)
            when {
                engine != null -> {
                    session.webUrl = engine
                    tab.loadUrl(LoadUrlParams(engine, PageTransition.GENERATED).apply {
                        setShouldReplaceCurrentEntry(true)
                    })
                }
                web -> overviewActions.setAiPreview(tab, null)
                else -> overviewActions.setAiPreview(tab, session.url)
            }
            switchingAiMode = false
            renderAiSwitch()
            val cover = aiModeCover ?: return@captureLive
            overviewActions.awaitBrowsingFrame(tab.id, Runnable {
                cover.animate().alpha(0f).translationY(dp(if (web) -9 else 9).toFloat())
                    .setDuration(235L).setInterpolator(PathInterpolator(0.2f, 0f, 0f, 1f))
                    .withEndAction { if (aiModeCover === cover) clearAiModeCover() }.start()
            })
        }
    }

    private fun coverAiMode(frame: AeriPageCapture.Frame) {
        val decor = activity.window.decorView as ViewGroup
        val origin = IntArray(2)
        decor.getLocationOnScreen(origin)
        aiModeCover = ImageView(context).apply {
            setImageBitmap(frame.bitmap)
            scaleType = ImageView.ScaleType.FIT_XY
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            decor.addView(this, FrameLayout.LayoutParams(frame.bounds.width(), frame.bounds.height()).apply {
                leftMargin = frame.bounds.left - origin[0]
                topMargin = frame.bounds.top - origin[1]
            })
        }
    }

    private fun clearAiModeCover() {
        val cover = aiModeCover ?: return
        aiModeCover = null
        cover.animate().cancel()
        (cover.parent as? ViewGroup)?.removeView(cover)
    }

    private fun renderReaderShortcut() {
        val tab = visibleTab.get()
        val show = !destroyRequested && tab != null && overviewActions.isReaderPage(tab) &&
            isVisible && !tabsRequested && overview == null && !omniboxFocused.get() &&
            pageInfo == null && search == null && settings == null && sheets.currentSheetContent == null
        if (!show && !readerShortcutLayerDelegate.isInitialized()) return
        readerShortcutLayer.visibility = if (show) View.VISIBLE else View.GONE
        observeReaderScroll(tab?.webContents?.takeIf { show && !it.isDestroyed })
        if (!show || readerShortcutLayer.parent != null) return
        val stage = activity.window.decorView as ViewGroup
        val size = dp(AeriUi.TARGET)
        val params = FrameLayout.LayoutParams(size, size + readerHeaderInset, Gravity.TOP or Gravity.END)
        fun place(insets: WindowInsetsCompat?) {
            val types = WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            val safe = insets?.getInsetsIgnoringVisibility(types)
            val position = IntArray(2)
            stage.getLocationOnScreen(position)
            // The Chromium content root may have already consumed its status-bar inset.
            val visible = Rect()
            stage.getWindowVisibleDisplayFrame(visible)
            var screenTop = visible.top
            var left = safe?.left ?: 0
            var right = safe?.right ?: 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val metrics = activity.windowManager.currentWindowMetrics
                val windowInsets = WindowInsetsCompat.toWindowInsetsCompat(metrics.windowInsets)
                    .getInsetsIgnoringVisibility(types)
                screenTop = maxOf(screenTop, metrics.bounds.top + windowInsets.top)
                left = maxOf(left, windowInsets.left)
                right = maxOf(right, windowInsets.right)
            }
            val top = maxOf(safe?.top ?: 0, screenTop - position[1])
            val side = if (stage.layoutDirection == View.LAYOUT_DIRECTION_RTL) left else right
            val end = side + dp(28)
            if (params.topMargin != top || params.marginEnd != end) {
                params.topMargin = top
                params.marginEnd = end
                if (readerShortcutLayer.parent != null) readerShortcutLayer.layoutParams = params
            }
        }
        place(ViewCompat.getRootWindowInsets(stage))
        ViewCompat.setOnApplyWindowInsetsListener(readerShortcutLayer) { _, insets ->
            place(insets)
            insets
        }
        stage.addView(readerShortcutLayer, params)
        ViewCompat.requestApplyInsets(readerShortcutLayer)
    }

    private fun observeReaderScroll(contents: WebContents?) {
        if (contents !== readerContents) {
            readerGestures?.removeListener(readerScroll)
            readerContents = contents
            readerGestures = contents?.let(GestureListenerManager::fromWebContents)
            readerGestures?.addListener(readerScroll, RootScrollOffsetUpdateFrequency.ALL_UPDATES)
        }
        val offset = contents?.let(RenderCoordinates::fromWebContents)?.scrollYPixInt ?: 0
        positionReaderShortcut(offset)
    }

    private fun positionReaderShortcut(offset: Int) {
        if (!readerShortcutLayerDelegate.isInitialized()) return
        val scrolled = offset.coerceAtLeast(0)
        val height = readerHeaderInset + dp(AeriUi.TARGET)
        readerShortcut.translationY = -scrolled.coerceAtMost(height).toFloat()
        readerShortcut.visibility = if (scrolled < height) View.VISIBLE else View.INVISIBLE
    }

    private fun renderAiSwitch() {
        renderBottomBar()
        renderReaderShortcut()
        val tab = visibleTab.get()
        val session = tab?.let(AeriAiTabs::forTab)
        val query = session?.query
        val panel = if (destroyRequested) null else AeriAiTabs.panelFor(tab)
        if (destroyRequested || tab == null || session == null || query == null ||
            !isVisible || barFolded || tabsRequested || overview != null || omniboxFocused.get() ||
            pageInfo != null || siteSettings != null || siteAppearanceSheet != null ||
            search != null || settings != null || elementZap != null
        ) {
            aiSwitch.show(null, panel = panel)
            return
        }
        val web = tab.nativePage?.host != AeriAiTabs.HOST
        val searchUrl = overviewActions.defaultSearchUrl(tab, query)
        aiSwitch.show(web.takeIf { !web || tab.url.spec == searchUrl || tab.url.spec == session.webUrl ||
            overviewActions.isDefaultSearchResult(tab, query) }, webAvailable = searchUrl != null, panel = panel)
    }

    private fun setBarFolded(hidden: Boolean) {
        barFolded = hidden
        overviewActions.setFoldBackdrop(hidden)
        renderAiSwitch()
    }

    private fun renderStack() {
        val state = activeState() ?: return
        val current = state.activePage?.tabId?.value ?: return
        val backgroundLinkTab = state.lastBackgroundLinkTab?.value
        val newBackgroundLink = backgroundLinkTab != null &&
            backgroundLinkTab != shownBackgroundLinkTab && backgroundLinkTab != current
        if (backgroundLinkTab != null) shownBackgroundLinkTab = backgroundLinkTab
        val back = backgroundLinkTab?.takeUnless { it == current }
            ?: state.tabs.lastOrNull { it.value != current }?.value
        val visibleIds = listOfNotNull(current, back)
        val changed = stackIds != visibleIds
        stackIds = visibleIds
        val tab = observedTab?.takeIf { it.id == current }
        val newTab = tab != null && UrlUtilities.isNtpUrl(tab.url)
        val favicon = if (newTab) null else tab?.let(overviewActions::favicon)
        if (usingFloatingBar && tab != null) {
            floatingPageUrl = tab.url
            val label = if (newTab) context.getString(R.string.aeri_new_tab)
                else tab.url.host.ifBlank { tab.title.ifBlank { tab.url.scheme } }
            floatingBar.setPage(label, favicon)
            if (newBackgroundLink) floatingBar.revealForNewTab()
        }
        tabs.show(
            current,
            back,
            stackPreview(current),
            back?.let(::stackPreview),
            favicon,
            newBackgroundLink,
        )
        if (readySignaled && (changed || !stackThumbnailsStarted) && state.mode != BrowserMode.INCOGNITO) {
            stackThumbnailsStarted = true
            visibleIds.filter { livePreview(it) == null && tinyPreviews.get(it) == null }
                .forEach { id ->
                    val url = overviewActions.findTab(id)?.url ?: return@forEach
                    if (UrlUtilities.isNtpUrl(url)) return@forEach
                    overviewActions.loadThumbnail(id, Size(dp(32), dp(48)), Callback { bitmap ->
                        if (destroyRequested || id !in stackIds || overviewActions.findTab(id)?.url != url) return@Callback
                        tinyPreviews.put(id, bitmap)
                        renderStack()
                    })
                }
        }
    }

    private fun stackPreview(id: Int): Bitmap? {
        val tab = overviewActions.findTab(id) ?: return null
        if (UrlUtilities.isNtpUrl(tab.url)) return null
        return livePreview(id)?.frame?.bitmap ?: tinyPreviews.get(id)
    }

    private fun livePreview(id: Int): LivePreview? {
        val preview = previews.get(id) ?: return null
        return preview.takeIf { overviewActions.findTab(id)?.url == preview.url }
    }

    private fun scheduleCapture() {
        ui.removeCallbacks(captureCurrent)
        if (!destroyRequested) ui.postDelayed(captureCurrent, 240)
    }

    private fun capturePreview(tab: Tab) {
        if (destroyRequested || tab.isOffTheRecord ||
            (tab.isNativePage && tab.nativePage?.host != AeriAiTabs.HOST)) return
        val url = tab.url
        overviewActions.captureLive(tab) { frame ->
            if (destroyRequested || tab.isDestroyed || tab.url != url) return@captureLive
            if (frame != null) {
                rememberPreview(tab, frame)
                overview?.refreshThumbnail(tab.id)
            } else if (tab === observedTab) {
                overviewActions.pageColorChanged(tab, Color.TRANSPARENT)
            }
        }
    }

    @SuppressLint("UseKtx") // The Chromium target exposes AndroidX Core without its KTX helpers.
    private fun rememberPreview(tab: Tab, frame: AeriPageCapture.Frame) {
        previews.put(tab.id, LivePreview(tab.url, frame))
        tabSwipe.refresh(tab.id)
        if (tab === observedTab) {
            val bitmap = frame.bitmap
            if (!tab.isNativePage && visibleTab.get() === tab) bookmarkLibrary?.setPreview(tab.id, bitmap)
            // The horizontal margins near the top usually belong to the page header.
            val left = bitmap.getPixel(bitmap.width / 40, bitmap.height / 160)
            val right = bitmap.getPixel(bitmap.width - bitmap.width / 40 - 1, bitmap.height / 160)
            val color = if (left == right && Color.alpha(left) == 255) left else Color.TRANSPARENT
            overviewActions.pageColorChanged(tab, color)
        }
        renderStack()
    }

    private fun updateVisibility() {
        // Keep the live viewport at the same size underneath the shared tab transition.
        isVisible = activeState()?.activePage != null && visibleTab.get() != null &&
            !omniboxFocused.get()
        val docked = isVisible && !usingFloatingBar
        if (docked != isDockedBarVisible) {
            isDockedBarVisible = docked
            container.visibility = if (docked) View.VISIBLE else View.GONE
            visibilityController?.setBottomControlsVisible(docked)
        }
        renderAiSwitch()
        updatePrompt.schedule()
    }

    private fun renderBottomBar() {
        val sheet = sheets.currentSheetContent
        val barSheet = sheet is AeriPageSheet || sheet is AeriPopupStyle.BarCoveringSheet
        val covered = barFolded || contextMenu != null || search != null || pageInfo != null || siteSettings != null ||
            bookmarkLibrary?.coversLivePage == true || elementZap != null || barSheet
        val animateCover = !barFolded && !destroyRequested
        if (!usingFloatingBar) {
            row.importantForAccessibility = if (covered) {
                View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            } else {
                View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
            }
            classicBarSlide.move(covered, animateCover && isDockedBarVisible)
            return
        }
        // The overview draws a copy above its page transition. The live bar stays behind
        // the dialog for the initial frame and for the handoff back to the activity.
        val shown = isVisible && !pageFullscreen && !destroyRequested &&
            settings == null &&
            (sheet == null || barSheet)
        val tab = visibleTab.get()
        floatingBar.observe(tab?.takeUnless { it.isNativePage }?.webContents, barVisibility())
        floatingBar.show(shown, covered, animateCover)
    }

    private fun updateProgress() {
        progress.visibility = if (!usingFloatingBar && activeState()?.activePage?.isLoading == true) {
            View.VISIBLE
        } else View.GONE
    }

    private fun rawState() = controller.state.value as? BrowserState.Ready

    private fun inSpace(state: BrowserState.Ready): BrowserState.Ready {
        val selected = if (state.mode == BrowserMode.REGULAR) spaces.selected else null
        fun visible(id: BrowserController.BrowserTabId) = id !in state.newTabIds &&
            (selected == null || spaces.spaceOf(id) == selected)
        val tabs = state.tabs.filter(::visible)
        return state.copy(
            tabs = tabs,
            overviewTabs = state.overviewTabs.filter(::visible),
            activePage = state.activePage?.takeIf { it.tabId in tabs },
            lastBackgroundLinkTab = state.lastBackgroundLinkTab?.takeIf { it in tabs },
        )
    }

    private fun activeState() = rawState()?.let(::inSpace)

    private fun dp(size: Int) = AeriUi.dp(context, size)
}
