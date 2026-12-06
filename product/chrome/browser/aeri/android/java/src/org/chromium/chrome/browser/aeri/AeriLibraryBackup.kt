// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.content.Context
import org.chromium.chrome.browser.aeri.AeriBookmarks.Entry
import org.json.JSONArray
import org.json.JSONObject

internal data class AeriLibraryBackup(val bookmarks: Bookmarks, val reading: List<AeriReadingList.Entry>) {
    data class Bookmarks(
        val entries: List<Entry>, val homeStyle: String?, val expanded: Set<String>, val seeded: Boolean,
    )

    fun toJson(): JSONObject = JSONObject()
        .put("bookmarks", JSONArray(bookmarks.entries.map(Entry::toJson)))
        .put("home_style", bookmarks.homeStyle)
        .put("expanded", JSONArray(bookmarks.expanded))
        .put("starter_bookmarks_added", bookmarks.seeded)
        .put("read_later", JSONArray(reading.map(AeriReadingList.Entry::toJson)))

    /** Adopt the saved placement and order while keeping local-only items and live space IDs. */
    fun mergeInto(local: AeriLibraryBackup): AeriLibraryBackup {
        val existing = local.bookmarks.entries.associateBy(Entry::id)
        val incomingIds = bookmarks.entries.mapTo(mutableSetOf(), Entry::id)
        fun key(entry: Entry, parent: String?) = Triple(parent, entry.url != null, entry.url ?: entry.title)
        // Different installations assign different IDs even to the built-in example spaces.
        val candidates = existing.values.filter { it.id !in incomingIds }.groupBy { key(it, it.parent) }
            .mapValues { ArrayDeque(it.value) }
        val mapped = mutableMapOf<String, String>(AeriBookmarks.HOME_ID to AeriBookmarks.HOME_ID)
        val byParent = bookmarks.entries.groupBy(Entry::parent)
        val pending = ArrayDeque(byParent[null].orEmpty() + byParent[AeriBookmarks.HOME_ID].orEmpty())
        while (pending.isNotEmpty()) {
            val item = pending.removeFirst()
            val parent = item.parent?.let(mapped::getValue)
            val match = existing[item.id] ?: candidates[key(item, parent)]?.removeFirstOrNull()
            require(match == null || (item.isSpace == match.isSpace && (item.url == null) == (match.url == null)))
            mapped[item.id] = match?.id ?: item.id
            pending.addAll(byParent[item.id].orEmpty())
        }
        val saved = bookmarks.entries.map { it.copy(id = mapped.getValue(it.id), parent = it.parent?.let(mapped::getValue)) }
        val restoredIds = saved.mapTo(mutableSetOf(), Entry::id)
        val restoredLinks = saved.filter { it.url != null }.mapTo(mutableSetOf()) { it.parent to it.url }
        val merged = saved + existing.values.filter {
            it.id !in restoredIds && (it.url == null || (it.parent to it.url) !in restoredLinks)
        }
        val articles = (reading + local.reading).distinctBy(AeriReadingList.Entry::url)
        require(merged.size <= AeriBookmarks.MAX_ENTRIES && articles.size <= AeriReadingList.MAX_ENTRIES)
        val expanded = bookmarks.expanded.mapTo(mutableSetOf(), mapped::getValue)
        expanded.addAll(local.bookmarks.expanded - restoredIds)
        return AeriLibraryBackup(Bookmarks(merged, bookmarks.homeStyle, expanded,
            bookmarks.seeded || local.bookmarks.seeded), articles)
    }

    fun save(context: Context) {
        AeriBookmarks(context).restore(bookmarks)
        AeriReadingList(context).write(reading)
    }

    companion object {
        fun capture(context: Context) = AeriLibraryBackup(
            AeriBookmarks(context).snapshot(), AeriReadingList(context).entries())

        fun fromJson(data: JSONObject): AeriLibraryBackup {
            val rows = data.getJSONArray("bookmarks")
            val folders = data.getJSONArray("expanded")
            val articles = data.getJSONArray("read_later")
            require(rows.length() <= AeriBookmarks.MAX_ENTRIES && folders.length() <= rows.length() &&
                articles.length() <= AeriReadingList.MAX_ENTRIES)

            val entries = List(rows.length()) { index ->
                val row = rows.getJSONObject(index)
                val id = row.getString("id")
                val title = row.getString("title")
                require(id.isNotBlank() && id.length <= 128 && id != AeriBookmarks.HOME_ID)
                require(title.isNotBlank() && title.length <= AeriBookmarks.MAX_TITLE)
                val url = row.optionalString("url")?.let { requireNotNull(AeriBookmarks.link(it, title)).url }
                Entry(id, row.optionalString("parent"), title, url, row.optionalString("style"))
            }
            val byId = entries.associateBy(Entry::id)
            require(byId.size == entries.size)
            val links = mutableSetOf<Pair<String?, String>>()
            for (entry in entries) {
                require(entry.parent == null || entry.parent == AeriBookmarks.HOME_ID ||
                    byId[entry.parent]?.let { it.url == null } == true)
                entry.url?.let { require(!entry.isSpace && links.add(entry.parent to it)) }
            }
            // Moves can put a child earlier in the file than its parent. Check reachability
            // independently of row order, including for empty folders and disconnected cycles.
            val children = entries.groupBy(Entry::parent)
            val queue = ArrayDeque(children[null].orEmpty() + children[AeriBookmarks.HOME_ID].orEmpty())
            var reached = 0
            while (queue.isNotEmpty()) {
                reached++
                queue.addAll(children[queue.removeFirst().id].orEmpty())
            }
            require(reached == entries.size)
            val expanded = List(folders.length(), folders::getString).toSet()
            require(expanded.all { byId[it]?.let { entry -> !entry.isSpace && entry.url == null } == true })
            val reading = List(articles.length()) { index ->
                val item = articles.getJSONObject(index)
                val url = requireNotNull(AeriReadingList.address(item.getString("url")))
                val title = item.getString("title")
                require(title.isNotBlank() && title.length <= 512)
                AeriReadingList.Entry(url.spec, title, item.getBoolean("read"))
            }
            require(reading.distinctBy(AeriReadingList.Entry::url).size == reading.size)
            return AeriLibraryBackup(Bookmarks(entries, data.optionalString("home_style"), expanded,
                data.getBoolean("starter_bookmarks_added")), reading)
        }

        private fun JSONObject.optionalString(key: String) = if (isNull(key)) null else getString(key)
    }
}
