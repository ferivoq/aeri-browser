// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.text.Html
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import android.util.Xml
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.StringReader
import java.net.InetAddress
import java.net.URI
import java.util.Locale
import javax.net.ssl.HttpsURLConnection
import org.xmlpull.v1.XmlPullParser

/** Retrieves bounded public search sources without using the browser's cookies. */
internal object AeriResearch {
    data class Source(val title: String, val url: String, val excerpt: String, val iconUrl: String? = null)

    // These selectors describe the search provider's static HTML response.
    private val resultAnchor = Regex("""(?is)<a\s+([^>]*)>(.*?)</a\s*>""")
    private val classAttribute = Regex("""(?i)\bclass\s*=\s*["']([^"']*)["']""")
    private val linkAttribute = Regex("""(?i)\bhref\s*=\s*["']([^"']*)["']""")
    private val pageLandmark = Regex("""(?is)<(article|main)\b[^>]*>(.*?)</\1\s*>""")
    private val nonContent = Regex("""(?is)<!--.*?-->|<(script|style|noscript|template|nav|form|dialog|svg)\b[^>]*>.*?</\1\s*>""")
    private val iconLink = Regex("""(?is)<link\b([^>]*)>""")
    private val iconRel = Regex("""(?i)\brel\s*=\s*["']([^"']*)["']""")
    private val iconCache = LruCache<String, Bitmap>(38)

    suspend fun find(query: String, previous: List<Source> = emptyList()): List<Source> {
        val excluded = previous.mapNotNullTo(mutableSetOf()) { sourceKey(it.url) }
        val results = withContext(Dispatchers.IO) {
            val url = "https://html.duckduckgo.com/html/".toUri().buildUpon()
                .appendQueryParameter("q", query).build().toString()
            val fresh = selectSources(parseResults(read(url).orEmpty(), URI(url)), excluded)
            fresh.ifEmpty { selectSources(searchRss(query), excluded) }
        }
        return coroutineScope {
            results.map { source ->
                async(Dispatchers.IO) {
                    val html = read(source.url).orEmpty()
                    val article = pageLandmark.find(html)?.groupValues?.get(2) ?: html
                    val text = plainText(article.replace(nonContent, ""))
                    val excerpt = listOf(source.excerpt, text.take(1350))
                        .filter(String::isNotBlank).joinToString("\n")
                    val page = URI(source.url)
                    val icon = declaredIcons(page, html).firstOrNull()
                    source.copy(excerpt = excerpt, iconUrl = icon)
                }
            }.awaitAll().filter { it.excerpt.isNotBlank() }
        }
    }

    private fun parseResults(html: String, base: URI): List<Source> {
        val found = linkedMapOf<String, Source>()
        for (match in resultAnchor.findAll(html)) {
            val attributes = match.groupValues[1]
            val classes = classAttribute.find(attributes)?.groupValues?.get(1)?.split(' ').orEmpty()
            if ("result__a" !in classes && "result__snippet" !in classes) continue
            val href = linkAttribute.find(attributes)?.groupValues?.get(1) ?: continue
            val target = runCatching { base.resolve(plainText(href)).toString().toUri() }.getOrNull() ?: continue
            val address = if (target.host in setOf("duckduckgo.com", "html.duckduckgo.com")) {
                target.getQueryParameter("uddg").orEmpty()
            } else target.toString()
            if (publicAddress(address) == null) continue
            val text = plainText(match.groupValues[2])
            if (text.isBlank()) continue
            if ("result__a" in classes) {
                found.putIfAbsent(address, Source(text, address, ""))
            } else {
                found[address]?.let { source -> found[address] = source.copy(excerpt = text.take(500)) }
            }
        }
        return found.values.toList()
    }

    private fun searchRss(query: String): List<Source> {
        val url = "https://www.bing.com/search".toUri().buildUpon()
            .appendQueryParameter("q", query).appendQueryParameter("format", "rss").build().toString()
        val response = read(url, "application/rss+xml") ?: return emptyList()
        val results = runCatching {
            val parser = Xml.newPullParser()
            parser.setInput(StringReader(response))
            val sources = mutableListOf<Source>()
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType != XmlPullParser.START_TAG || parser.name != "item") continue
                val depth = parser.depth
                var title = ""
                var url = ""
                var description = ""
                while (parser.next() != XmlPullParser.END_DOCUMENT && parser.depth > depth) {
                    if (parser.eventType != XmlPullParser.START_TAG) continue
                    when (parser.name) {
                        "title" -> title = plainText(parser.nextText())
                        "link" -> url = parser.nextText()
                        "description" -> description = plainText(parser.nextText()).take(500)
                    }
                }
                if (title.isNotBlank() && publicAddress(url) != null) {
                    sources.add(Source(title, url, description))
                }
            }
            sources
        }.getOrDefault(emptyList())
        return results
    }

    /** Compare article addresses without changing the links saved or opened by the user. */
    fun sourceKey(url: String): String? {
        val uri = publicAddress(url)?.normalize() ?: return null
        val query = uri.rawQuery.orEmpty().split('&').filter { field ->
            val key = field.substringBefore('=').lowercase(Locale.ROOT)
            field.isNotEmpty() && !key.startsWith("utm_") && key != "gclid" && key != "fbclid"
        }.joinToString("&")
        val path = uri.rawPath.orEmpty().ifEmpty { "/" }
        return uri.host.lowercase(Locale.ROOT) + path + if (query.isEmpty()) "" else "?$query"
    }

    fun selectSources(results: List<Source>, excluded: Set<String>): List<Source> {
        val seen = excluded.toMutableSet()
        val fresh = results.filter { item -> sourceKey(item.url)?.let(seen::add) == true }
        val diverse = fresh.distinctBy { URI(it.url).host.lowercase(Locale.ROOT).removePrefix("www.") }.take(5)
        if (excluded.isEmpty() || diverse.size == 5) return diverse
        // A topic can have several useful pages on a single authoritative site.
        return (diverse + fresh.filterNot { it in diverse }.take(5 - diverse.size))
    }

    private fun plainText(html: String) = Html.fromHtml(html, Html.FROM_HTML_MODE_COMPACT).toString().trim()

    private fun declaredIcons(page: URI, html: String): Sequence<String> =
        iconLink.findAll(html.substringBefore("</head>", html).take(50_000))
            .mapNotNull { match ->
                val attributes = match.groupValues[1]
                val rel = iconRel.find(attributes)?.groupValues?.get(1).orEmpty()
                if (!rel.split(' ').any { it.equals("icon", true) || it.equals("apple-touch-icon", true) }) {
                    return@mapNotNull null
                }
                val href = linkAttribute.find(attributes)?.groupValues?.get(1) ?: return@mapNotNull null
                runCatching { page.resolve(plainText(href)).toString() }.getOrNull()?.takeIf {
                    publicAddress(it) != null && !it.substringBefore('?').endsWith(".svg", true)
                }
            }

    suspend fun favicon(source: Source): Bitmap? = withContext(Dispatchers.IO) {
        val fallback = URI(source.url).resolve("/favicon.ico").toString()
        listOfNotNull(source.iconUrl, fallback).distinct().firstNotNullOfOrNull(::loadIcon)
    }

    suspend fun bookmarkFavicon(origin: String): Bitmap? = withContext(Dispatchers.IO) {
        iconCache.get(origin)?.let { return@withContext it }
        val page = publicAddress(origin) ?: return@withContext null
        val html = readBytes(origin, "text/html", 50_000)?.toString(Charsets.UTF_8).orEmpty()
        (declaredIcons(page, html).distinct().take(3) + page.resolve("/favicon.ico").toString())
            .firstNotNullOfOrNull(::loadIcon)?.also { iconCache.put(origin, it) }
    }

    private fun loadIcon(url: String): Bitmap? {
        iconCache.get(url)?.let { return it }
        val bytes = readBytes(url, "image/*", 128_000) ?: return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth !in 1..1024 || bounds.outHeight !in 1..1024) return null
        bounds.inJustDecodeBounds = false
        bounds.inSampleSize = Integer.highestOneBit(
            (maxOf(bounds.outWidth, bounds.outHeight) / 48).coerceAtLeast(1),
        )
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)?.also { iconCache.put(url, it) }
    }

    private fun read(url: String, mediaType: String = "text/html"): String? =
        readBytes(url, mediaType, 512_000)?.toString(Charsets.UTF_8)

    private fun readBytes(url: String, mediaType: String, limit: Int): ByteArray? = runCatching {
        val address = publicAddress(url) ?: return null
        val addresses = InetAddress.getAllByName(address.host)
        if (addresses.isEmpty() || addresses.any(::nonPublic)) return null
        val connection = address.toURL().openConnection() as HttpsURLConnection
        connection.connectTimeout = 5500
        connection.readTimeout = 5500
        connection.instanceFollowRedirects = false
        connection.setRequestProperty("User-Agent",
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/130.0 Mobile Safari/537.36")
        connection.setRequestProperty("Accept", mediaType)
        try {
            if (connection.responseCode != HttpsURLConnection.HTTP_OK) return null
            val responseType = connection.contentType.orEmpty().substringBefore(';').lowercase()
            val acceptable = when (mediaType) {
                "image/*" -> responseType.startsWith("image/") || responseType == "application/octet-stream"
                "application/rss+xml" -> responseType in setOf(mediaType, "text/xml", "application/xml")
                else -> responseType == mediaType
            }
            if (!acceptable) return null
            val output = ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buffer = ByteArray(8192)
                while (output.size() < limit) {
                    val count = input.read(buffer, 0, minOf(buffer.size, limit - output.size()))
                    if (count < 0) break
                    output.write(buffer, 0, count)
                }
            }
            output.toByteArray()
        } finally {
            connection.disconnect()
        }
    }.getOrNull()

    fun publicAddress(url: String): URI? = runCatching { URI(url) }.getOrNull()?.takeIf {
        it.scheme.equals("https", ignoreCase = true) && it.host?.contains('.') == true &&
            it.rawUserInfo == null && (it.port == -1 || it.port == 443)
    }

    private fun nonPublic(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress
        ) return true
        val octets = address.address
        val first = octets[0].toInt() and 0xff
        val second = octets[1].toInt() and 0xff
        return if (octets.size == 4) first == 0 || first >= 224 || first == 100 && second in 64..127
        else first and 0xfe == 0xfc
    }
}
