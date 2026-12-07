// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.chromium.base.Callback
import org.chromium.base.ThreadUtils
import org.chromium.base.lifetime.Destroyable
import org.chromium.chrome.browser.aeri.BrowserController.ActivePage
import org.chromium.chrome.browser.aeri.BrowserController.BrowserCommandResult
import org.chromium.chrome.browser.aeri.BrowserController.BrowserMode
import org.chromium.chrome.browser.aeri.BrowserController.BrowserState
import org.chromium.chrome.browser.aeri.BrowserController.BrowserTabId
import org.chromium.chrome.browser.tab.CurrentTabObserver
import org.chromium.chrome.browser.tab.Tab
import org.chromium.chrome.browser.tab.TabLaunchType
import org.chromium.chrome.browser.tab.TabObserver
import org.chromium.chrome.browser.tab.TabSelectionType
import org.chromium.chrome.browser.tabmodel.TabClosureParams
import org.chromium.chrome.browser.tabmodel.TabCreatorManager
import org.chromium.chrome.browser.tabmodel.TabList
import org.chromium.chrome.browser.tabmodel.TabModel
import org.chromium.chrome.browser.tabmodel.TabModelSelector
import org.chromium.chrome.browser.tabmodel.TabModelSelectorObserver
import org.chromium.chrome.browser.tabmodel.TabModelSelectorTabModelObserver
import org.chromium.components.embedder_support.util.UrlUtilities
import org.chromium.content_public.browser.NavigationHandle

/** Publishes the selected model and tab without keeping a second tab model. */
class ChromiumBrowserController(
    private val selector: TabModelSelector,
    private val tabCreators: TabCreatorManager,
) : BrowserController, Destroyable {
    private val handler = ThreadUtils.getUiThreadHandler()
    private val mutableState = MutableStateFlow<BrowserState>(BrowserState.Starting)
    override val state = mutableState.asStateFlow()

    private var destroyed = false
    private var updatePosted = false
    private var lastBackgroundLinkTab: BrowserTabId? = null
    private val update = Runnable {
        updatePosted = false
        publishState()
    }
    private val onModelChanged = Callback<TabModel> { requestUpdate() }
    private val selectorObserver = object : TabModelSelectorObserver {
        override fun onTabStateInitialized() = requestUpdate()
    }
    private val tabObserver = object : TabObserver {
        override fun onUrlUpdated(tab: Tab) = requestUpdate()

        override fun onTitleUpdated(tab: Tab) = requestUpdate()

        override fun onContentChanged(tab: Tab) = requestUpdate()

        override fun onClosingStateChanged(tab: Tab, closing: Boolean) = requestUpdate()

        override fun onDestroyed(tab: Tab) = requestUpdate()

        override fun onLoadStarted(tab: Tab, toDifferentDocument: Boolean) = requestUpdate()

        override fun onLoadStopped(tab: Tab, toDifferentDocument: Boolean) = requestUpdate()

        override fun onDidFinishNavigationInPrimaryMainFrame(
            tab: Tab,
            navigation: NavigationHandle,
        ) = requestUpdate()
    }
    private val modelObserver: TabModelSelectorTabModelObserver
    private val currentTabObserver: CurrentTabObserver

    init {
        ThreadUtils.assertOnUiThread()
        modelObserver = object : TabModelSelectorTabModelObserver(selector) {
            override fun onRegistrationComplete() = requestUpdate()

            override fun didAddTab(
                tab: Tab,
                type: Int,
                creationState: Int,
                markedForSelection: Boolean,
            ) {
                if (type == TabLaunchType.FROM_LONGPRESS_BACKGROUND && !markedForSelection) {
                    lastBackgroundLinkTab = BrowserTabId(tab.id)
                }
                requestUpdate()
            }

            override fun didMoveTab(tab: Tab, newIndex: Int, curIndex: Int) = requestUpdate()

            override fun tabRemoved(tab: Tab) = requestUpdate()

            override fun didRemoveTabForClosure(tab: Tab) = requestUpdate()

            override fun tabClosureUndone(tab: Tab) = requestUpdate()
        }
        currentTabObserver = CurrentTabObserver(
            selector.currentTabSupplier, tabObserver, Callback { requestUpdate() },
        )
        currentTabObserver.triggerWithCurrentTab()
        selector.addObserver(selectorObserver)
        selector.currentTabModelSupplier.addSyncObserver(onModelChanged)
        publishState()
    }

    override fun createTab(mode: BrowserMode) = withModel {
        tabCreators.getTabCreator(mode == BrowserMode.INCOGNITO)
            .launchNtp(TabLaunchType.FROM_CHROME_UI)
        BrowserCommandResult.SUBMITTED
    }

    override fun selectMode(mode: BrowserMode) = withModel { current ->
        val incognito = mode == BrowserMode.INCOGNITO
        if (current.isOffTheRecord != incognito) {
            if (incognito) closePrivateSession()
            selector.selectModel(incognito)
            publishState()
        }
        BrowserCommandResult.SUBMITTED
    }

    fun findTab(id: Int): Tab? =
        readyModel()?.let { (it.getTabById(id) ?: selector.getTabById(id)).available() }

    override fun selectTab(id: BrowserTabId) = withModel { current ->
        val model = tabModelFor(current, id) ?: return@withModel BrowserCommandResult.TAB_UNAVAILABLE
        val tab = model.getTabById(id.value).available()
            ?: return@withModel BrowserCommandResult.TAB_UNAVAILABLE
        val index = model.indexOf(tab)
        if (index == TabList.INVALID_TAB_INDEX) {
            return@withModel BrowserCommandResult.TAB_UNAVAILABLE
        }
        if (model !== current) selector.selectModel(model.isOffTheRecord)
        model.setIndex(index, TabSelectionType.FROM_USER)
        BrowserCommandResult.SUBMITTED
    }

    override fun closeTab(id: BrowserTabId) = withModel { current ->
        val model = tabModelFor(current, id) ?: return@withModel BrowserCommandResult.TAB_UNAVAILABLE
        val tab = model.getTabById(id.value).available()
            ?: return@withModel BrowserCommandResult.TAB_UNAVAILABLE
        val closure = TabClosureParams.closeTab(tab)
            .allowUndo(!model.isOffTheRecord && selector.totalTabCount != 1)
            .build()
        model.tabRemover.closeTabs(closure, /* allowDialog= */ true)
        BrowserCommandResult.SUBMITTED
    }

    private fun tabModelFor(current: TabModel, id: BrowserTabId): TabModel? =
        if (current.getTabById(id.value) != null) current else selector.getModelForTabId(id.value)

    override fun closeTabs(ids: List<BrowserTabId>) = withModel { current ->
        val tabs = ids.distinct().mapNotNull { current.getTabById(it.value).available() }
        if (tabs.isEmpty()) return@withModel BrowserCommandResult.TAB_UNAVAILABLE
        val keep = !current.isOffTheRecord
        current.tabRemover.closeTabs(
            TabClosureParams.closeTabs(tabs).allowUndo(keep).saveToTabRestoreService(keep).build(),
            /* allowDialog= */ true,
        )
        BrowserCommandResult.SUBMITTED
    }

    override fun closeAllTabs() = withModel { model ->
        if (tabIds(model).isEmpty()) return@withModel BrowserCommandResult.TAB_UNAVAILABLE
        model.tabRemover.closeTabs(
            TabClosureParams.closeAllTabs().allowUndo(!model.isOffTheRecord)
                .saveToTabRestoreService(!model.isOffTheRecord).build(),
            /* allowDialog= */ true,
        )
        BrowserCommandResult.SUBMITTED
    }

    private fun closePrivateSession() {
        val model = selector.getModel(/* incognito= */ true)
        if (tabIds(model).isEmpty()) return
        model.tabRemover.closeTabs(
            TabClosureParams.closeAllTabs().allowUndo(false).saveToTabRestoreService(false).build(),
            /* allowDialog= */ false,
        )
    }

    override fun goBack() = withActiveTab(Tab::canGoBack, Tab::goBack)

    override fun goForward() = withActiveTab(Tab::canGoForward, Tab::goForward)

    override fun reload() = withActiveTab(
        { it.nativePage != null || it.webContents?.isDestroyed == false },
        Tab::reload,
    )

    override fun stopLoading() = withActiveTab(
        { it.isLoading && it.webContents?.isDestroyed == false },
        Tab::stopLoading,
    )

    override fun destroy() {
        ThreadUtils.assertOnUiThread()
        if (destroyed) return
        destroyed = true
        handler.removeCallbacks(update)
        currentTabObserver.destroy()
        modelObserver.destroy()
        selector.currentTabModelSupplier.removeObserver(onModelChanged)
        selector.removeObserver(selectorObserver)
        mutableState.value = BrowserState.Closed
    }

    private fun requestUpdate() {
        if (destroyed || updatePosted) return
        // Some observers run inside the tab model mutation. Read after it has returned.
        updatePosted = true
        handler.post(update)
    }

    private fun publishState() {
        val model = readyModel() ?: return
        val mode = if (model.isOffTheRecord) BrowserMode.INCOGNITO else BrowserMode.REGULAR
        if (mode == BrowserMode.REGULAR && (mutableState.value as? BrowserState.Ready)?.mode == BrowserMode.INCOGNITO) {
            // External intents and Chromium controls can also change the selected model.
            closePrivateSession()
        }
        val placeholders = mutableSetOf<BrowserTabId>()
        val tabs = tabIds(model, placeholders)
        val activePage = model.currentTabSupplier.get().available()?.let { tab ->
            val id = BrowserTabId(tab.id)
            if (id !in tabs) return@let null
            ActivePage(
                id,
                tab.url.validSpecOrEmpty,
                tab.title,
                tab.isLoading,
                tab.canGoBack(),
                tab.canGoForward(),
            )
        }
        mutableState.value = BrowserState.Ready(
            mode, tabs, activePage, lastBackgroundLinkTab = lastBackgroundLinkTab?.takeIf { it in tabs },
            newTabIds = placeholders,
        )
    }

    private fun tabIds(model: TabModel, placeholders: MutableSet<BrowserTabId>? = null): List<BrowserTabId> = buildList {
        for (index in 0 until model.count) {
            val tab = model.getTabAt(index).available() ?: continue
            val id = BrowserTabId(tab.id)
            add(id)
            if (placeholders != null && UrlUtilities.isNtpUrl(tab.url)) placeholders.add(id)
        }
    }

    private fun readyModel(): TabModel? =
        if (!destroyed && selector.isTabStateInitialized) selector.currentTabModelSupplier.get()
        else null

    private fun Tab?.available(): Tab? = this?.takeUnless { it.isDestroyed || it.isClosing }

    private inline fun withModel(command: (TabModel) -> BrowserCommandResult): BrowserCommandResult {
        ThreadUtils.assertOnUiThread()
        if (destroyed) return BrowserCommandResult.CLOSED
        val model = readyModel() ?: return BrowserCommandResult.STARTING
        return command(model)
    }

    private inline fun withActiveTab(
        canPerform: (Tab) -> Boolean,
        perform: (Tab) -> Unit,
    ) = withModel { model ->
        val tab = model.currentTabSupplier.get().available()
            ?: return@withModel BrowserCommandResult.TAB_UNAVAILABLE
        if (!canPerform(tab)) return@withModel BrowserCommandResult.NAVIGATION_UNAVAILABLE
        perform(tab)
        BrowserCommandResult.SUBMITTED
    }
}
