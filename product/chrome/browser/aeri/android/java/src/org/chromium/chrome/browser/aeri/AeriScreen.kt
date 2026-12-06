// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import org.chromium.chrome.browser.aeri.BrowserController.BrowserState

internal enum class AeriScreen {
    EMPTY, TABS, PAGE;

    companion object {
        @JvmStatic
        fun resolve(state: BrowserState.Ready, showTabs: Boolean): AeriScreen {
            if (state.overviewTabs.isEmpty()) return EMPTY
            if (showTabs || state.activePage == null) return TABS
            return PAGE
        }
    }
}
