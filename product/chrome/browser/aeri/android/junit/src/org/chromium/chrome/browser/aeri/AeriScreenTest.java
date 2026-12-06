// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri;

import static org.junit.Assert.assertSame;

import org.junit.Test;
import org.junit.runner.RunWith;

import org.chromium.base.test.BaseRobolectricTestRunner;
import org.chromium.chrome.browser.aeri.BrowserController.ActivePage;
import org.chromium.chrome.browser.aeri.BrowserController.BrowserMode;
import org.chromium.chrome.browser.aeri.BrowserController.BrowserState;
import org.chromium.chrome.browser.aeri.BrowserController.BrowserTabId;

import java.util.List;

@RunWith(BaseRobolectricTestRunner.class)
public class AeriScreenTest {
    private static final BrowserTabId FIRST = new BrowserTabId(1);
    private static final BrowserTabId SECOND = new BrowserTabId(2);

    @Test
    public void zeroTabsShowEmptyEvenWhenOverviewWasRestored() {
        var state = new BrowserState.Ready(BrowserMode.REGULAR, List.of(), null);
        assertSame(AeriScreen.EMPTY, AeriScreen.resolve(state, true));
    }

    @Test
    public void revealingTabsKeepsTheSameActivePage() {
        var page = new ActivePage(SECOND, "https://example.com/", "Example", false, true, false);
        var state = new BrowserState.Ready(BrowserMode.REGULAR, List.of(FIRST, SECOND), page);
        assertSame(AeriScreen.PAGE, AeriScreen.resolve(state, false));
        assertSame(AeriScreen.TABS, AeriScreen.resolve(state, true));
        assertSame(page, state.getActivePage());
    }

    @Test
    public void modelWithTabsButNoActivePageShowsTabs() {
        var state = new BrowserState.Ready(BrowserMode.INCOGNITO, List.of(FIRST), null);
        assertSame(AeriScreen.TABS, AeriScreen.resolve(state, false));
    }
}
