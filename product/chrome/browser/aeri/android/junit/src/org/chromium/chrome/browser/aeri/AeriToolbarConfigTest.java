// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import android.content.Context;

import org.junit.Test;
import org.junit.runner.RunWith;

import org.chromium.base.test.BaseRobolectricTestRunner;
import org.chromium.base.test.util.CommandLineFlags;
import org.chromium.chrome.browser.ui.bottombar.BottomBarConfigUtils;

@RunWith(BaseRobolectricTestRunner.class)
public class AeriToolbarConfigTest {
    @Test
    public void aeriOwnsTheBottomBarSlot() {
        for (String id : new String[] {"org.aeribrowser", "org.aeribrowser.dev"}) {
            Context context = contextWithPackage(id);
            assertTrue(BottomBarConfigUtils.isAeriToolbarEnabled(context));
            assertFalse(BottomBarConfigUtils.isBottomBarEligible(context));
        }
        assertFalse(BottomBarConfigUtils.isAeriToolbarEnabled(
                contextWithPackage("org.chromium.chrome")));
        assertFalse(BottomBarConfigUtils.isAeriToolbarEnabled(
                contextWithPackage("org.aeribrowser.other")));
    }

    @Test
    @CommandLineFlags.Add("disable-aeri-toolbar")
    public void developmentSwitchReleasesTheBottomBarSlot() {
        assertFalse(BottomBarConfigUtils.isAeriToolbarEnabled(
                contextWithPackage("org.aeribrowser.dev")));
    }

    private static Context contextWithPackage(String id) {
        Context context = mock(Context.class);
        when(context.getPackageName()).thenReturn(id);
        return context;
    }
}
