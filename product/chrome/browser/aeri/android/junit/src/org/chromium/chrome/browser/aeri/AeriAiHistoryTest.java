// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.UUID;
import kotlin.Pair;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 35)
public class AeriAiHistoryTest {
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();
    private final String id = UUID.randomUUID().toString();
    private final AeriResearch.Source site =
            new AeriResearch.Source("Article", "https://example.org/article#section", "RAW_SOURCE", "https://example.org/icon");

    private AeriAiHistory.Talk talk(String key, long time, boolean summary, List<Pair<String, String>> turns) {
        return new AeriAiHistory.Talk(
                new AeriAiHistory.Item(key, summary ? "Article" : "Question", time, summary, !summary),
                "A complete answer", turns, List.of(site));
    }

    @Test
    public void persistsBothProvidersAndOnlyTheDisplayedTranscript() throws Exception {
        File dir = temporary.newFolder();
        var store = new AeriAiHistory.Archive(dir);
        var other = UUID.randomUUID().toString();
        assertTrue(store.record(talk(id, 1, true, List.of()), false));
        assertTrue(store.record(talk(other, 2, false, List.of()), false));
        var reopened = new AeriAiHistory.Archive(dir);
        var recent = reopened.recent();
        assertEquals(other, recent.get(0).getId());
        assertTrue(recent.get(0).getExternal());
        assertTrue(recent.get(1).getSummary());
        assertFalse(recent.get(1).getExternal());
        var saved = reopened.read(id);
        assertEquals("A complete answer", saved.getAnswer());
        assertEquals("https://example.org/article", saved.getSources().get(0).getUrl());
        assertEquals("", saved.getSources().get(0).getExcerpt());
        String file = Files.readString(new File(dir, id + ".json").toPath());
        assertFalse(file.contains("RAW_SOURCE"));
        assertFalse(file.contains("https://example.org/icon"));
        assertFalse(file.contains("#section"));
    }

    @Test
    public void updatesOneConversationAndKeepsEarlierTurnsAfterTheLiveTabWindowMoves() throws Exception {
        File dir = temporary.newFolder();
        var store = new AeriAiHistory.Archive(dir);
        assertTrue(store.record(talk(id, 0, false, List.of()), false));
        for (int i = 1; i <= 16; i++) {
            assertTrue(store.record(talk(id, i, false, List.of(new Pair<>("Question " + i, "Answer " + i))), true));
        }
        var reopened = new AeriAiHistory.Archive(dir);
        assertEquals(1, reopened.recent().size());
        var saved = reopened.read(id);
        assertEquals(16, saved.getItem().getUpdatedAt());
        assertEquals(16, saved.getTurns().size());
        assertEquals("Answer 1", saved.getTurns().get(0).getSecond());
        assertEquals("Answer 16", saved.getTurns().get(15).getSecond());
    }

    @Test
    public void deletedConversationsCannotReturnFromALiveFollowUp() throws Exception {
        File dir = temporary.newFolder();
        var store = new AeriAiHistory.Archive(dir);
        assertTrue(store.record(talk(id, 1, true, List.of()), false));
        assertTrue(store.delete(id));
        var turn = List.of(new Pair<>("Follow up", "Reply"));
        assertFalse(store.record(talk(id, 2, true, turn), true));
        var second = UUID.randomUUID().toString();
        assertTrue(store.record(talk(second, 3, false, List.of()), false));
        store.clear();
        assertFalse(store.record(talk(second, 4, false, turn), true));
        assertTrue(new AeriAiHistory.Archive(dir).recent().isEmpty());
    }

    @Test
    public void previewShowsReadableAnswerThenLatestFollowUpQuestion() throws Exception {
        var store = new AeriAiHistory.Archive(temporary.newFolder());
        var talk = talk(id, 1, true, List.of());
        String article = "## Overview\n\n**Honeybees**   communicate with a [dance](https://example.org/about).";
        assertTrue(store.record(new AeriAiHistory.Talk(talk.getItem(), article, List.of(), List.of()), false));
        var item = store.recent().get(0);
        assertEquals("Honeybees communicate with a dance.", item.getPreview());
        assertEquals(0, item.getTurnCount());
        assertEquals(article, store.read(id).getAnswer());
        for (String question : List.of("Who discovered it?", "How does  the\n dance work?")) {
            assertTrue(store.record(talk(id, 2, true, List.of(new Pair<>(question, "Reply"))), true));
        }
        assertEquals("How does the dance work?", store.recent().get(0).getPreview());
        assertEquals(2, store.read(id).getItem().getTurnCount());
    }

    @Test
    public void upgradesExistingTranscriptsWithoutChangingBodyOrRetentionOrder() throws Exception {
        File dir = temporary.newFolder();
        var path = new File(dir, id + ".json").toPath();
        String header = "{\"title\":\"An older talk\",\"updated\":42,\"summary\":false,\"external\":true}";
        String body = "{\"answer\":\"A complete answer\",\"turns\":[[\"How much?\",\"Four.\"]],\"sources\":[],\"future\":true}";
        Files.writeString(path, header + "\n" + body);
        var stamp = FileTime.fromMillis(90000);
        Files.setLastModifiedTime(path, stamp);
        var store = new AeriAiHistory.Archive(dir);
        assertEquals("How much?", store.read(id).getItem().getPreview());
        var item = store.recent().get(0);
        assertEquals("How much?", item.getPreview());
        assertEquals(1, item.getTurnCount());
        String indexed = Files.readString(path);
        assertTrue(indexed.startsWith("{") && indexed.substring(0, indexed.indexOf('\n')).contains("\"preview\":\"How much?\""));
        assertEquals(body, indexed.substring(indexed.indexOf('\n') + 1));
        assertEquals(stamp, Files.getLastModifiedTime(path));
        assertEquals(item, new AeriAiHistory.Archive(dir).recent().get(0));
    }

    @Test
    public void longUnicodePreviewsStayCompactAndWellFormed() throws Exception {
        var store = new AeriAiHistory.Archive(temporary.newFolder());
        var talk = talk(id, 1, true, List.of());
        String emoji = "😀".repeat(220);
        assertTrue(store.record(new AeriAiHistory.Talk(talk.getItem(), emoji, List.of(), List.of()), false));
        assertEquals("😀".repeat(179) + "…", store.recent().get(0).getPreview());
    }

    @Test
    public void staleTemporaryFilesAndMalformedEntriesDoNotHideHealthyConversations() throws Exception {
        File dir = temporary.newFolder();
        var store = new AeriAiHistory.Archive(dir);
        Files.writeString(new File(dir, UUID.randomUUID() + ".json").toPath(), "invalid");
        Files.writeString(new File(dir, "pending").toPath(), "incomplete");
        assertTrue(store.record(talk(id, 1, true, List.of()), false));
        assertEquals(1, store.recent().size());
        assertFalse(store.delete("../elsewhere"));
        assertNull(store.read("../elsewhere"));
        store.clear();
        assertEquals(0, dir.list().length);
    }

    @Test
    public void rejectsUnsafeSourceSchemesAndCredentials() throws Exception {
        var store = new AeriAiHistory.Archive(temporary.newFolder());
        var data = talk(id, 1, false, List.of());
        var third = new AeriResearch.Source("Third", "https://example.net/third", "hidden excerpt", null);
        var talk = new AeriAiHistory.Talk(data.getItem(), "More evidence [3]", List.of(),
                List.of(site, new AeriResearch.Source("File", "file:///test", "", null),
                        third, new AeriResearch.Source("Private", "https://user:password@example.org/", "", null)));
        assertTrue(store.record(talk, false));
        var result = store.read(id);
        var saved = result.getSources();
        assertEquals("More evidence [3]", result.getAnswer());
        assertEquals(4, saved.size());
        assertEquals("", saved.get(1).getUrl());
        assertEquals(third.getUrl(), saved.get(2).getUrl());
        assertEquals("", saved.get(3).getUrl());
    }

    @Test
    public void prunesTheOldestConversationAndKeepsTheJustSavedOne() throws Exception {
        var store = new AeriAiHistory.Archive(temporary.newFolder());
        for (int i = 0; i < 80; i++) {
            assertTrue(store.record(talk(UUID.randomUUID().toString(), i, false, List.of()), false));
        }
        assertTrue(store.record(talk(id, 81, true, List.of()), false));
        assertEquals(80, store.recent().size());
        assertEquals(id, store.recent().get(0).getId());
    }
}
