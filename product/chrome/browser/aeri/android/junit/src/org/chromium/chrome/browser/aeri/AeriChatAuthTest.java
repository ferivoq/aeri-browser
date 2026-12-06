// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.util.Base64;

@RunWith(JUnit4.class)
public class AeriChatAuthTest {
    private static final AeriChatAuthProtocol PROTOCOL = AeriChatAuthProtocol.INSTANCE;
    private static final Base64.Encoder BASE64 = Base64.getUrlEncoder().withoutPadding();

    @Test
    public void networkDiagnosticOnlyExposesFixedStageCategoryAndStatus() {
        var dns = AeriChatAuth.Failure.Companion.network(
                AeriChatAuth.Stage.EXCHANGE, new UnknownHostException("private exception message"));
        assertEquals("EXCHANGE / DNS", dns.getDiagnostic());
        assertEquals("NETWORK", dns.getMessage());
        assertNull(dns.getCause());
        var timeout = AeriChatAuth.Failure.Companion.network(
                AeriChatAuth.Stage.SIGNING_KEYS, new SocketTimeoutException("private exception message"));
        assertEquals("SIGNING_KEYS / TIMEOUT", timeout.getDiagnostic());
        var overloaded = new AeriChatAuth.Failure(
                AeriChatAuth.Reason.NETWORK, AeriChatAuth.Stage.DISCOVERY, AeriChatAuth.Kind.HTTP, 503);
        assertEquals("DISCOVERY / HTTP / 503", overloaded.getDiagnostic());
    }

    @Test
    public void firstRegistrationUsesEphemeralPkceAndBoundCallback() throws Exception {
        var attempt = new AeriChatAuthProtocol.Attempt(51300, null);
        var url = attempt.url("urn:uuid:example", false);
        var challenge = BASE64.encodeToString(MessageDigest.getInstance("SHA-256")
                .digest(attempt.getVerifier().getBytes(StandardCharsets.US_ASCII)));
        assertTrue(url.contains("client_id=dynamic_agent_client"));
        assertTrue(url.contains("agent_name_hint=Aeri+Browser"));
        assertTrue(url.contains("code_challenge=" + challenge));
        assertTrue(url.contains("nonce=" + attempt.getNonce()));
        assertFalse(url.contains(attempt.getVerifier()));
        assertNotEquals(attempt.getState(), new AeriChatAuthProtocol.Attempt(51300, null).getState());
        String query = "?code=abc&state=" + attempt.getState() + "&client_id=oaiapp_first";
        assertNull(PROTOCOL.callback(attempt, "/somewhere" + query));
        assertNull(PROTOCOL.callback(attempt, "/auth/callback" + query + "&state=twice"));
        assertNull(PROTOCOL.callback(attempt, "/auth/callback?code=abc&state=wrong&client_id=oaiapp_first"));
        assertNull(PROTOCOL.callback(attempt, "http://host/auth/callback" + query));
        assertEquals("oaiapp_first", PROTOCOL.callback(attempt, "/auth/callback" + query).getClient());
        assertThrows(AeriChatAuth.Failure.class, () -> PROTOCOL.callback(attempt,
                "/auth/callback?code=abc&state=" + attempt.getState()));
    }

    @Test
    public void returningAccountRejectsSubstitutedRegistrationAndHandlesDenial() {
        var attempt = new AeriChatAuthProtocol.Attempt(51200, "oaiapp_returning");
        assertFalse(attempt.url("urn:uuid:example", false).contains("agent_name_hint"));
        String path = "/auth/callback?state=" + attempt.getState();
        assertEquals("oaiapp_returning", PROTOCOL.callback(attempt, path + "&code=abc").getClient());
        assertEquals(AeriChatAuth.Reason.INVALID_RESPONSE, assertThrows(AeriChatAuth.Failure.class,
                () -> PROTOCOL.callback(attempt, path + "&code=abc&client_id=oaiapp_other")).getReason());
        assertEquals(AeriChatAuth.Reason.DENIED, assertThrows(AeriChatAuth.Failure.class,
                () -> PROTOCOL.callback(attempt, path + "&error=access_denied")).getReason());
    }

    @Test
    public void acceptsOnlyIdentitySignedByIssuerForClientAndAttempt() throws Exception {
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        var pair = generator.generateKeyPair();
        var key = (RSAPublicKey) pair.getPublic();
        var jwks = new JSONObject().put("keys", new JSONArray().put(new JSONObject()
                .put("kid", "current").put("kty", "RSA")
                .put("n", BASE64.encodeToString(key.getModulus().toByteArray()))
                .put("e", BASE64.encodeToString(key.getPublicExponent().toByteArray()))));
        var claims = new JSONObject().put("iss", "https://auth.openai.com").put("aud", "registered")
                .put("iat", 1_000).put("exp", 2_000).put("nonce", "once").put("sub", "verified");
        var token = sign(claims, pair);
        assertEquals("verified", PROTOCOL.verify(token, "registered", "once", jwks, 1_050).getString("sub"));
        assertThrows(AeriChatAuth.Failure.class, () -> PROTOCOL.verify(token, "wrong", "once", jwks, 1_050));
        assertThrows(AeriChatAuth.Failure.class, () -> PROTOCOL.verify(token, "registered", "wrong", jwks, 1_050));
        assertThrows(AeriChatAuth.Failure.class, () -> PROTOCOL.verify(token, "registered", "once", jwks, 2_000));
        String otherKey = sign(claims, generator.generateKeyPair());
        assertThrows(AeriChatAuth.Failure.class, () -> PROTOCOL.verify(otherKey, "registered", "once", jwks, 1_050));
        String wrongIssuer = sign(claims.put("iss", "https://other.invalid"), pair);
        assertThrows(AeriChatAuth.Failure.class,
                () -> PROTOCOL.verify(wrongIssuer, "registered", "once", jwks, 1_050));
    }

    private static String sign(JSONObject claims, KeyPair pair) throws Exception {
        var header = new JSONObject().put("alg", "RS256").put("kid", "current").toString();
        String input = BASE64.encodeToString(header.getBytes(StandardCharsets.UTF_8)) + "."
                + BASE64.encodeToString(claims.toString().getBytes(StandardCharsets.UTF_8));
        var signing = Signature.getInstance("SHA256withRSA");
        signing.initSign(pair.getPrivate());
        signing.update(input.getBytes(StandardCharsets.US_ASCII));
        return input + "." + BASE64.encodeToString(signing.sign());
    }
}
