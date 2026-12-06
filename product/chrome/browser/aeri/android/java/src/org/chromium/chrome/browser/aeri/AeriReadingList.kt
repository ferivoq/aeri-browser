// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.annotation.SuppressLint
import android.content.Context
import org.chromium.url.GURL
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** The local queue for regular browsing. */
@SuppressLint("UseKtx") // The Chromium target uses the Java AndroidX Core library.
internal class AeriReadingList(context: Context) {
    data class Entry(val url: String, val title: String, val read: Boolean = false) {
        fun toJson(): JSONObject = JSONObject().put("url", url).put("title", title).put("read", read)
    }
    enum class Status { AVAILABLE, SAVED, FULL, UNAVAILABLE }

    private val prefs = context.getSharedPreferences("aeri_reading_list", Context.MODE_PRIVATE)

    fun entries(): List<Entry> {
        val data = try {
            JSONArray(prefs.getString("entries", "[]") ?: "[]")
        } catch (_: JSONException) {
            return emptyList()
        }
        return (0 until data.length()).mapNotNull { index ->
            val item = data.optJSONObject(index) ?: return@mapNotNull null
            val url = item.optString("url")
            if (url.isEmpty()) null
            else Entry(url, item.optString("title"), item.optBoolean("read"))
        }
    }

    fun status(url: String): Status {
        val address = address(url) ?: return Status.UNAVAILABLE
        val saved = entries()
        return when {
            saved.any { it.url == address.spec } -> Status.SAVED
            saved.size >= MAX_ENTRIES -> Status.FULL
            else -> Status.AVAILABLE
        }
    }

    fun save(url: String, title: String) {
        val address = address(url) ?: return
        val saved = entries()
        if (saved.size >= MAX_ENTRIES || saved.any { it.url == address.spec }) return
        write(listOf(Entry(address.spec, title.trim().take(512).ifBlank { address.host })) + saved)
    }

    fun mark(url: String, read: Boolean) {
        write(entries().map { if (it.url == url) it.copy(read = read) else it })
    }

    fun remove(url: String) {
        write(entries().filterNot { it.url == url })
    }

    fun write(entries: List<Entry>) {
        val data = JSONArray(entries.map(Entry::toJson))
        prefs.edit().putString("entries", data.toString()).apply()
    }

    companion object {
        const val MAX_ENTRIES = 500

        fun address(url: String): GURL? {
            if (url.length > 8192) return null
            return GURL(url).takeIf { it.isValid && (it.scheme == "http" || it.scheme == "https") &&
                it.host.isNotEmpty() && it.password.isEmpty() }
        }
    }
}
