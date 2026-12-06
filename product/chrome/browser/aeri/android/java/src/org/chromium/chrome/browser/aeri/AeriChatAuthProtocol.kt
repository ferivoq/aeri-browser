// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.math.BigInteger
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import org.chromium.chrome.browser.aeri.AeriChatAuth.Failure
import org.chromium.chrome.browser.aeri.AeriChatAuth.Kind
import org.chromium.chrome.browser.aeri.AeriChatAuth.Reason
import org.chromium.chrome.browser.aeri.AeriChatAuth.Stage
import org.chromium.chrome.browser.aeri.AeriChatAuth.at

/** Public-client protocol from developers.openai.com/siwc/token-sharing-open-source/sign-in. */
internal object AeriChatAuthProtocol {
    const val ISSUER = "https://auth.openai.com"
    const val RESOURCE = "https://api.openai.com/v1"
    const val DIRECT = "chatgpt.tokens.use.direct"
    const val NEW_CLIENT = "dynamic_agent_client"
    private const val TOKEN = "$ISSUER/api/accounts/oauth/token"
    private const val CALLBACK = "/auth/callback"
    private val random = SecureRandom()
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val decoder = Base64.getUrlDecoder()
    private val clientPattern = Regex("[A-Za-z0-9._-]{1,256}")
    private val terminalRefreshCodes = setOf("invalid_grant", "invalid_refresh_token", "token_expired",
        "refresh_token_expired", "refresh_token_invalidated", "refresh_token_reused")

    fun secret() = encoder.encodeToString(ByteArray(32).also(random::nextBytes))

    class Attempt(val port: Int, val previous: String?) {
        val redirect = "http://127.0.0.1:$port$CALLBACK"
        val state = secret()
        val nonce = secret()
        val verifier = secret()

        fun url(hostId: String, requestConsent: Boolean): String {
            val params = linkedMapOf(
                "client_id" to (previous ?: NEW_CLIENT), "ext_agent_host_id" to hostId,
                "response_type" to "code", "redirect_uri" to redirect, "resource" to RESOURCE,
                "scope" to "openid profile email offline_access resource.invoke $DIRECT",
                "state" to state, "nonce" to nonce, "code_challenge_method" to "S256",
                "code_challenge" to encoder.encodeToString(MessageDigest.getInstance("SHA-256")
                    .digest(verifier.toByteArray(Charsets.US_ASCII))))
            if (previous == null) params["agent_name_hint"] = "Aeri Browser"
            if (requestConsent) params["prompt"] = "consent"
            return "$ISSUER/api/accounts/authorize?" + form(params)
        }
    }

    class Callback(val client: String, val code: String)

    // Returns null for a probe or unrelated request. A valid state with an OAuth error ends this attempt.
    fun callback(attempt: Attempt, target: String): Callback? {
        val uri = try { URI(target) } catch (_: Exception) { return null }
        if (uri.isAbsolute || uri.rawAuthority != null || uri.rawFragment != null || uri.rawPath != CALLBACK) return null
        val values = mutableMapOf<String, String>()
        try {
            for (pair in (uri.rawQuery ?: return null).split('&')) {
                val key = URLDecoder.decode(pair.substringBefore('='), "UTF-8")
                val value = URLDecoder.decode(pair.substringAfter('=', ""), "UTF-8")
                if (values.put(key, value) != null) return null
            }
        } catch (_: IllegalArgumentException) { return null }
        if (values["state"] != attempt.state) return null
        values["error"]?.let { throw Failure(if (it == "access_denied") Reason.DENIED else Reason.INVALID_RESPONSE) }
        val client = values["client_id"] ?: attempt.previous ?: throw Failure(Reason.INVALID_RESPONSE)
        if (!clientPattern.matches(client) || client == NEW_CLIENT ||
            (attempt.previous != null && client != attempt.previous)) throw Failure(Reason.INVALID_RESPONSE)
        val code = values["code"]?.takeIf { it.isNotBlank() && it.length <= 8192 } ?: throw Failure(Reason.INVALID_RESPONSE)
        return Callback(client, code)
    }

    suspend fun receive(server: ServerSocket, attempt: Attempt, stillCurrent: () -> Boolean): Callback {
        val deadline = System.nanoTime() + 300_000_000_000L
        server.soTimeout = 400
        while (System.nanoTime() < deadline) {
            currentCoroutineContext().ensureActive()
            if (!stillCurrent()) throw Failure(Reason.DENIED)
            val client = try { server.accept() } catch (_: SocketTimeoutException) { continue }
            client.use { socket ->
                try {
                    socket.soTimeout = 1000
                    val input = socket.getInputStream().buffered()
                    val head = ByteArrayOutputStream()
                    val requestDeadline = System.nanoTime() + 2_000_000_000L
                    var tail = 0
                    while (head.size() < 16384 && System.nanoTime() < requestDeadline) {
                        val value = input.read()
                        if (value < 0) break
                        head.write(value)
                        tail = (tail shl 8) or value
                        if (tail == 0x0d0a0d0a) break
                    }
                    val lines = head.toString("US-ASCII").split("\r\n")
                    val request = lines.first().split(' ')
                    val hosts = lines.drop(1).filter { it.substringBefore(':').equals("Host", true) }
                    val valid = tail == 0x0d0a0d0a && request.size == 3 && request[0] == "GET" &&
                        request[2] == "HTTP/1.1" &&
                        hosts.singleOrNull()?.substringAfter(':')?.trim() == "127.0.0.1:${attempt.port}"
                    var failure: Failure? = null
                    val result = try { if (valid) callback(attempt, request[1]) else null }
                        catch (e: Failure) { failure = e; null }
                    val status = if (result != null || failure != null) "200 OK" else "400 Bad Request"
                    val message = if (failure != null) "Sign-in did not finish. Return to Aeri Browser."
                        else if (result != null) "Return to Aeri Browser to finish connecting."
                        else "Invalid request."
                    // Remove the short-lived callback parameters from the browser's current history entry.
                    val scrub = "history.replaceState(null,'','/auth/complete')"
                    val hash = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256")
                        .digest(scrub.toByteArray(Charsets.US_ASCII)))
                    val body = "<!doctype html><meta charset=utf-8><title>Aeri Browser</title>" +
                        "<script>$scrub</script><p>$message</p>"
                    val response = "HTTP/1.1 $status\r\nContent-Type: text/html; charset=utf-8\r\n" +
                        "Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\n" +
                        "Content-Security-Policy: default-src 'none'; script-src 'sha256-$hash'; frame-ancestors 'none'\r\n" +
                        "X-Content-Type-Options: nosniff\r\nConnection: close\r\nContent-Length: ${body.length}\r\n\r\n$body"
                    // The client may close the tab immediately after the redirect.
                    try { socket.getOutputStream().write(response.toByteArray(Charsets.US_ASCII)) } catch (_: IOException) {}
                    failure?.let { throw it }
                    if (result != null) return result
                } catch (_: IOException) {
                    // Ignore a disconnected browser probe; keep waiting for the actual callback.
                }
            }
        }
        throw Failure(Reason.TIMEOUT)
    }

    fun exchange(callback: Callback, attempt: Attempt): JSONObject = request(Stage.EXCHANGE, TOKEN, mapOf(
        "grant_type" to "authorization_code", "client_id" to callback.client, "code" to callback.code,
        "code_verifier" to attempt.verifier, "redirect_uri" to attempt.redirect, "resource" to RESOURCE))

    fun refresh(client: String, token: String): JSONObject = request(Stage.REFRESH, TOKEN, mapOf(
        "grant_type" to "refresh_token", "client_id" to client, "refresh_token" to token,
        "resource" to RESOURCE))

    suspend fun revoke(client: String, token: String) {
        request(Stage.REVOCATION, discoveredEndpoint("revocation_endpoint"), mapOf(
            "client_id" to client, "token" to token, "token_type_hint" to "refresh_token"))
    }

    suspend fun identity(token: String, client: String, nonce: String): JSONObject {
        val keys = publicJson(Stage.SIGNING_KEYS, discoveredEndpoint("jwks_uri"))
        return at(Stage.IDENTITY) { verify(token, client, nonce, keys, System.currentTimeMillis() / 1000) }
    }

    // Both discovery and JWKS are anonymous, idempotent GETs. An authorization code, in
    // contrast, can be spent only once and a failed exchange must never be replayed blindly.
    private suspend fun publicJson(stage: Stage, url: String): JSONObject {
        return try { request(stage, url) } catch (e: Failure) {
            if (e.reason != Reason.NETWORK || e.status == 429 || e.kind == Kind.TLS) throw e
            delay(350)
            request(stage, url)
        }
    }

    private suspend fun discoveredEndpoint(name: String): String = at(Stage.DISCOVERY) {
        val config = publicJson(Stage.DISCOVERY, "$ISSUER/.well-known/openid-configuration")
        if (config.getString("issuer") != ISSUER) throw Failure(Reason.INVALID_RESPONSE)
        val address = URI.create(config.getString(name))
        if (address.scheme != "https" || address.rawAuthority != "auth.openai.com" ||
            address.rawQuery != null || address.rawFragment != null || address.path.isNullOrEmpty()) {
            throw Failure(Reason.INVALID_RESPONSE)
        }
        address.toASCIIString()
    }

    fun verify(token: String, client: String, nonce: String, jwks: JSONObject, now: Long): JSONObject {
        val parts = token.split('.')
        if (token.length > 32_768 || parts.size != 3) throw Failure(Reason.INVALID_RESPONSE)
        val header = JSONObject(String(decoder.decode(parts[0]), Charsets.UTF_8))
        if (header.optString("alg") != "RS256" || header.has("crit")) throw Failure(Reason.INVALID_RESPONSE)
        val kid = header.getString("kid")
        val keys = jwks.getJSONArray("keys")
        val jwk = (0 until keys.length()).map(keys::getJSONObject).singleOrNull {
            it.optString("kid") == kid && it.optString("kty") == "RSA" &&
                it.optString("use", "sig") == "sig" && it.optString("alg", "RS256") == "RS256"
        } ?: throw Failure(Reason.INVALID_RESPONSE)
        val n = BigInteger(1, decoder.decode(jwk.getString("n")))
        val e = BigInteger(1, decoder.decode(jwk.getString("e")))
        if (n.bitLength() !in 2048..8192 || e.bitLength() !in 2..32 || !e.testBit(0)) throw Failure(Reason.INVALID_RESPONSE)
        val signature = Signature.getInstance("SHA256withRSA")
        signature.initVerify(KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(n, e)))
        signature.update((parts[0] + "." + parts[1]).toByteArray(Charsets.US_ASCII))
        if (!signature.verify(decoder.decode(parts[2]))) throw Failure(Reason.INVALID_RESPONSE)
        val claims = JSONObject(String(decoder.decode(parts[1]), Charsets.UTF_8))
        val aud = claims.get("aud")
        val audiences = if (aud is JSONArray) (0 until aud.length()).map(aud::getString) else listOf(aud)
        if (claims.getString("iss") != ISSUER || client !in audiences ||
            ((audiences.size > 1 || claims.has("azp")) && claims.optString("azp") != client) ||
            claims.getLong("exp") <= now || claims.getLong("iat") > now + 60 ||
            claims.optLong("nbf", 0) > now + 60 || claims.getString("nonce") != nonce ||
            claims.getString("sub").isBlank()) throw Failure(Reason.INVALID_RESPONSE)
        return claims
    }

    private fun form(params: Map<String, String>) = params.entries.joinToString("&") {
        URLEncoder.encode(it.key, "UTF-8") + "=" + URLEncoder.encode(it.value, "UTF-8")
    }

    private fun request(stage: Stage, url: String, form: Map<String, String>? = null): JSONObject = at(stage) {
        val c = URL(url).openConnection() as HttpsURLConnection
        val deadline = System.nanoTime() + 30_000_000_000L
        try {
            c.connectTimeout = 10_000
            c.readTimeout = 12_000
            c.instanceFollowRedirects = false
            c.useCaches = false
            c.setRequestProperty("Accept", "application/json")
            if (form != null) {
                val bytes = form(form).toByteArray(Charsets.UTF_8)
                c.requestMethod = "POST"
                c.doOutput = true
                c.setFixedLengthStreamingMode(bytes.size)
                c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                c.outputStream.use { it.write(bytes) }
            }
            val status = c.responseCode
            if (status != 200) {
                // A missing, truncated, or HTML error body must not mask a known HTTP status.
                val error = try {
                    c.errorStream?.use { JSONObject(readBody(it, stage, deadline)).optString("error") }
                } catch (_: Exception) { null }
                val reason = when {
                    stage == Stage.REFRESH && error in terminalRefreshCodes -> Reason.SIGN_IN_REQUIRED
                    stage == Stage.EXCHANGE && error == "invalid_grant" -> Reason.SIGN_IN_REQUIRED
                    status == 429 || status >= 500 -> Reason.NETWORK
                    else -> Reason.INVALID_RESPONSE
                }
                throw Failure(reason, stage, if (error == "invalid_grant") Kind.INVALID_GRANT else Kind.HTTP, status)
            }
            val body = c.inputStream.use { readBody(it, stage, deadline) }
            if (body.isBlank()) JSONObject() else JSONObject(body)
        } finally { c.disconnect() }
    }

    private fun readBody(stream: InputStream, stage: Stage, deadline: Long): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        while (true) {
            if (System.nanoTime() >= deadline) throw Failure(Reason.NETWORK, stage, Kind.TIMEOUT)
            val count = stream.read(buffer)
            if (count < 0) break
            if (out.size() + count > 128 * 1024) throw Failure(Reason.INVALID_RESPONSE)
            out.write(buffer, 0, count)
        }
        return out.toString("UTF-8")
    }
}
