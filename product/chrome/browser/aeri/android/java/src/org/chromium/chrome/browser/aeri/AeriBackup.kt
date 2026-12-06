// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import org.chromium.url.GURL
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException

/** User-selected regular browsing data that can travel between installations. */
internal object AeriBackup {
    private const val VERSION = 2
    private const val MAX_BYTES = 16 * 1024 * 1024
    private const val MAX_ITEMS = 4_000

    data class Data(
        val wallpaper: Boolean,
        val barStyle: AeriPreferences.BarStyle,
        val barVisibility: AeriPreferences.BarVisibility,
        val quietToasts: Boolean,
        val engine: String,
        val reader: AeriReader.Appearance,
        val summarize: Boolean,
        val research: Boolean,
        val blocking: Boolean,
        val lists: Set<AeriAdBlock.FilterList>,
        val pins: List<AeriSettingsActions.Pin>,
        val overrides: Map<String, Int>?,
        val library: AeriLibraryBackup?,
    ) {
        fun restoreSettings(context: Context, prefs: AeriPreferences) {
            prefs.wallpaperColors = wallpaper
            prefs.barStyle = barStyle
            prefs.barVisibility = barVisibility.takeUnless {
                barStyle == AeriPreferences.BarStyle.CLASSIC && it == AeriPreferences.BarVisibility.ADDRESS_PILL
            } ?: AeriPreferences.BarVisibility.HIDDEN
            prefs.hideOptionalToasts = quietToasts
            prefs.summarizePages = summarize
            prefs.searchForMe = research
            AeriReader(context).restoreAppearance(reader)
            AeriAdBlock.get(context).restore(blocking, lists)
            overrides?.let { AeriSitePolicy.get(context).restoreOverrides(it) }
        }
    }

    fun capture(
        context: Context, prefs: AeriPreferences, engine: String,
        pins: List<AeriToolbar.Suggestion>, includeSites: Boolean,
    ): Data {
        val blocker = AeriAdBlock.get(context)
        return Data(
            prefs.wallpaperColors, prefs.barStyle, prefs.barVisibility, prefs.hideOptionalToasts,
            engine, AeriReader(context).backupAppearance(), prefs.summarizePages, prefs.searchForMe,
            blocker.enabled, AeriAdBlock.FilterList.entries.filter(blocker::isSelected).toSet(),
            prefs.orderedPins(pins).map { AeriSettingsActions.Pin(it.label, it.value) },
            if (includeSites) AeriSitePolicy.get(context).backupOverrides() else null,
            AeriLibraryBackup.capture(context),
        )
    }

    fun write(resolver: ContentResolver, uri: Uri, data: Data) {
        val reader = data.reader
        val root = JSONObject()
            .put("format", "aeri-backup")
            .put("version", VERSION)
            .put("toolbar", JSONObject()
                .put("wallpaper", data.wallpaper)
                .put("style", data.barStyle.name)
                .put("visibility", data.barVisibility.name)
                .put("quiet_toasts", data.quietToasts))
            .put("engine", data.engine)
            .put("reader", JSONObject()
                .put("palette", reader.palette).put("face", reader.face).put("width", reader.width)
                .put("size", reader.size).put("spacing", reader.spacing))
            .put("ai", JSONObject().put("summarize", data.summarize).put("research", data.research))
            .put("filters", JSONObject().put("enabled", data.blocking)
                .put("lists", JSONArray(data.lists.map { it.name })))
            .put("pins", JSONArray(data.pins.map { JSONObject().put("title", it.title).put("url", it.url) }))
            .put("library", requireNotNull(data.library).toJson())
        data.overrides?.let { root.put("sites", JSONObject(it)) }
        val bytes = root.toString().toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_BYTES || data.pins.size > MAX_ITEMS ||
            (data.overrides?.size ?: 0) > MAX_ITEMS) throw IOException("Backup too large")
        val output = resolver.openOutputStream(uri, "wt") ?: throw IOException("Backup is not writable")
        output.use { it.write(bytes) }
    }

    fun read(resolver: ContentResolver, uri: Uri): Data {
        val input = resolver.openInputStream(uri) ?: throw IOException("Backup is not readable")
        val bytes = input.use {
            val buffer = java.io.ByteArrayOutputStream()
            val chunk = ByteArray(8192)
            while (true) {
                val count = it.read(chunk)
                if (count < 0) break
                if (buffer.size() + count > MAX_BYTES) throw IOException("Backup too large")
                buffer.write(chunk, 0, count)
            }
            buffer.toByteArray()
        }
        val root = JSONObject(bytes.toString(Charsets.UTF_8))
        val version = root.getInt("version")
        if (root.getString("format") != "aeri-backup" || version !in 1..VERSION) {
            throw JSONException("Unsupported backup")
        }
        val toolbar = root.getJSONObject("toolbar")
        val reader = root.getJSONObject("reader")
        val ai = root.getJSONObject("ai")
        val filter = root.getJSONObject("filters")
        val lists = filter.getJSONArray("lists")
        val pins = root.getJSONArray("pins")
        val sites = if (root.has("sites")) root.getJSONObject("sites") else null
        if (pins.length() > MAX_ITEMS || (sites?.length() ?: 0) > MAX_ITEMS ||
            lists.length() > AeriAdBlock.FilterList.entries.size) throw JSONException("Too many entries")
        val listNames = List(lists.length(), lists::getString).toSet()
        return Data(
            toolbar.getBoolean("wallpaper"),
            AeriPreferences.BarStyle.valueOf(toolbar.getString("style")),
            AeriPreferences.BarVisibility.valueOf(toolbar.getString("visibility")),
            toolbar.getBoolean("quiet_toasts"),
            root.getString("engine"),
            AeriReader.Appearance(reader.getString("palette"), reader.getString("face"),
                reader.getString("width"), reader.getInt("size"), reader.getInt("spacing")),
            ai.getBoolean("summarize"), ai.getBoolean("research"), filter.getBoolean("enabled"),
            AeriAdBlock.FilterList.entries.filter { it.name in listNames }.toSet(),
            (0 until pins.length()).mapNotNull { index ->
                val pin = pins.getJSONObject(index)
                val url = GURL(pin.getString("url"))
                if (url.isValid && (url.scheme == "http" || url.scheme == "https")) {
                    AeriSettingsActions.Pin(pin.getString("title").take(1024).ifBlank { url.host }, url.spec)
                } else null
            }.distinctBy { it.url },
            sites?.let { entry -> entry.keys().asSequence().associateWith(entry::getInt) },
            if (version >= 2) AeriLibraryBackup.fromJson(root.getJSONObject("library")) else null,
        )
    }
}
