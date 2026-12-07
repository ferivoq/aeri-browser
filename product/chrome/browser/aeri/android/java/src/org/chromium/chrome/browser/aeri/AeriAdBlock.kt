// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.AtomicFile
import org.chromium.url.GURL
import java.io.File
import java.io.IOException
import java.net.URI
import java.util.concurrent.Executors
import javax.net.ssl.HttpsURLConnection

private const val UBLOCK_FILTERS = "https://ublockorigin.github.io/uAssetsCDN/filters"
private const val UBLOCK_THIRDPARTY = "https://ublockorigin.github.io/uAssets/thirdparties"
private const val MAX_LIST_BYTES = 20 * 1024 * 1024
private const val REFRESH_PERIOD_MS = 24 * 60 * 60 * 1000L

/** Application-wide list preferences and cache. Only the native matcher sees browsing requests. */
@SuppressLint("UseKtx") // Chromium's AndroidX dependency lacks the Core KTX extensions.
internal class AeriAdBlock private constructor(context: Context) {
    enum class FilterList(val title: Int, vararg val sources: String) {
        UBLOCK(R.string.aeri_filters_ublock,
            "$UBLOCK_FILTERS/filters.min.txt",
            "$UBLOCK_FILTERS/privacy.min.txt",
            "$UBLOCK_FILTERS/badware.min.txt",
            "$UBLOCK_FILTERS/unbreak.min.txt",
            "$UBLOCK_FILTERS/quick-fixes.min.txt",
        ),
        EASYLIST(R.string.aeri_filters_easylist, "$UBLOCK_THIRDPARTY/easylist.txt"),
        EASYPRIVACY(R.string.aeri_filters_easyprivacy, "$UBLOCK_THIRDPARTY/easyprivacy.txt"),
        PETER_LOWE(R.string.aeri_filters_peter_lowe,
            "https://pgl.yoyo.org/adservers/serverlist.php?hostformat=hosts&showintro=1&mimetype=plaintext"),
        URLHAUS(R.string.aeri_filters_urlhaus,
            "https://malware-filter.gitlab.io/urlhaus-filter/urlhaus-filter-vivaldi-online.txt"),
        COOKIE_NOTICES(R.string.aeri_filters_cookie_notices,
            "$UBLOCK_FILTERS/annoyances-cookies.txt",
            "https://ublockorigin.github.io/uAssetsCDN/thirdparties/easylist-cookies.txt"),
        ;

        fun category(index: Int) = when (this) {
            UBLOCK -> listOf(1, 2, 8, 3, 3)[index]
            EASYLIST, PETER_LOWE -> 1
            EASYPRIVACY -> 2
            COOKIE_NOTICES -> 4
            URLHAUS -> 8
        }
    }

    private val preferences = context.getSharedPreferences("aeri_content_blocking", Context.MODE_PRIVATE)
    private val directory = File(context.filesDir, "aeri-filter-lists")
    private val main = Handler(Looper.getMainLooper())
    private val downloads = Executors.newSingleThreadExecutor()
    private val observers = mutableSetOf<() -> Unit>()
    private var refreshAgain = false
    private var cosmetic = AeriCookieFilters.empty()
    private var loadGeneration = 0

    var enabled = preferences.getBoolean("enabled", true)
        private set
    var rules = 0
        private set
    var updating = false
        private set
    var updateFailed = false
        private set

    init {
        if (enabled) {
            loadRules(keepPrevious = false)
            refresh(force = false)
        }
    }

    fun observe(observer: () -> Unit): () -> Unit {
        observers += observer
        observer()
        return { observers -= observer }
    }

    fun isSelected(list: FilterList) = preferences.getBoolean(list.name, true)

    fun summary(context: Context): String = when {
        !enabled -> context.getString(R.string.aeri_filter_off)
        updating -> context.getString(R.string.aeri_filter_updating)
        rules > 0 -> context.resources.getQuantityString(R.plurals.aeri_filter_rules, rules, rules)
        updateFailed -> context.getString(R.string.aeri_filter_partial_update)
        else -> context.getString(R.string.aeri_filter_no_rules)
    }

    fun setEnabled(value: Boolean) {
        if (enabled == value) return
        enabled = value
        preferences.edit().putBoolean("enabled", value).apply()
        loadRules(keepPrevious = false)
        if (value) refresh(force = false)
    }

    fun restore(enabled: Boolean, selected: Set<FilterList>) {
        val edit = preferences.edit().putBoolean("enabled", enabled)
        FilterList.entries.forEach { edit.putBoolean(it.name, it in selected) }
        edit.apply()
        this.enabled = enabled
        loadRules(keepPrevious = false)
        if (enabled) refresh(force = false)
    }

    fun select(list: FilterList, selected: Boolean) {
        if (isSelected(list) == selected) return
        preferences.edit().putBoolean(list.name, selected).apply()
        if (enabled) {
            loadRules(keepPrevious = false)
            refresh(force = false)
        } else {
            notifyObservers()
        }
    }

    fun refresh(force: Boolean = true) {
        val selected = sources()
        if (!enabled || selected.isEmpty()) return
        if (updating) {
            refreshAgain = true
            return
        }
        updating = true
        updateFailed = false
        notifyObservers()
        downloads.execute {
            var changed = false
            var failed = false
            val now = System.currentTimeMillis()
            directory.mkdirs()
            for ((url, file) in selected) {
                if (!force && file.isFile && now - file.lastModified() in 0..REFRESH_PERIOD_MS) continue
                try {
                    download(url, file)
                    changed = true
                } catch (_: IOException) {
                    failed = true
                }
            }
            main.post {
                updating = false
                updateFailed = failed && enabled
                if (changed && enabled) loadRules(keepPrevious = true) else notifyObservers()
                if (refreshAgain) {
                    refreshAgain = false
                    refresh(force = false)
                }
            }
        }
    }

    fun cookieSelectors(url: GURL) = cosmetic.forHost(url.host)

    private data class Source(val url: String, val file: File, val category: Int)

    private fun sources(): List<Source> = FilterList.entries.filter(::isSelected).flatMap { list ->
        list.sources.mapIndexed { index, url ->
            Source(url, File(directory, "${list.name}-$index.txt"), list.category(index))
        }
    }

    private fun loadRules(keepPrevious: Boolean) {
        if (!keepPrevious) rules = 0
        val selected = if (enabled) sources() else emptyList()
        val generation = ++loadGeneration
        val paths = selected.map { it.file.absolutePath }.toTypedArray()
        val categories = selected.map(Source::category).toIntArray()
        AeriAdBlockBridge.load(paths, categories, enabled, keepPrevious) { count ->
            rules = count
            notifyObservers()
        }
        val cookieFiles = selected.filter { it.category == 4 }.map(Source::file)
        if (cookieFiles.isEmpty()) {
            cosmetic = AeriCookieFilters.empty()
        } else {
            downloads.execute {
                val filters = AeriCookieFilters.read(cookieFiles)
                main.post {
                    if (generation == loadGeneration) {
                        cosmetic = filters
                        notifyObservers()
                    }
                }
            }
        }
        notifyObservers()
    }

    private fun notifyObservers() = observers.toList().forEach { it() }

    private fun download(url: String, file: File) {
        val connection = URI.create(url).toURL().openConnection() as HttpsURLConnection
        connection.connectTimeout = 8_000
        connection.readTimeout = 12_000
        connection.instanceFollowRedirects = false
        connection.setRequestProperty("Accept", "text/plain, application/octet-stream")
        try {
            if (connection.responseCode != HttpsURLConnection.HTTP_OK ||
                connection.contentLength > MAX_LIST_BYTES ||
                connection.contentType?.startsWith("text/html", ignoreCase = true) == true
            ) throw IOException("Invalid filter list response")
            val cache = AtomicFile(file)
            val output = cache.startWrite()
            try {
                val bytes = connection.inputStream.use { input ->
                    val buffer = ByteArray(16 * 1024)
                    var total = 0
                    while (true) {
                        val count = input.read(buffer)
                        if (count == -1) break
                        total += count
                        if (total > MAX_LIST_BYTES) throw IOException("Filter list size limit exceeded")
                        output.write(buffer, 0, count)
                    }
                    total
                }
                if (bytes == 0) throw IOException("Empty filter list")
                cache.finishWrite(output)
            } catch (error: IOException) {
                cache.failWrite(output)
                throw error
            }
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        private var instance: AeriAdBlock? = null

        fun get(context: Context): AeriAdBlock =
            instance ?: AeriAdBlock(context.applicationContext).also { instance = it }
    }
}
