// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.annotation.SuppressLint
import android.content.Context
import org.chromium.chrome.browser.aeri.BrowserController.BrowserMode
import org.chromium.chrome.browser.aeri.BrowserController.BrowserState
import org.chromium.chrome.browser.aeri.BrowserController.BrowserTabId
import org.json.JSONException
import org.json.JSONObject

/** Partitions regular Chromium tabs by space while each tab retains its renderer and history. */
@SuppressLint("UseKtx") // Aeri uses the Java AndroidX Core library.
internal class AeriTabSpaces(context: Context, private val bookmarks: AeriBookmarks) {
    private val preferences = context.getSharedPreferences("aeri_tab_spaces", Context.MODE_PRIVATE)
    private val ownership = readMap("ownership") { key, value -> key.toIntOrNull()?.let { it to value } }
    private val recent = readMap("recent") { key, value -> value.toIntOrNull()?.let { key to it } }
    private var knownTabs: Set<BrowserTabId>? = null
    private var selection = preferences.getString("selected", null) ?: AeriBookmarks.HOME_ID
    val selected: String get() = space(selection)

    fun spaceOf(id: BrowserTabId): String = space(ownership[id.value])

    fun update(state: BrowserState.Ready, regular: Set<BrowserTabId>) {
        val previous = knownTabs
        knownTabs = regular
        val new = regular.filter { it !in previous.orEmpty() && !ownership.containsKey(it.value) }
        if (new.isNotEmpty()) {
            val destination = if (previous == null) AeriBookmarks.HOME_ID else selected
            new.forEach { ownership[it.value] = destination }
            saveOwnership()
        }
        if (state.mode != BrowserMode.REGULAR) return
        val active = state.activePage?.tabId ?: return
        val space = spaceOf(active)
        select(space)
        if (recent.put(space, active.value) != active.value) {
            preferences.edit().putString("recent", JSONObject(recent).toString()).apply()
        }
    }

    fun select(id: String) {
        val actual = space(id)
        if (selection == actual) return
        selection = actual
        preferences.edit().putString("selected", actual).apply()
    }

    fun recentIn(space: String, tabs: List<BrowserTabId>): BrowserTabId? {
        val available = tabs.filter { spaceOf(it) == space }
        return available.firstOrNull { it.value == recent[space] } ?: available.lastOrNull()
    }

    fun move(id: BrowserTabId, toSpace: String) {
        if (bookmarks.find(toSpace)?.isSpace != true) return
        // An explicit Home membership also survives a later close/undo in another space.
        ownership[id.value] = toSpace
        saveOwnership()
    }

    fun remove(space: String, tabs: List<BrowserTabId>) {
        tabs.filter { ownership[it.value] == space }.forEach { ownership[it.value] = AeriBookmarks.HOME_ID }
        if (selection == space) select(AeriBookmarks.HOME_ID)
        if (recent.remove(space) != null) {
            preferences.edit().putString("recent", JSONObject(recent).toString()).apply()
        }
        saveOwnership()
    }

    private fun space(id: String?): String =
        if (id == null || id == AeriBookmarks.HOME_ID) AeriBookmarks.HOME_ID
        else id.takeIf { bookmarks.find(it)?.isSpace == true } ?: AeriBookmarks.HOME_ID

    private fun saveOwnership() {
        if (ownership.size > 2_000) {
            val open = knownTabs.orEmpty().mapTo(mutableSetOf(), BrowserTabId::value)
            val closed = ownership.keys.filterNot { it in open }
            closed.take((ownership.size - 2_000).coerceAtLeast(0)).forEach(ownership::remove)
        }
        preferences.edit().putString("ownership", JSONObject(ownership.mapKeys { it.key.toString() }).toString()).apply()
    }

    private fun <K, V> readMap(key: String, decode: (String, String) -> Pair<K, V>?): MutableMap<K, V> {
        val data = try {
            JSONObject(preferences.getString(key, "{}") ?: "{}")
        } catch (_: JSONException) {
            JSONObject()
        }
        return data.keys().asSequence().mapNotNull { item -> decode(item, data.optString(item)) }
            .toMap(linkedMapOf())
    }
}
