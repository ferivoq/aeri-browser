// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.annotation.SuppressLint
import android.content.Context
import java.util.UUID
import org.chromium.url.GURL
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Local bookmark hierarchy for regular browsing. Space and folder IDs survive renames and moves. */
@SuppressLint("UseKtx") // Aeri uses the Java AndroidX Core library.
internal class AeriBookmarks(context: Context) {
    data class Link(val title: String, val url: String)
    data class Entry(
        val id: String, val parent: String?, val title: String, val url: String? = null,
        val style: String? = null,
    ) {
        val isSpace get() = parent == null

        fun toJson(): JSONObject = JSONObject().put("id", id).put("title", title)
            .put("parent", parent).put("url", url).put("style", style)
    }

    data class ImportEntry(val parentIndex: Int?, val title: String, val url: String?)
    data class ImportResult(val added: Int, val reachedLimit: Boolean)

    private val prefs = context.getSharedPreferences("aeri_bookmarks", Context.MODE_PRIVATE)
    private var serialized: String? = null
    private var cachedEntries = linkedMapOf<String, Entry>()
    private val entries: LinkedHashMap<String, Entry>
        get() {
            val saved = prefs.getString("entries", "[]") ?: "[]"
            if (saved != serialized) {
                cachedEntries = readEntries(saved)
                serialized = saved
            }
            return cachedEntries
        }
    val home get() = Entry(HOME_ID, null, "", style = prefs.getString("home_style", null))

    fun spaces(): List<Entry> = listOf(home) + entries.values.filter(Entry::isSpace)
    fun find(id: String): Entry? = if (id == HOME_ID) home else entries[id]
    fun groupedEntries(): Map<String?, List<Entry>> = entries.values.groupBy(Entry::parent)

    fun snapshot() = AeriLibraryBackup.Bookmarks(entries.values.toList(), home.style,
        expandedFolders(), prefs.getBoolean("starter_bookmarks_added", false))

    fun restore(snapshot: AeriLibraryBackup.Bookmarks) {
        val saved = JSONArray(snapshot.entries.map(Entry::toJson)).toString()
        prefs.edit().putString("entries", saved).putString("home_style", snapshot.homeStyle)
            .putStringSet("expanded_folders", snapshot.expanded)
            .putBoolean("starter_bookmarks_added", snapshot.seeded).apply()
    }

    fun addStarterBookmarks(context: Context) {
        if (prefs.getBoolean("starter_bookmarks_added", false)) return
        val saved = entries
        val changes = prefs.edit().putBoolean("starter_bookmarks_added", true)
        fun add(parent: String?, title: String, url: String? = null, style: String? = null): String? {
            if (saved.size >= MAX_ENTRIES) return null
            val id = newId()
            saved[id] = Entry(id, parent, title, url, style)
            return id
        }
        if (saved.values.none { it.parent == HOME_ID }) {
            add(HOME_ID, context.getString(R.string.aeri_bookmark_recipes))?.let { recipes ->
                add(recipes, "Serious Eats", "https://www.seriouseats.com/")
                add(recipes, "BBC Good Food", "https://www.bbcgoodfood.com/")
                changes.putStringSet("expanded_folders", expandedFolders() + recipes)
            }
            add(HOME_ID, context.getString(R.string.aeri_bookmark_reading))?.let { reading ->
                add(reading, "Project Gutenberg", "https://www.gutenberg.org/")
            }
            add(HOME_ID, "Wikipedia", "https://www.wikipedia.org/")
        }
        fun example(style: SpaceStyle, site: String, url: String) {
            val title = context.getString(style.label)
            if (saved.values.none { it.isSpace && it.title.equals(title, ignoreCase = true) }) {
                add(null, title, style = style.name)?.let { add(it, site, url) }
            }
        }
        example(SpaceStyle.WORK, "MDN Web Docs", "https://developer.mozilla.org/")
        example(SpaceStyle.TRAVEL, "OpenStreetMap", "https://www.openstreetmap.org/")
        example(SpaceStyle.MUSIC, "MusicBrainz", "https://musicbrainz.org/")
        changes.putString("entries", encodeEntries()).apply()
    }

    fun expandedFolders(): MutableSet<String> =
        prefs.getStringSet("expanded_folders", emptySet()).orEmpty().filterTo(mutableSetOf()) {
            entries[it]?.let { item -> !item.isSpace && item.url == null } == true
        }

    fun saveExpandedFolders(folders: Set<String>) {
        prefs.edit().putStringSet("expanded_folders", folders.toSet()).apply()
    }

    fun matching(query: String, limit: Int): List<Link> = entries.values.asSequence().mapNotNull { item ->
        val url = item.url ?: return@mapNotNull null
        if (item.title.contains(query, ignoreCase = true) || url.contains(query, ignoreCase = true)) {
            Link(item.title, url)
        } else null
    }.take(limit).toList()

    fun newContainer(parent: String?, title: String, style: String? = null): Entry? {
        if (title.isBlank() || entries.size >= MAX_ENTRIES ||
            (parent != null && !isContainer(parent))
        ) return null
        return Entry(newId(), parent, title.trim().take(MAX_TITLE), style = style).also {
            entries[it.id] = it
            write()
        }
    }

    fun save(parent: String, link: Link): Boolean {
        if (!isContainer(parent)) return false
        val existing = entries.values.any { it.parent == parent && it.url == link.url }
        if (existing) return true
        if (entries.size >= MAX_ENTRIES) return false
        val entry = Entry(newId(), parent, link.title, link.url)
        entries[entry.id] = entry
        write()
        return true
    }

    fun setSpaceStyle(id: String, style: String) {
        if (id == HOME_ID) {
            prefs.edit().putString("home_style", style).apply()
            return
        }
        val space = entries[id]?.takeIf { it.isSpace } ?: return
        entries[id] = space.copy(style = style)
        write()
    }

    fun rename(id: String, title: String): Boolean {
        val entry = entries[id] ?: return false
        if (title.isBlank()) return false
        entries[id] = entry.copy(title = title.trim().take(MAX_TITLE))
        write()
        return true
    }

    fun canMove(id: String, parent: String): Boolean {
        val entry = entries[id] ?: return false
        if (entry.isSpace || !isContainer(parent) || parent == entry.parent) return false
        if (generateSequence(find(parent)) { ancestor -> ancestor.parent?.let(::find) }.any { it.id == id })
            return false
        return entry.url == null || entries.values.none { it.parent == parent && it.url == entry.url }
    }

    fun move(id: String, parent: String): Boolean {
        val entry = entries[id] ?: return false
        if (!canMove(id, parent)) return false
        entries[id] = entry.copy(parent = parent)
        write()
        return true
    }

    fun remove(id: String) {
        if (!entries.containsKey(id)) return
        val byParent = entries.values.groupBy(Entry::parent)
        val pending = ArrayDeque(listOf(id))
        while (pending.isNotEmpty()) {
            val current = pending.removeFirst()
            entries.remove(current)
            byParent[current]?.forEach { pending.addLast(it.id) }
        }
        write()
    }

    fun importInto(parent: String, imported: List<ImportEntry>): ImportResult {
        if (!isContainer(parent)) return ImportResult(0, false)
        val folders = mutableMapOf<Int, String>()
        val existingFolders = entries.values.filter { !it.isSpace && it.url == null }
            .associateByTo(mutableMapOf()) { it.parent to it.title }
        val existingLinks = entries.values.filter { it.url != null }
            .mapTo(mutableSetOf()) { it.parent to it.url }
        var added = 0
        var changed = false
        var reachedLimit = false
        for ((index, item) in imported.withIndex()) {
            val destination = if (item.parentIndex == null) parent else folders[item.parentIndex] ?: continue
            val url = item.url
            val key = destination to item.title
            val folder = if (url == null) existingFolders[key] else null
            if (folder != null) {
                folders[index] = folder.id
                continue
            }
            if (url != null && (destination to url) in existingLinks) continue
            if (entries.size >= MAX_ENTRIES) {
                reachedLimit = true
                break
            }
            val entry = Entry(newId(), destination, item.title, url)
            entries[entry.id] = entry
            changed = true
            if (url == null) {
                existingFolders[key] = entry
                folders[index] = entry.id
            } else {
                existingLinks.add(destination to url)
                added++
            }
        }
        if (changed) write()
        return ImportResult(added, reachedLimit)
    }

    private fun isContainer(id: String) = find(id)?.let { it.url == null } == true

    private fun newId() = UUID.randomUUID().toString()

    private fun readEntries(raw: String): LinkedHashMap<String, Entry> {
        val saved = try {
            JSONArray(raw)
        } catch (_: JSONException) {
            return linkedMapOf()
        }
        val result = linkedMapOf<String, Entry>()
        for (index in 0 until minOf(saved.length(), MAX_ENTRIES)) {
            val item = saved.optJSONObject(index) ?: continue
            val id = item.optString("id")
            val title = item.optString("title")
            if (id.isEmpty() || id == HOME_ID || title.isBlank()) continue
            val parent = item.optString("parent").ifEmpty { null }
            val url = item.optString("url").ifEmpty { null }
            result[id] = Entry(id, parent, title, url, item.optString("style").ifEmpty { null })
        }
        return result
    }

    private fun write() {
        prefs.edit().putString("entries", encodeEntries()).apply()
    }

    private fun encodeEntries(): String {
        val data = JSONArray(entries.values.map(Entry::toJson))
        val saved = data.toString()
        serialized = saved
        return saved
    }

    companion object {
        const val HOME_ID = "home"
        const val MAX_TITLE = 512
        const val MAX_ENTRIES = 5_000

        fun link(url: String, title: String): Link? {
            if (url.length > 8192) return null
            val address = GURL(url)
            if (!address.isValid || (address.scheme != "https" && address.scheme != "http") ||
                address.host.isEmpty() || address.username.isNotEmpty() || address.password.isNotEmpty()
            ) return null
            return Link(title.trim().take(MAX_TITLE).ifBlank { address.host }, address.spec)
        }
    }
}
