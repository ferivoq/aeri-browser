// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.annotation.SuppressLint
import android.content.Context
import org.json.JSONArray
import org.json.JSONException

/** User-selected cosmetic rules for a regular browsing origin. */
@SuppressLint("UseKtx") // This Chromium target uses the Java AndroidX Core library.
internal class AeriElementRules(context: Context) {
    private val prefs = context.getSharedPreferences("aeri_hidden_elements", Context.MODE_PRIVATE)

    fun savedSites(): Map<AeriSitePolicy.Site, List<String>> = buildMap {
        for (origin in prefs.all.keys.sorted()) {
            val site = AeriSitePolicy.Site(origin, privateMode = false)
            val rules = selectors(site)
            if (rules.isNotEmpty()) put(site, rules)
        }
    }

    fun selectors(site: AeriSitePolicy.Site): List<String> {
        if (site.privateMode) return emptyList()
        val raw = prefs.getString(site.origin, null) ?: return emptyList()
        return try {
            val rules = JSONArray(raw)
            (0 until minOf(rules.length(), MAX_RULES)).mapNotNull { index ->
                rules.optString(index).takeIf { it.isNotBlank() && it.length <= MAX_LENGTH }
            }
        } catch (_: JSONException) {
            emptyList()
        }
    }

    fun save(site: AeriSitePolicy.Site, selector: String): Boolean {
        if (site.privateMode || selector.isBlank() || selector.length > MAX_LENGTH) return false
        val rules = selectors(site)
        if (selector in rules) return true
        if (rules.size >= MAX_RULES) return false
        prefs.edit().putString(site.origin, JSONArray(rules + selector).toString()).apply()
        return true
    }

    fun remove(site: AeriSitePolicy.Site, selector: String) {
        if (site.privateMode) return
        val rules = selectors(site) - selector
        prefs.edit().apply {
            if (rules.isEmpty()) remove(site.origin) else putString(site.origin, JSONArray(rules).toString())
        }.apply()
    }

    private companion object {
        const val MAX_RULES = 64
        const val MAX_LENGTH = 1024
    }
}
