package org.nacre.authenticator

import java.io.ByteArrayOutputStream
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PasskeyTest {
    private val origin = "https://example.com"

    private val creation = """
        {"rp":{"id":"example.com","name":"Example"},
         "user":{"id":"dXNlcg","name":"alice","displayName":"Alice"},
         "challenge":"Y2hhbGxlbmdl",
         "pubKeyCredParams":[{"type":"public-key","alg":-8},
                             {"type":"public-key","alg":-7}]}
    """.trimIndent()

    private val assertion = """{"rpId":"example.com","challenge":"YXNzZXJ0"}"""

    private fun decode(text: String) = Base64.getUrlDecoder().decode(text)

    private fun publicKey(json: String): PublicKey {
        val response = JSONObject(json).getJSONObject("response")
        val spec = X509EncodedKeySpec(decode(response.getString("publicKey")))
        return KeyFactory.getInstance("EC").generatePublic(spec)
    }

    private fun hex(value: Any) = Cbor.encode(value).toHexString()

    @Test
    fun encodesCborVectors() {
        val vectors = listOf(
            0 to "00", 23 to "17", 24 to "1818", 100 to "1864", 1000 to "1903e8",
            1_000_000 to "1a000f4240", 1_000_000_000_000L to "1b000000e8d4a51000",
            -1 to "20", -10 to "29", -100 to "3863", -1000 to "3903e7",
            "" to "60", "a" to "6161", "IETF" to "6449455446",
            byteArrayOf(1, 2, 3, 4) to "4401020304",
            emptyMap<Any, Any>() to "a0", mapOf(1 to 2, 3 to 4) to "a201020304"
        )
        vectors.forEach { (value, expected) -> assertEquals(expected, hex(value)) }
    }

    @Test
    fun laysOutAuthenticatorData() {
        val (_, json) = WebAuthn.register(creation, origin, emptyList())
        val response = JSONObject(json).getJSONObject("response")
        val data = decode(response.getString("authenticatorData"))
        val id = decode(JSONObject(json).getString("id"))

        assertArrayEquals(sha256("example.com".toByteArray()), data.copyOfRange(0, 32))
        assertEquals(0x5D, data[32].toInt())
        assertArrayEquals(ByteArray(4), data.copyOfRange(33, 37))
        assertArrayEquals(ByteArray(16), data.copyOfRange(37, 53))
        assertEquals(32, (data[53].toInt() shl 8) or data[54].toInt())
        assertArrayEquals(id, data.copyOfRange(55, 87))
        assertEquals(0xA5, data[87].toInt() and 0xFF)

        val attestation = decode(response.getString("attestationObject"))
        val none = mapOf("fmt" to "none", "attStmt" to emptyMap<Any, Any>())
        val prefix = Cbor.encode(none)
        val head = prefix.copyOfRange(1, prefix.size)
        assertArrayEquals(head, attestation.copyOfRange(1, prefix.size))
    }

    @Test
    fun assertionSignatureVerifies() {
        val (passkey, json) = WebAuthn.register(creation, origin, emptyList())
        val response = JSONObject(WebAuthn.assert(passkey, assertion, origin, null))
            .getJSONObject("response")

        val clientData = decode(response.getString("clientDataJSON"))
        val data = decode(response.getString("authenticatorData"))
        val verifier = Signature.getInstance("SHA256withECDSA")
        verifier.initVerify(publicKey(json))
        verifier.update(data + sha256(clientData))

        assertTrue(verifier.verify(decode(response.getString("signature"))))
        assertEquals("dXNlcg", response.getString("userHandle"))
        val type = JSONObject(clientData.decodeToString()).getString("type")
        assertEquals("webauthn.get", type)
        assertEquals(0x1D, data[32].toInt())
    }

    @Test
    fun usesSuppliedClientDataHash() {
        val (passkey, json) = WebAuthn.register(creation, origin, emptyList())
        val hash = sha256("browser client data".toByteArray())
        val response = JSONObject(WebAuthn.assert(passkey, assertion, origin, hash))
            .getJSONObject("response")
        val verifier = Signature.getInstance("SHA256withECDSA")
        verifier.initVerify(publicKey(json))
        verifier.update(decode(response.getString("authenticatorData")) + hash)
        assertTrue(verifier.verify(decode(response.getString("signature"))))
    }

    @Test
    fun rejectsExcludedAndUnsupported() {
        val (passkey, _) = WebAuthn.register(creation, origin, emptyList())
        val excluded = creation.replace(
            "\"challenge\"",
            """"excludeCredentials":[{"type":"public-key",""" +
                """"id":"${passkey.credentialId}"}],"challenge""""
        )
        assertThrows(ExcludedCredentialException::class.java) {
            WebAuthn.register(excluded, origin, listOf(passkey))
        }
        assertThrows(UnsupportedAlgorithmException::class.java) {
            WebAuthn.register(creation.replace("-7", "-257"), origin, emptyList())
        }
        assertThrows(IllegalArgumentException::class.java) {
            WebAuthn.register(creation, "https://evil-example.com", emptyList())
        }
    }

    @Test
    fun filtersCandidates() {
        val (passkey, _) = WebAuthn.register(creation, origin, emptyList())
        val other = """{"rpId":"example.com","challenge":"x",""" +
            """"allowCredentials":[{"type":"public-key","id":"AAAA"}]}"""
        val found = WebAuthn.candidates(listOf(passkey), assertion, origin)
        assertEquals(listOf(passkey), found)
        assertTrue(WebAuthn.candidates(listOf(passkey), other, origin).isEmpty())
        val evil = "https://evil-example.com"
        assertTrue(WebAuthn.candidates(listOf(passkey), assertion, evil).isEmpty())
        val app = APK_KEY_HASH + "abc"
        assertTrue(WebAuthn.candidates(listOf(passkey), assertion, app).isEmpty())
    }

    @Test
    fun matchesRpIdAgainstOrigin() {
        assertTrue(rpIdMatchesOrigin("https://example.com", "example.com"))
        assertTrue(rpIdMatchesOrigin("https://sub.example.com", "example.com"))
        assertTrue(rpIdMatchesOrigin("https://example.com:8443", "example.com"))
        assertFalse(rpIdMatchesOrigin("https://evil-example.com", "example.com"))
        assertFalse(rpIdMatchesOrigin("https://example.com", "sub.example.com"))
        assertFalse(rpIdMatchesOrigin("http://example.com", "example.com"))
        assertFalse(rpIdMatchesOrigin("https://example.com", "com"))
        assertTrue(rpIdMatchesOrigin("https://192.168.1.1", "192.168.1.1"))
        assertFalse(rpIdMatchesOrigin("https://1.192.168.1.1", "192.168.1.1"))
        assertTrue(rpIdMatchesOrigin("http://localhost:3000", "localhost"))
        assertFalse(rpIdMatchesOrigin("https://sub.localhost", "localhost"))
        assertFalse(rpIdMatchesOrigin("not a url", "example.com"))
    }

    @Test
    fun roundTripsKeePassXcPasskeyFields() {
        val (passkey, _) = WebAuthn.register(creation, origin, emptyList())
        val fields = passkeyFields(passkey).toMap()
        val pem = fields.getValue("KPEX_PASSKEY_PRIVATE_KEY_PEM")
        assertTrue(pem.startsWith("-----BEGIN PRIVATE KEY-----"))
        assertEquals(passkey, passkeyOf(fields))

        val entry = Entry(title = "example.com", username = "alice", passkey = passkey)
        val output = ByteArrayOutputStream()
        KeePass.export(listOf(entry), "pw", output, memory = 1UL shl 20, iterations = 1UL)
        assertEquals(entry, KeePass.parse(output.toByteArray(), "pw").single())
        val json = Vault(listOf(entry)).toJson()
        assertEquals(entry, Vault.fromJson(json).entries.single())

        val reloaded = KeePass.parse(output.toByteArray(), "pw").single().passkey!!
        val signed = WebAuthn.assert(reloaded, assertion, origin, null)
        assertTrue("signature" in signed)
    }

    @Test
    fun bindsPasskeysToTheirOrigin() {
        val whatsapp = APK_KEY_HASH + "d2hhdHNhcHA"
        val (appKey, _) = WebAuthn.register(creation, whatsapp, emptyList())
        val (webKey, _) = WebAuthn.register(creation, origin, emptyList())
        val both = listOf(appKey, webKey)

        assertEquals(listOf(appKey), WebAuthn.candidates(both, assertion, whatsapp))
        assertEquals(listOf(webKey), WebAuthn.candidates(both, assertion, origin))
        val other = APK_KEY_HASH + "ZXZpbA"
        assertTrue(WebAuthn.candidates(both, assertion, other).isEmpty())
        assertThrows(IllegalArgumentException::class.java) {
            WebAuthn.assert(webKey, assertion, whatsapp, null)
        }
        assertEquals(appKey, passkeyOf(passkeyFields(appKey).toMap()))
        val imported = passkeyFields(webKey).toMap().minus("NACRE_PASSKEY_ORIGIN")
        assertFalse(passkeyOf(imported)!!.app)
    }

    @Test
    fun appCallersCannotSupplyClientDataHash() {
        val whatsapp = APK_KEY_HASH + "d2hhdHNhcHA"
        val (passkey, json) = WebAuthn.register(creation, whatsapp, emptyList())
        val forged = sha256("bank.com relay".toByteArray())
        val response = JSONObject(WebAuthn.assert(passkey, assertion, whatsapp, forged))
            .getJSONObject("response")
        val clientData = decode(response.getString("clientDataJSON"))
        val verifier = Signature.getInstance("SHA256withECDSA")
        verifier.initVerify(publicKey(json))
        val data = decode(response.getString("authenticatorData"))
        verifier.update(data + sha256(clientData))
        assertTrue(verifier.verify(decode(response.getString("signature"))))
        assertTrue(whatsapp in clientData.decodeToString())
    }

    @Test
    fun buildsClientDataWithoutEscapingSlashes() {
        val json = clientData("webauthn.get", "a\"b", "https://example.com/x")
        assertTrue("\"origin\":\"https://example.com/x\"" in json)
        assertTrue("\"challenge\":\"a\\\"b\"" in json)
        assertEquals("a\"b", JSONObject(json).getString("challenge"))
    }

    @Test
    fun titlesAppPasskeysWithPackage() {
        val whatsapp = APK_KEY_HASH + "d2hhdHNhcHA"
        val (passkey, _) = WebAuthn.register(creation, whatsapp, emptyList())
        val entry = passkeyEntry(Caller("com.whatsapp", whatsapp, false), passkey)
        assertEquals("androidapp://com.whatsapp", entry.url)
        assertEquals("com.whatsapp · example.com", entry.title)
    }
}
