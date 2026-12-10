// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale

/** Owns one resumable update in the application's private download directory. */
@SuppressLint("UseKtx") // This target uses AndroidX Core without its Kotlin extensions.
internal class AeriUpdateDownload(private val context: Context) {
    companion object {
        private const val DIRECTORY = "aeri-updates"
        private const val APK = "application/vnd.android.package-archive"
        private val mutation = Mutex()
        private val digestPattern = Regex("[0-9a-f]{64}")

        fun isUpgrade(installed: PackageInfo, candidate: PackageInfo, version: String): Boolean =
            candidate.packageName == installed.packageName && candidate.versionName == version &&
                candidate.longVersionCode > installed.longVersionCode
    }

    data class Pending(val id: Long, val version: String, val filename: String, val size: Long, val sha256: String)
    sealed interface Status {
        data class Downloading(val bytes: Long, val waiting: Boolean) : Status
        data object Complete : Status
        data object Failed : Status
    }
    class InvalidPackage : IOException()

    private val preferences = context.getSharedPreferences("aeri_update_download", Context.MODE_PRIVATE)
    private val manager get() = context.getSystemService(DownloadManager::class.java) ?: throw IOException("Downloads unavailable")

    suspend fun pending(): Pending? = withContext(Dispatchers.IO) {
        mutation.withLock {
            val pending = readPending() ?: return@withLock null
            val installed = AeriUpdates.installedVersion(context) ?: return@withLock null
            if (!AeriUpdates.isNewer(pending.version, installed) || statusNow(pending) == Status.Failed) {
                remove(pending)
                return@withLock null
            }
            pending
        }
    }

    private fun readPending(): Pending? {
        val id = preferences.getLong("id", -1)
        if (id <= 0) return null
        val version = preferences.getString("version", null)?.takeIf(AeriUpdates::isStableVersion) ?: return null
        val abi = AeriUpdates.preferredArchitecture() ?: return null
        val digest = preferences.getString("sha256", null)?.takeIf(digestPattern::matches) ?: return null
        val size = preferences.getLong("size", 0).takeIf { it in 1..AeriUpdates.MAX_APK_BYTES } ?: return null
        return Pending(id, version, "Aeri-$version-${abi.filenameSuffix}.apk", size, digest)
    }

    private fun file(pending: Pending): File {
        val directory = context.getExternalFilesDir(DIRECTORY) ?: throw IOException("Storage unavailable")
        return File(directory, pending.filename)
    }

    suspend fun start(release: AeriUpdates.Release): Pending = withContext(Dispatchers.IO + NonCancellable) {
        mutation.withLock {
            val previous = readPending()
            if (previous != null) {
                if (previous.version == release.version && previous.sha256 == release.sha256 && previous.size == release.size &&
                    statusNow(previous) != Status.Failed) return@withLock previous
                remove(previous)
            }
            val destination = Pending(-1, release.version, release.filename, release.size, release.sha256)
            val stale = file(destination)
            if (stale.exists() && !stale.delete()) throw IOException("Could not clear previous APK")
            val request = DownloadManager.Request(Uri.parse(release.url))
                .setTitle(release.filename)
                .setMimeType(APK)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
                .setDestinationInExternalFilesDir(context, DIRECTORY, release.filename)
            val id = manager.enqueue(request)
            if (id <= 0) throw IOException("Download could not start")
            if (!preferences.edit().putLong("id", id).putString("version", release.version)
                    .putLong("size", release.size).putString("sha256", release.sha256).commit()) {
                manager.remove(id)
                throw IOException("Could not save update progress")
            }
            destination.copy(id = id)
        }
    }

    suspend fun status(pending: Pending): Status = withContext(Dispatchers.IO) { statusNow(pending) }

    private fun statusNow(pending: Pending): Status =
        manager.query(DownloadManager.Query().setFilterById(pending.id))?.use { cursor ->
            if (!cursor.moveToFirst()) return@use Status.Failed
            when (val state = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))) {
                DownloadManager.STATUS_PENDING, DownloadManager.STATUS_PAUSED, DownloadManager.STATUS_RUNNING -> {
                    val downloaded = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                    Status.Downloading(downloaded.coerceIn(0, pending.size), state != DownloadManager.STATUS_RUNNING)
                }
                DownloadManager.STATUS_SUCCESSFUL -> Status.Complete
                else -> Status.Failed
            }
        } ?: Status.Failed

    suspend fun cancel(pending: Pending) = withContext(Dispatchers.IO + NonCancellable) {
        mutation.withLock { if (readPending()?.id == pending.id) remove(pending) }
    }

    private fun remove(pending: Pending) {
        manager.remove(pending.id)
        if (!preferences.edit().clear().commit()) throw IOException("Could not clear update progress")
    }

    @Suppress("DEPRECATION") // These PackageManager overloads also work on Android 10–12.
    suspend fun verifiedInstallIntent(pending: Pending): Intent = withContext(Dispatchers.IO) {
        val apk = file(pending)
        if (statusNow(pending) != Status.Complete || apk.length() != pending.size) throw InvalidPackage()
        val digest = MessageDigest.getInstance("SHA-256")
        apk.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                if (total > pending.size) throw InvalidPackage()
                digest.update(buffer, 0, count)
            }
            if (total != pending.size) throw InvalidPackage()
        }
        val checksum = digest.digest().joinToString("") { "%02x".format(Locale.ROOT, it) }
        if (checksum != pending.sha256) throw InvalidPackage()
        val pm = context.packageManager
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val installed = pm.getPackageInfo(context.packageName, flags)
        val candidate = pm.getPackageArchiveInfo(apk.absolutePath, flags) ?: throw InvalidPackage()
        val signers = installed.signingInfo?.apkContentsSigners?.toSet().orEmpty()
        if (!isUpgrade(installed, candidate, pending.version) || signers.isEmpty() ||
            candidate.signingInfo?.apkContentsSigners?.toSet() != signers) throw InvalidPackage()

        val uri = FileProvider.getUriForFile(context, "${context.packageName}.FileProvider", apk)
        Intent(Intent.ACTION_VIEW).setDataAndType(uri, APK).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}
