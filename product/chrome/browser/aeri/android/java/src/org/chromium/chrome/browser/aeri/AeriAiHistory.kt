// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.content.Context
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Device-local transcripts. Only successful replies from regular AI tabs reach this store. */
internal object AeriAiHistory {
    data class Item @JvmOverloads constructor(
        val id: String, val title: String, val updatedAt: Long, val summary: Boolean, val external: Boolean,
        val preview: String = "", val turnCount: Int = 0,
    )
    data class Talk(
        val item: Item, val answer: String, val turns: List<Pair<String, String>>,
        val sources: List<AeriResearch.Source>,
    )

    private const val MAX_TALKS = 80
    private const val MAX_BYTES = 24 * 1024 * 1024L
    private const val MAX_FILE_BYTES = 8 * 1024 * 1024L
    private const val MAX_TURNS = 60
    private const val MAX_ANSWER = 16_000
    private const val PREVIEW_LIMIT = 180
    private val spaces = Regex("""[\p{Z}\s]+""")
    private val idPattern = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
    private val worker = ThreadPoolExecutor(0, 1, 15, TimeUnit.SECONDS, LinkedBlockingQueue()) {
        task -> Thread(task, "Aeri AI history").apply { isDaemon = true }
    }
    private val io = worker.asCoroutineDispatcher()
    private val generation = AtomicLong()
    private val changes = MutableStateFlow(0L)
    val revision = changes.asStateFlow()

    private fun archive(context: Context) = Archive(File(context.noBackupFilesDir, "aeri-ai-history-v1"))

    suspend fun recent(context: Context): List<Item> = withContext(io) { archive(context).recent() }
    suspend fun read(context: Context, id: String): Talk? = withContext(io) { archive(context).read(id) }
    suspend fun delete(context: Context, id: String) = withContext(io) {
        if (archive(context).delete(id)) changes.value++
    }
    suspend fun clear(context: Context) {
        generation.incrementAndGet()
        withContext(io) {
            archive(context).clear()
            changes.value++
        }
    }

    class Recorder(context: Context, private val id: String, private val title: String, private val summary: Boolean) {
        private val app = context.applicationContext
        private val createdIn = generation.get()
        fun completed(result: AeriAiTabs.Result, followUp: Boolean) {
            if (!result.finished || result.failed || result.text.isBlank() || result.review != null) return
            val item = Item(id, title, System.currentTimeMillis(), summary, result.external)
            val talk = Talk(item, result.text, if (followUp) result.history.takeLast(1) else emptyList(), result.sources)
            // Submit synchronously to preserve ordering with reads/deletions, even if the tab closes.
            worker.execute {
                if (createdIn != generation.get()) return@execute
                try {
                    if (archive(app).record(talk, followUp)) changes.value++
                } catch (_: IOException) {
                    android.util.Log.w("AeriAiHistory", "Could not save conversation")
                }
            }
        }
    }

    /** Header and transcript share one atomic file. Listing only needs to read each short header. */
    class Archive(private val dir: File) {
        private fun file(id: String): File? = if (idPattern.matches(id)) File(dir, "$id.json") else null
        private fun files() = dir.listFiles()?.filter {
            it.extension == "json" && idPattern.matches(it.nameWithoutExtension) &&
                Files.isRegularFile(it.toPath(), LinkOption.NOFOLLOW_LINKS)
        }.orEmpty()

        private fun readHeader(reader: BufferedReader): JSONObject? {
            val line = StringBuilder()
            while (line.length < 8192) {
                when (val c = reader.read()) {
                    -1 -> return null
                    '\n'.code -> return JSONObject(line.toString())
                    else -> line.append(c.toChar())
                }
            }
            return null
        }

        private fun header(obj: JSONObject, id: String) = Item(id, obj.getString("title"), obj.getLong("updated"),
            obj.getBoolean("summary"), obj.getBoolean("external"), obj.getString("preview"), obj.getInt("turnCount"))

        private fun fillPreview(metadata: JSONObject, answer: String, turns: JSONArray) {
            val question = turns.optJSONArray(turns.length() - 1)?.optString(0)?.takeIf(String::isNotBlank)
            // A title-like Markdown heading often precedes the useful part of a summary.
            val excerpt = if (question != null) AeriAi.displayText(question) else {
                val rendered = AeriAnswerFormat.parse(answer.take(2048))
                val heading = rendered.runs.firstOrNull { it.style == AeriAnswerFormat.Style.HEADING && it.start == 0 }
                if (heading == null) rendered.text else rendered.text.substring(heading.end).ifBlank { rendered.text }
            }
            val plain = spaces.replace(excerpt, " ").trim()
            val preview = if (plain.codePointCount(0, plain.length) <= PREVIEW_LIMIT) plain else {
                val end = plain.offsetByCodePoints(0, PREVIEW_LIMIT - 1)
                val space = plain.lastIndexOf(' ', end)
                plain.substring(0, if (space >= end - 24) space else end).trimEnd() + "…"
            }
            metadata.put("preview", preview).put("turnCount", turns.length())
        }

        fun recent(): List<Item> = files().mapNotNull { path ->
            if (path.length() > MAX_FILE_BYTES) return@mapNotNull null
            try {
                path.bufferedReader().use { reader ->
                    val metadata = readHeader(reader) ?: return@use null
                    if (!metadata.has("preview") || !metadata.has("turnCount")) {
                        // Older transcripts have no preview index. Preserve the body and its retention order.
                        val raw = reader.readText()
                        val body = JSONObject(raw)
                        fillPreview(metadata, body.getString("answer"), body.getJSONArray("turns"))
                        try {
                            writeFile(path, metadata, raw, Files.getLastModifiedTime(path.toPath()))
                        } catch (_: IOException) {
                            // A read-only or full volume still allows the existing transcript to be listed.
                        }
                    }
                    header(metadata, path.nameWithoutExtension)
                }
            } catch (_: JSONException) { null }
        }.sortedWith(compareByDescending<Item> { it.updatedAt }.thenBy { it.id })

        fun read(id: String): Talk? {
            val path = file(id)?.takeIf { it.isFile && it.length() <= MAX_FILE_BYTES } ?: return null
            return try {
                path.bufferedReader().use { reader ->
                    val metadata = readHeader(reader) ?: return null
                    val obj = JSONObject(reader.readText())
                    val turns = obj.getJSONArray("turns")
                    val sources = obj.getJSONArray("sources")
                    val answer = obj.getString("answer")
                    if (!metadata.has("preview") || !metadata.has("turnCount")) fillPreview(metadata, answer, turns)
                    Talk(header(metadata, id), answer, buildList {
                        for (i in 0 until turns.length()) {
                            val turn = turns.getJSONArray(i)
                            add(turn.getString(0) to turn.getString(1))
                        }
                    }, buildList {
                        for (i in 0 until sources.length()) {
                            val source = sources.getJSONObject(i)
                            add(AeriResearch.Source(source.getString("title"), safeSource(source.getString("url")).orEmpty(), ""))
                        }
                    })
                }
            } catch (_: JSONException) { null }
        }

        fun record(talk: Talk, followUp: Boolean): Boolean {
            val item = talk.item
            val path = file(item.id) ?: return false
            if (talk.answer.isBlank()) return false
            val turns = if (followUp) {
                val last = talk.turns.lastOrNull()?.takeIf { it.first.isNotBlank() && it.second.isNotBlank() } ?: return false
                // A deleted or evicted conversation must stay gone even if its live tab receives another reply.
                val previous = read(item.id) ?: return false
                (previous.turns + last).takeLast(MAX_TURNS)
            } else {
                if (path.exists()) return false
                emptyList()
            }
            if (!dir.isDirectory && !dir.mkdirs()) throw IOException("History directory unavailable")
            val metadata = JSONObject().put("title", item.title.take(512)).put("updated", item.updatedAt)
                .put("summary", item.summary).put("external", item.external)
            val body = JSONObject().put("answer", talk.answer.take(MAX_ANSWER))
                .put("turns", JSONArray().apply {
                    for ((question, reply) in turns) put(JSONArray().put(question.take(AeriChatContext.MAX_QUESTION)).put(reply.take(MAX_ANSWER)))
                }).put("sources", JSONArray().apply {
                    for (source in talk.sources.take(15)) {
                        // Keep the source's position so a later numbered citation never changes destination.
                        put(JSONObject().put("title", source.title.take(512)).put("url", safeSource(source.url).orEmpty()))
                    }
                })
            fillPreview(metadata, body.getString("answer"), body.getJSONArray("turns"))
            writeFile(path, metadata, body.toString())
            // Date ties never evict the reply we have just committed.
            val remaining = files().filter { it != path }.sortedByDescending { it.lastModified() }
            var bytes = path.length()
            for ((i, other) in remaining.withIndex()) {
                bytes += other.length()
                if (i >= MAX_TALKS - 1 || bytes > MAX_BYTES) Files.deleteIfExists(other.toPath())
            }
            return true
        }

        private fun writeFile(path: File, metadata: JSONObject, body: String, modified: FileTime? = null) {
            val pending = File(dir, "pending")
            try {
                FileOutputStream(pending).use { stream ->
                    val out = stream.bufferedWriter(Charsets.UTF_8)
                    out.append(metadata.toString()).append('\n').append(body).flush()
                    stream.fd.sync()
                }
                if (modified != null) Files.setLastModifiedTime(pending.toPath(), modified)
                Files.move(pending.toPath(), path.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(pending.toPath())
            }
        }

        fun delete(id: String): Boolean = file(id)?.let { Files.deleteIfExists(it.toPath()) } ?: false

        fun clear() {
            for (file in files()) Files.deleteIfExists(file.toPath())
            Files.deleteIfExists(File(dir, "pending").toPath())
        }

        private fun safeSource(value: String): String? {
            if (value.length > 4096) return null
            val uri = try { URI(value) } catch (_: java.net.URISyntaxException) { return null }
            if (!(uri.scheme.equals("https", true) || uri.scheme.equals("http", true)) || uri.host.isNullOrEmpty() || uri.rawUserInfo != null) return null
            return value.substringBefore('#')
        }
    }
}
