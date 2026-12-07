// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Environment
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/** Release checks for the public Android distribution. */
internal object AeriUpdates {
    private const val REPOSITORY = "ferivoq/aeri-browser"
    private const val MAX_METADATA_BYTES = 512 * 1024
    private val versionPattern = Regex("""(?:0|[1-9][0-9]*)(?:\.(?:0|[1-9][0-9]*)){2}""")
    private val digestPattern = Regex("""sha256:[0-9a-f]{64}""", RegexOption.IGNORE_CASE)

    private val enginePattern = Regex("""(?:0|[1-9][0-9]*)(?:\.(?:0|[1-9][0-9]*)){3}""")
    private const val ENGINE_PREFIX = "Chromium engine: "
    private const val IMPORTANT_MARKER = "<!-- aeri:update-important -->"

    data class Release(
        val version: String,
        val filename: String,
        val url: String,
        val size: Long,
        val engine: String?,
        val important: Boolean,
    )
    class RateLimited : IOException()

    enum class Architecture(val abi: String, val filenameSuffix: String) {
        ARM64("arm64-v8a", "arm64"),
        X86_64("x86_64", "x86_64"),
    }

    private fun preferredArchitecture() = Build.SUPPORTED_ABIS.firstNotNullOfOrNull { abi ->
        Architecture.entries.firstOrNull { it.abi == abi }
    }

    fun isStableVersion(version: String) = versionPattern.matches(version)

    @Suppress("DEPRECATION") // The int-flags overload works on Android 10 and 11.
    fun installedVersion(context: Context): String? {
        if (context.packageName != "org.aeribrowser" ||
            context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0 ||
            preferredArchitecture() == null) return null
        return context.packageManager.getPackageInfo(context.packageName, 0).versionName
            ?.takeIf(::isStableVersion)
    }

    fun shouldPrompt(release: Release, installed: String, installedEngine: String): Boolean =
        isNewer(release.version, installed) && (release.important || release.hasNewerEngine(installedEngine))

    fun Release.hasNewerEngine(installed: String): Boolean =
        engine != null && enginePattern.matches(installed) && compareVersions(engine, installed)

    fun isNewer(candidate: String, installed: String): Boolean {
        require(isStableVersion(candidate) && isStableVersion(installed))
        return compareVersions(candidate, installed)
    }

    private fun compareVersions(candidate: String, installed: String): Boolean {
        for ((new, old) in candidate.split('.').zip(installed.split('.'))) {
            if (new.length != old.length) return new.length > old.length
            if (new != old) return new > old
        }
        return false
    }

    @JvmOverloads
    fun parseRelease(json: JSONObject, architecture: Architecture = Architecture.ARM64): Release {
        if (json.opt("draft") != false || json.opt("prerelease") != false) {
            throw JSONException("Expected a published stable release")
        }
        val tag = json.getString("tag_name")
        val version = tag.removePrefix("v")
        if (tag != "v$version" || !isStableVersion(version) || json.optString("published_at").isBlank() ||
            json.isNull("published_at")) throw JSONException("Invalid stable release")
        val filename = "Aeri-$version-${architecture.filenameSuffix}.apk"
        val url = "https://github.com/$REPOSITORY/releases/download/$tag/$filename"
        val assets = json.getJSONArray("assets")
        val notes = json.optString("body", "").lineSequence().map(String::trim).toList()
        val engine = notes.filter { it.startsWith(ENGINE_PREFIX) }.singleOrNull()
            ?.removePrefix(ENGINE_PREFIX)?.takeIf(enginePattern::matches)
        val important = IMPORTANT_MARKER in notes
        var release: Release? = null
        for (index in 0 until assets.length()) {
            val asset = assets.getJSONObject(index)
            if (asset.optString("name") != filename) continue
            val bytes = asset.opt("size")
            val size = if (bytes is Long) bytes else (bytes as? Int)?.toLong() ?: 0L
            if (release != null || asset.optString("state") != "uploaded" || size <= 0 ||
                asset.optString("browser_download_url") != url ||
                !digestPattern.matches(asset.optString("digest"))) throw JSONException("Invalid release APK")
            release = Release(version, filename, url, size, engine, important)
        }
        return release ?: throw JSONException("Missing release APK")
    }

    suspend fun latest(): Release? = withContext(Dispatchers.IO) {
        val architecture = preferredArchitecture() ?: return@withContext null
        val connection = URL("https://api.github.com/repos/$REPOSITORY/releases/latest")
            .openConnection() as HttpsURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 10000
            connection.readTimeout = 10000
            connection.setRequestProperty("Accept", "application/vnd.github+json")
            connection.setRequestProperty("User-Agent", "Aeri-Browser")
            connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            when (val status = connection.responseCode) {
                200 -> Unit
                404 -> return@withContext null
                429 -> throw RateLimited()
                403 -> if (connection.getHeaderField("X-RateLimit-Remaining") == "0" ||
                    connection.getHeaderField("Retry-After") != null) throw RateLimited() else throw IOException("HTTP 403")
                else -> throw IOException("HTTP $status")
            }
            val contents = ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (contents.size() + count > MAX_METADATA_BYTES) throw JSONException("Oversized metadata")
                    contents.write(buffer, 0, count)
                }
            }
            parseRelease(JSONObject(contents.toString("UTF-8")), architecture)
        } finally {
            connection.disconnect()
        }
    }

    @SuppressLint("UseKtx") // Chromium's AndroidX dependency lacks the Core KTX extensions.
    suspend fun download(context: Context, release: Release): Boolean = withContext(Dispatchers.IO) {
        val manager = context.getSystemService(DownloadManager::class.java) ?: return@withContext false
        try {
            val request = DownloadManager.Request(Uri.parse(release.url))
                .setTitle(release.filename)
                .setMimeType("application/vnd.android.package-archive")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, release.filename)
            manager.enqueue(request) > 0
        } catch (_: RuntimeException) {
            // The system Downloads provider or public destination can be unavailable.
            false
        }
    }
}
