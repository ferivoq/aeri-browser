// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

@RunWith(JUnit4.class)
public class AeriLibraryBackupTest {
    private static AeriBookmarks.Entry folder(String id, String parent, String title) {
        return new AeriBookmarks.Entry(id, parent, title, null, null);
    }

    private static AeriLibraryBackup library(
            List<AeriBookmarks.Entry> items, Set<String> expanded, List<AeriReadingList.Entry> list) {
        return new AeriLibraryBackup(
                new AeriLibraryBackup.Bookmarks(items, null, expanded, true), list);
    }

    @Test
    public void mergePreservesPathsOrderAndArticleStateAcrossInstallations() {
        var space = folder("source-space", null, "Work");
        var nested = folder("source-folder", space.getId(), "Sources");
        var homeFolder = folder("home-folder", "home", "Sources");
        String url = "https://example.org/article";
        var first = new AeriBookmarks.Entry("link", nested.getId(), "Work copy", url, null);
        var second = new AeriBookmarks.Entry("other-link", homeFolder.getId(), "Home copy", url, null);
        var empty = folder("empty", null, "Empty");
        var read = new AeriReadingList.Entry(url, "Read", true);
        var incoming = library(List.of(first, space, nested, homeFolder, second, empty),
                Set.of(nested.getId()), List.of(read));
        var localSpace = folder("local-space", null, "Work");
        var localFolder = folder("local-folder", localSpace.getId(), "Sources");
        var localOnly = folder("extra", localFolder.getId(), "Keep me");
        var unread = new AeriReadingList.Entry("https://example.org/other", "Other", false);
        var local = library(List.of(localSpace, localFolder, localOnly), Set.of(),
                List.of(unread, new AeriReadingList.Entry(url, "Old title", false)));

        var result = incoming.mergeInto(local);
        var remapped = new AeriBookmarks.Entry("link", localFolder.getId(), "Work copy", url, null);
        assertEquals(List.of(remapped, localSpace, localFolder, homeFolder, second, empty, localOnly),
                result.getBookmarks().getEntries());
        assertEquals(Set.of(localFolder.getId()), result.getBookmarks().getExpanded());
        assertEquals(List.of(read, unread), result.getReading());
        assertEquals(result, incoming.mergeInto(result));
        assertEquals(incoming, incoming.mergeInto(library(List.of(), Set.of(), List.of())));
    }

    @Test
    public void mergeRefusesAnOversizedReadingListWithoutDroppingLocalArticles() {
        var full = new ArrayList<AeriReadingList.Entry>();
        for (int i = 0; i < AeriReadingList.MAX_ENTRIES; i++) {
            full.add(new AeriReadingList.Entry("https://example.org/" + i, "Existing", false));
        }
        var local = library(List.of(), Set.of(), full);
        var incoming = library(List.of(), Set.of(),
                List.of(new AeriReadingList.Entry("https://example.org/new", "New", true)));
        assertThrows(IllegalArgumentException.class, () -> incoming.mergeInto(local));
        assertEquals(AeriReadingList.MAX_ENTRIES, local.getReading().size());
    }
}
