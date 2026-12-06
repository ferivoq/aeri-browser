// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.util.List;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 35)
public class AeriCookieFiltersTest {
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void cachedHostRulesKeepExceptionsAndOtherSitesSeparate() throws Exception {
        var file = temporary.newFile("cookies.txt");
        Files.writeString(file.toPath(), "##.generic-notice\nexample.test##.example-notice\n"
                + "other.test##.other-notice\nexample.test#@#.generic-notice\n");
        var filters = AeriCookieFilters.Companion.read(List.of(file));
        var example = filters.forHost("example.test");
        assertTrue(example.contains(".example-notice"));
        assertFalse(example.contains(".other-notice"));
        assertFalse(example.contains(".generic-notice"));
        var other = filters.forHost("other.test");
        assertTrue(other.contains(".other-notice"));
        assertTrue(other.contains(".generic-notice"));
        assertFalse(other.contains(".example-notice"));
        assertEquals(example, filters.forHost("example.test"));
    }

    @Test
    public void replacingFilterListsDoesNotReuseThePreviousHostCache() throws Exception {
        var file = temporary.newFile("cookies.txt");
        Files.writeString(file.toPath(), "example.test##.old-notice\n");
        var before = AeriCookieFilters.Companion.read(List.of(file));
        assertTrue(before.forHost("example.test").contains(".old-notice"));
        Files.writeString(file.toPath(), "example.test##.new-notice\n");
        var after = AeriCookieFilters.Companion.read(List.of(file));
        assertFalse(after.forHost("example.test").contains(".old-notice"));
        assertTrue(after.forHost("example.test").contains(".new-notice"));
    }
}
