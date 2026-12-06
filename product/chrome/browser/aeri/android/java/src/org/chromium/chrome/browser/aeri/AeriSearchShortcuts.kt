// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import java.util.Locale
import org.chromium.url.GURL
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Resolves user-configured bangs on the device before submitting an ordinary search. */
@SuppressLint("UseKtx") // Aeri uses the Java AndroidX Core library.
internal class AeriSearchShortcuts(context: Context) {
    data class Shortcut(val key: String, val template: String) {
        val destination: GURL by lazy { GURL(template.replace("%s", "aeri-search")) }
    }

    data class Match(val shortcut: Shortcut, val query: String) {
        val url: String get() = if (query.isBlank()) shortcut.destination.origin.spec
            else GURL(shortcut.template.replace("%s", Uri.encode(query))).spec
    }

    private val preferences = context.getSharedPreferences("aeri_search_shortcuts", Context.MODE_PRIVATE)

    fun entries(): List<Shortcut> {
        val saved = try {
            JSONObject(preferences.getString("bang_changes", "{}") ?: "{}")
        } catch (_: JSONException) {
            JSONObject()
        }
        val legacy = if (!preferences.contains("bang_changes")) try {
            preferences.getString("shortcuts", null)?.let(::JSONObject)
        } catch (_: JSONException) {
            null
        } else null
        val changes = saved.optJSONObject("overrides") ?: legacy
        val removed = saved.optJSONArray("removed")
        val disabled = if (legacy != null) {
            previousKeys.filterNot(legacy::has).toSet()
        } else {
            (0 until (removed?.length() ?: 0)).mapNotNull { removed?.optString(it) }.toSet()
        }
        val overrides = changes?.keys()?.asSequence()?.mapNotNull { key ->
            create(key, changes.optString(key))
        }?.toList().orEmpty()
        return (overrides + defaults.filterNot { it.key in disabled })
            .distinctBy(Shortcut::key).sortedBy(Shortcut::key)
    }

    fun store(shortcuts: List<Shortcut>) {
        val keys = shortcuts.mapTo(mutableSetOf(), Shortcut::key)
        val overrides = shortcuts.filter { defaultTemplates[it.key] != it.template }
        val saved = JSONObject()
            .put("overrides", JSONObject(overrides.associate { it.key to it.template }))
            .put("removed", JSONArray(defaultTemplates.keys.filterNot { it in keys }))
        preferences.edit().remove("shortcuts").putString("bang_changes", saved.toString()).apply()
    }

    fun reset() {
        preferences.edit().remove("shortcuts").remove("bang_changes").apply()
    }

    companion object {
        private val keyPattern = Regex("[a-z0-9][a-z0-9_-]{0,31}")
        private val draftPattern = Regex("!([a-zA-Z0-9_-]{0,32})")
        private val bang = Regex("(?<!\\S)!([a-zA-Z0-9][a-zA-Z0-9_-]{0,31})(?!\\S)")
        private val previousKeys = setOf("ddg", "g", "gh", "imdb", "mdn", "r", "w", "yt")
        private val defaults = buildList {
            fun site(template: String, vararg keys: String) {
                keys.forEach { add(Shortcut(it, template)) }
            }

            site("https://duckduckgo.com/?q=%s", "ddg", "duckduckgo")
            site("https://www.google.com/search?q=%s", "g", "google")
            site("https://www.google.com/search?tbm=isch&q=%s", "gi", "googleimages")
            site("https://duckduckgo.com/?iax=images&ia=images&q=%s", "i", "images")
            site("https://www.google.com/maps/search/?api=1&query=%s", "gm", "gmaps", "maps")
            site("https://news.google.com/search?q=%s", "gn", "gnews")
            site("https://scholar.google.com/scholar?q=%s", "gs", "scholar")
            site("https://translate.google.com/?sl=auto&tl=en&text=%s&op=translate", "gt", "gtranslate")
            site("https://www.bing.com/search?q=%s", "b", "bing")
            site("https://search.brave.com/search?q=%s", "brave")
            site("https://www.startpage.com/sp/search?query=%s", "sp", "startpage")

            site("https://en.wikipedia.org/w/index.php?search=%s", "w", "wikipedia")
            site("https://hu.wikipedia.org/w/index.php?search=%s", "whu", "wphu")
            site("https://en.wiktionary.org/w/index.php?search=%s", "wikt", "wiktionary")
            site("https://commons.wikimedia.org/w/index.php?search=%s", "commons")
            site("https://www.wolframalpha.com/input?i=%s", "wa", "wolfram")
            site("https://www.merriam-webster.com/dictionary/%s", "mw")
            site("https://www.oed.com/search/dictionary/?scope=Entries&q=%s", "oed")
            site("https://pubmed.ncbi.nlm.nih.gov/?term=%s", "pm", "pubmed")
            site("https://arxiv.org/search/?query=%s&searchtype=all", "arxiv")
            site("https://www.openstreetmap.org/search?query=%s", "osm", "openstreetmap")
            site("https://archive.org/search?query=%s", "ia", "archive")

            site("https://github.com/search?q=%s", "gh", "github")
            site("https://gitlab.com/search?search=%s", "gl", "gitlab")
            site("https://stackoverflow.com/search?q=%s", "so", "stackoverflow")
            site("https://developer.mozilla.org/en-US/search?q=%s", "mdn")
            site("https://www.npmjs.com/search?q=%s", "npm")
            site("https://pypi.org/search/?q=%s", "pypi")
            site("https://crates.io/search?q=%s", "crates")
            site("https://docs.rs/releases/search?query=%s", "docsrs")
            site("https://search.maven.org/search?q=%s", "maven")
            site("https://developer.android.com/s/results?q=%s", "androiddev")
            site("https://wiki.archlinux.org/index.php?search=%s", "aw", "archwiki")
            site("https://aur.archlinux.org/packages?K=%s", "aur")
            site("https://flathub.org/apps/search?q=%s", "flathub")

            site("https://www.youtube.com/results?search_query=%s", "yt", "youtube")
            site("https://music.youtube.com/search?q=%s", "ytm")
            site("https://open.spotify.com/search/%s", "spotify")
            site("https://bandcamp.com/search?q=%s", "bc", "bandcamp")
            site("https://soundcloud.com/search?q=%s", "sc", "soundcloud")
            site("https://www.twitch.tv/search?term=%s", "tw", "twitch")
            site("https://www.imdb.com/find/?q=%s", "imdb")
            site("https://www.themoviedb.org/search?query=%s", "tmdb")
            site("https://letterboxd.com/search/%s/", "lb", "letterboxd")
            site("https://anilist.co/search/anime?search=%s", "anilist")
            site("https://myanimelist.net/anime.php?q=%s", "mal", "myanimelist")
            site("https://store.steampowered.com/search/?term=%s", "steam")
            site("https://itch.io/search?q=%s", "itch")
            site("https://www.reddit.com/search/?q=%s", "r", "reddit")
            site("https://bsky.app/search?q=%s", "bsky", "bluesky")
            site("https://x.com/search?q=%s", "x", "twitter")
            site("https://news.ycombinator.com/from?site=%s", "hnsite")
            site("https://hn.algolia.com/?q=%s", "hn")

            site("https://www.amazon.com/s?k=%s", "a", "amazon")
            site("https://www.amazon.de/s?k=%s", "ade", "amazonde")
            site("https://www.ebay.com/sch/i.html?_nkw=%s", "e", "ebay")
            site("https://www.etsy.com/search?q=%s", "etsy")
            site("https://www.arukereso.hu/CategorySearch.php?st=%s", "arukereso")
            site("https://www.goodreads.com/search?q=%s", "gr", "goodreads")
            site("https://www.isfdb.org/cgi-bin/se.cgi?arg=%s&type=All+Titles", "isfdb")
        }
        private val defaultTemplates = defaults.associate { it.key to it.template }

        fun keyword(raw: String): String? =
            raw.trim().removePrefix("!").lowercase(Locale.ROOT).takeIf(keyPattern::matches)

        fun draftPrefix(text: CharSequence): String? =
            draftPattern.matchEntire(text.trimStart())?.groupValues?.get(1)

        fun create(rawKey: String, rawTemplate: String): Shortcut? {
            val key = keyword(rawKey) ?: return null
            val template = rawTemplate.trim()
            if (template.length > 2048) return null
            val placeholder = template.indexOf("%s")
            if (placeholder < 0 || placeholder != template.lastIndexOf("%s")) return null
            val authorityStart = template.indexOf("://") + 3
            if (authorityStart < 3) return null
            val pathStart = template.indexOfAny(charArrayOf('/', '?', '#'), authorityStart)
            if (pathStart <= authorityStart || placeholder < pathStart ||
                template.any { it.isWhitespace() || it == '\\' }) return null

            val shortcut = Shortcut(key, template)
            val url = shortcut.destination
            return shortcut.takeIf {
                url.isValid && (url.scheme == "https" || url.scheme == "http") && url.host.isNotEmpty() &&
                    url.username.isEmpty() && url.password.isEmpty()
            }
        }

        fun resolve(value: String, shortcuts: List<Shortcut>): Match? {
            val query = value.trim()
            for (token in bang.findAll(query)) {
                val key = token.groupValues[1]
                val shortcut = shortcuts.firstOrNull { it.key.equals(key, ignoreCase = true) } ?: continue
                val before = query.substring(0, token.range.first).trimEnd()
                val after = query.substring(token.range.last + 1).trimStart()
                val separated = if (before.isNotEmpty() && after.isNotEmpty()) "$before $after" else before + after
                return Match(shortcut, separated)
            }
            return null
        }
    }
}
