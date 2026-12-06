// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.lang.ref.WeakReference
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject

/** Credentials belong to the browser process; documents, backup exports and tabs cannot access them. */
internal object AeriChatAuth {
    enum class Reason { SIGN_IN_REQUIRED, DENIED, TIMEOUT, INVALID_RESPONSE, NETWORK, STORAGE, BUSY, REVOCATION }
    enum class Stage { LOOPBACK, CALLBACK, EXCHANGE, DISCOVERY, SIGNING_KEYS, IDENTITY, REFRESH, REVOCATION }
    enum class Kind { DNS, TLS, TIMEOUT, CONNECTION, IO, HTTP, DATA, INVALID_GRANT }
    class Failure(
        val reason: Reason,
        val stage: Stage? = null,
        val kind: Kind? = null,
        val status: Int? = null
    ) : Exception(reason.name) {
        // This is the only diagnostic exposed outside the auth boundary. Never include a URL,
        // exception message, callback parameter or response body in it.
        val diagnostic: String? get() = stage?.let {
            listOfNotNull(it.name, kind?.name, status?.takeIf { code -> code in 100..599 })
                .joinToString(" / ")
        }

        companion object {
            fun network(stage: Stage, error: IOException): Failure {
                val kind = when (error) {
                    is UnknownHostException -> Kind.DNS
                    is SSLException -> Kind.TLS
                    is SocketTimeoutException -> Kind.TIMEOUT
                    is SocketException -> Kind.CONNECTION
                    else -> Kind.IO
                }
                return Failure(Reason.NETWORK, stage, kind)
            }
        }
    }

    internal inline fun <T> at(stage: Stage, operation: () -> T): T {
        try {
            return operation()
        } catch (e: Failure) {
            if (e.stage != null) throw e
            val kind = e.kind ?: if (e.reason == Reason.INVALID_RESPONSE) Kind.DATA else null
            throw Failure(e.reason, stage, kind, e.status)
        } catch (e: IOException) {
            throw Failure.network(stage, e)
        } catch (_: GeneralSecurityException) { throw Failure(Reason.INVALID_RESPONSE, stage, Kind.DATA) }
        catch (_: JSONException) { throw Failure(Reason.INVALID_RESPONSE, stage, Kind.DATA) }
        catch (_: IllegalArgumentException) { throw Failure(Reason.INVALID_RESPONSE, stage, Kind.DATA) }
    }
    data class Account(val id: String, val label: String)

    private val sessionLock = Mutex()
    private val interactive = Mutex()
    private val authorizationEpoch = AtomicLong()
    private val disconnecting = AtomicInteger()

    fun sessionId(context: Context): String? = if (disconnecting.get() != 0) null else
        try { Vault.session(context) } catch (_: Failure) { null }

    fun isSignedIn(context: Context) = sessionId(context) != null

    fun activeLabel(context: Context): String? = if (disconnecting.get() != 0) null else try {
        Vault.label(context)
    } catch (_: Failure) { null }

    suspend fun accounts(context: Context): List<Account> =
        withContext(Dispatchers.IO) { accountList(Vault.read(context)) }

    private fun accountList(state: JSONObject): List<Account> {
        val registrations = state.optJSONObject("accounts") ?: return emptyList()
        val labels = registrations.keys().asSequence().associateWith {
            registrations.getJSONObject(it).optString("label")
        }
        val counts = labels.values.groupingBy { it }.eachCount()
        return labels.map { (id, label) ->
            Account(id, if (counts[label] == 1) label else "$label · ${id.takeLast(6)}")
        }
    }

    /** Reuse the last issued registration for this installation. */
    suspend fun signIn(context: Context, openUrl: (String) -> Unit) {
        val previous = withContext(Dispatchers.IO) { Vault.read(context).optString("last").ifBlank { null } }
        signIn(context, previous, openUrl = openUrl)
    }

    /** Select a saved registration, or pass null when explicitly adding a new account/workspace. */
    suspend fun signIn(
        context: Context,
        registration: String?,
        beforeExchange: suspend () -> Unit = {},
        openUrl: (String) -> Unit
    ) {
        val epoch = authorizationEpoch.get()
        if (disconnecting.get() != 0 || !interactive.tryLock()) throw Failure(Reason.BUSY)
        try {
            onIo {
                val state = sessionLock.withLock {
                    if (authorizationEpoch.get() != epoch || disconnecting.get() != 0) throw Failure(Reason.DENIED)
                    val current = Vault.read(context)
                    if (current.has("host")) current else {
                        current.put("host", "urn:uuid:${UUID.randomUUID()}")
                        Vault.write(context, current)
                        current
                    }
                }
                val previous = registration?.let {
                    state.optJSONObject("accounts")?.optJSONObject(it) ?: throw Failure(Reason.SIGN_IN_REQUIRED)
                }
                val (callback, attempt) = at(Stage.LOOPBACK) {
                    ServerSocket(0, 4, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
                }.use { socket ->
                    val attempt = AeriChatAuthProtocol.Attempt(socket.localPort, registration)
                    val url = attempt.url(state.getString("host"), previous?.optBoolean("needs_consent") == true)
                    withContext(Dispatchers.Main.immediate) { openUrl(url) }
                    at(Stage.CALLBACK) {
                        AeriChatAuthProtocol.receive(socket, attempt) { authorizationEpoch.get() == epoch }
                    } to attempt
                }
                withContext(Dispatchers.Main.immediate) { beforeExchange() }
                currentCoroutineContext().ensureActive()
                if (authorizationEpoch.get() != epoch || disconnecting.get() != 0) throw Failure(Reason.DENIED)
                val response = AeriChatAuthProtocol.exchange(callback, attempt)
                val idToken = at(Stage.EXCHANGE) { response.getString("id_token") }
                val identity = AeriChatAuthProtocol.identity(idToken, callback.client, attempt.nonce)
                val subject = identity.getString("sub")
                val label = listOf("email", "name").firstNotNullOfOrNull { key ->
                    identity.optString(key).filter { !it.isISOControl() && it !in '\u202a'..'\u202e' &&
                        it !in '\u2066'..'\u2069' }.trim().take(128).ifEmpty { null }
                } ?: "ChatGPT · ${callback.client.takeLast(6)}"
                val scope = at(Stage.EXCHANGE) { response.getString("scope") }
                val hasPlan = hasPlan(scope)
                val credentials = if (hasPlan) at(Stage.EXCHANGE) { tokens(response, scope) } else null
                sessionLock.withLock {
                    currentCoroutineContext().ensureActive()
                    if (authorizationEpoch.get() != epoch || disconnecting.get() != 0) throw Failure(Reason.DENIED)
                    val next = Vault.read(context)
                    val records = next.optJSONObject("accounts") ?: JSONObject().also { next.put("accounts", it) }
                    val prior = records.optJSONObject(callback.client)
                    if (prior != null && prior.getString("sub") != subject) throw Failure(Reason.INVALID_RESPONSE)
                    val record = JSONObject().put("sub", subject).put("label", label)
                        .put("needs_consent", !hasPlan).put("tokens", credentials)
                    records.put(callback.client, record)
                    next.put("last", callback.client)
                    if (hasPlan) {
                        next.put("active", callback.client).put("session", UUID.randomUUID().toString())
                    } else if (next.optString("active") == callback.client) {
                        next.remove("active")
                        next.remove("session")
                    }
                    Vault.write(context, next)
                }
                if (!hasPlan) throw Failure(Reason.DENIED)
            }
        } finally { interactive.unlock() }
    }

    suspend fun accessToken(context: Context): String =
        accessToken(context, sessionId(context) ?: throw Failure(Reason.SIGN_IN_REQUIRED))

    suspend fun accessToken(context: Context, expectedSessionId: String): String = onIo {
        sessionLock.withLock {
            val state = Vault.read(context)
            if (disconnecting.get() != 0 || expectedSessionId.isBlank() || state.optString("session") != expectedSessionId) {
                throw Failure(Reason.SIGN_IN_REQUIRED)
            }
            val client = state.getString("active")
            val record = state.getJSONObject("accounts").getJSONObject(client)
            val previous = record.optJSONObject("tokens") ?: throw Failure(Reason.SIGN_IN_REQUIRED)
            val access = previous.getString("access_token")
            if (previous.getLong("expires_at") - System.currentTimeMillis() > 60_000L) return@withLock access

            // A successful refresh rotates the refresh token. Persist the pair before releasing the lock.
            val refreshed = try {
                val response = AeriChatAuthProtocol.refresh(client, previous.getString("refresh_token"))
                val scope = if (response.has("scope")) response.getString("scope") else previous.getString("scope")
                if (!hasPlan(scope)) throw Failure(Reason.DENIED)
                val renewed = tokens(response, scope)
                record.put("tokens", renewed)
                Vault.write(context, state)
                renewed.getString("access_token")
            } catch (e: Failure) {
                if (e.reason == Reason.SIGN_IN_REQUIRED || e.reason == Reason.DENIED) {
                    revokeLocal(state, record)
                    record.put("needs_consent", e.reason == Reason.DENIED)
                    Vault.write(context, state)
                }
                throw e
            }
            // Sign-out may be waiting for this refresh; it must revoke the newest token.
            if (disconnecting.get() != 0) throw Failure(Reason.SIGN_IN_REQUIRED)
            refreshed
        }
    }

    /** Invalidates an outstanding callback without changing any saved connection. */
    fun cancelSignIn() { authorizationEpoch.incrementAndGet() }

    suspend fun signOut(context: Context) {
        disconnecting.incrementAndGet()
        cancelSignIn()
        withContext(Dispatchers.IO + NonCancellable) {
            val tokens = try {
                sessionLock.withLock {
                    val state = Vault.read(context)
                    val records = state.optJSONObject("accounts") ?: return@withLock emptyList()
                    val sessions = records.keys().asSequence().mapNotNull { client ->
                        val record = records.getJSONObject(client)
                        val refresh = record.optJSONObject("tokens")?.getString("refresh_token")
                        record.remove("tokens")
                        refresh?.let { client to it }
                    }.toList()
                    state.remove("active")
                    state.remove("session")
                    Vault.write(context, state)
                    sessions
                }
            } finally { disconnecting.decrementAndGet() }

            // This action disconnects Aeri, including previously selected registrations.
            // Keep only their verified identity/client mappings for explicit future sign-in.
            var confirmed = true
            for ((client, refresh) in tokens) {
                try {
                    try {
                        AeriChatAuthProtocol.revoke(client, refresh)
                    } catch (e: Exception) {
                        if (e !is IOException && (e !is Failure || e.reason != Reason.NETWORK)) throw e
                        delay(350)
                        AeriChatAuthProtocol.revoke(client, refresh)
                    }
                } catch (_: Exception) { confirmed = false }
            }
            if (!confirmed) throw Failure(Reason.REVOCATION)
        }
    }

    private fun revokeLocal(state: JSONObject, record: JSONObject) {
        state.remove("active")
        state.remove("session")
        record.remove("tokens")
    }

    private fun hasPlan(scope: String): Boolean {
        val granted = scope.split(' ').toSet()
        return AeriChatAuthProtocol.DIRECT in granted && "resource.invoke" in granted
    }

    private fun tokens(response: JSONObject, scope: String): JSONObject {
        if (!response.getString("token_type").equals("Bearer", true)) throw Failure(Reason.INVALID_RESPONSE)
        val expires = response.getLong("expires_in")
        if (expires !in 1..604800) throw Failure(Reason.INVALID_RESPONSE)
        val result = JSONObject().put("scope", scope)
            .put("expires_at", System.currentTimeMillis() + expires * 1000)
        for (key in listOf("access_token", "refresh_token")) {
            val value = response.getString(key)
            if (value.isBlank() || value.length > 32_768 || value.any { it.code !in 33..126 }) {
                throw Failure(Reason.INVALID_RESPONSE)
            }
            result.put(key, value)
        }
        return result
    }

    private suspend fun <T> onIo(block: suspend () -> T): T = withContext(Dispatchers.IO) {
        try {
            block()
        } catch (e: CancellationException) { throw e }
        catch (e: Failure) { throw e }
        catch (_: IOException) { throw Failure(Reason.NETWORK) }
        catch (_: GeneralSecurityException) { throw Failure(Reason.INVALID_RESPONSE) }
        catch (_: JSONException) { throw Failure(Reason.INVALID_RESPONSE) }
        catch (_: IllegalArgumentException) { throw Failure(Reason.INVALID_RESPONSE) }
    }

    /** One authenticated, atomic file covers both rotating tokens, account identity and expiry. */
    private object Vault {
        private const val ALIAS = "aeri.chatgpt.sessions.v1"
        private const val MAX_RECORD_BYTES = 2 * 1024 * 1024
        private var app = WeakReference<Context>(null)
        private var cached: String? = null
        private var activeSession: String? = null
        private var activeAccount: String? = null

        @Synchronized fun session(context: Context): String? {
            if (app.get() !== context.applicationContext || cached == null) read(context)
            return activeSession
        }

        @Synchronized fun label(context: Context): String? {
            if (app.get() !== context.applicationContext || cached == null) read(context)
            return activeAccount
        }

        private fun cache(context: Context, state: JSONObject, encoded: String) {
            app = WeakReference(context.applicationContext)
            cached = encoded
            activeSession = state.optString("session").ifEmpty { null }
            val active = state.optString("active")
            activeAccount = accountList(state).firstOrNull { it.id == active }?.label
        }

        private fun file(context: Context) = File(context.noBackupFilesDir, "aeri-chatgpt-session.v1")

        @Synchronized fun read(context: Context): JSONObject {
            try {
                if (app.get() === context.applicationContext) cached?.let { return JSONObject(it) }
                val path = file(context)
                val raw = try {
                    AtomicFile(path).openRead().use {
                        if (it.channel.size() !in 29..MAX_RECORD_BYTES.toLong()) throw Failure(Reason.STORAGE)
                        it.readBytes()
                    }
                } catch (_: FileNotFoundException) {
                    if (path.exists()) throw Failure(Reason.STORAGE)
                    return JSONObject().also { cache(context, it, "{}") }
                }
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, raw, 0, 12))
                val plain = String(cipher.doFinal(raw, 12, raw.size - 12), Charsets.UTF_8)
                return JSONObject(plain).also { cache(context, it, plain) }
            } catch (_: Exception) { throw Failure(Reason.STORAGE) }
        }

        @Synchronized fun write(context: Context, state: JSONObject) {
            try {
                val path = file(context)
                val plain = state.toString()
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, key(true))
                val data = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
                if (cipher.iv.size != 12 || data.size + 12 > MAX_RECORD_BYTES) throw Failure(Reason.STORAGE)
                val atomic = AtomicFile(path)
                val output = atomic.startWrite()
                try {
                    output.write(cipher.iv)
                    output.write(data)
                    atomic.finishWrite(output)
                } catch (e: Exception) { atomic.failWrite(output); throw e }
                cache(context, state, plain)
            } catch (_: Exception) { throw Failure(Reason.STORAGE) }
        }

        private fun key(create: Boolean): SecretKey {
            val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (keys.getKey(ALIAS, null) as? SecretKey)?.let { return it }
            if (!create) throw Failure(Reason.STORAGE)
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            generator.init(KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build())
            return generator.generateKey()
        }
    }
}
