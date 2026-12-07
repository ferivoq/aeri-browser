// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import kotlinx.coroutines.flow.StateFlow

/** One browser window. Call commands on Android's UI thread. */
interface BrowserController {
    data class BrowserTabId(val value: Int)

    enum class BrowserMode {
        REGULAR,
        INCOGNITO,
    }

    data class ActivePage(
        val tabId: BrowserTabId,
        val url: String,
        val title: String,
        val isLoading: Boolean,
        val canGoBack: Boolean,
        val canGoForward: Boolean,
    )

    sealed interface BrowserState {
        data object Starting : BrowserState

        data class Ready @JvmOverloads constructor(
            val mode: BrowserMode,
            val tabs: List<BrowserTabId>,
            val activePage: ActivePage?,
            val overviewTabs: List<BrowserTabId> = tabs,
            val lastBackgroundLinkTab: BrowserTabId? = null,
            val newTabIds: Set<BrowserTabId> = emptySet(),
        ) : BrowserState

        data object Closed : BrowserState
    }

    enum class BrowserCommandResult {
        /** Chromium accepted the request. A subsequent state update reflects the outcome. */
        SUBMITTED,
        STARTING,
        CLOSED,
        TAB_UNAVAILABLE,
        NAVIGATION_UNAVAILABLE,
    }

    val state: StateFlow<BrowserState>

    fun selectMode(mode: BrowserMode): BrowserCommandResult

    fun createTab(mode: BrowserMode): BrowserCommandResult

    fun selectTab(id: BrowserTabId): BrowserCommandResult

    fun closeTab(id: BrowserTabId): BrowserCommandResult

    fun closeTabs(ids: List<BrowserTabId>): BrowserCommandResult

    fun closeAllTabs(): BrowserCommandResult

    fun goBack(): BrowserCommandResult

    fun goForward(): BrowserCommandResult

    fun reload(): BrowserCommandResult

    fun stopLoading(): BrowserCommandResult
}
