package com.mysecurepass.core.passkey

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.math.BigInteger
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.X509EncodedKeySpec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebAuthnTest {
    private val auth = PasskeyAuthenticator(SecureRandom())
    private val challenge = ByteArray(32) { it.toByte() }

    private fun creationJson(algs: String = """[{"type":"public-key","alg":-7},{"type":"public-key","alg":-257}]""") = """
        {"rp":{"id":"example.com","name":"Example"},
         "user":{"id":"${Base64Url.encode("user-123".toByteArray())}","name":"alice@example.com","displayName":"Alice"},
         "challenge":"${Base64Url.encode(challenge)}",
         "pubKeyCredParams":$algs,
         "excludeCredentials":[{"type":"public-key","id":"AAECAw=="}],
         "authenticatorSelection":{"residentKey":"required","userVerification":"required"}}
    """.trimIndent()

    private fun register(clientDataHash: ByteArray? = null) = auth.register(
        PasskeyAuthenticator.parseCreationOptions(creationJson()), "example.com", "https://example.com",
        androidPackageName = null, clientDataHash = clientDataHash, userVerified = true, now = 1000,
    )

    // ---- CBOR: RFC 8949 Appendix A vectors ----

    @Test fun cborMatchesRfc8949Vectors() {
        fun hex(w: CborWriter) = w.toByteArray().joinToString("") { "%02x".format(it) }
        assertEquals("00", hex(CborWriter().int(0)))
        assertEquals("17", hex(CborWriter().int(23)))
        assertEquals("1818", hex(CborWriter().int(24)))
        assertEquals("1864", hex(CborWriter().int(100)))
        assertEquals("1903e8", hex(CborWriter().int(1000)))
        assertEquals("1a000f4240", hex(CborWriter().int(1_000_000)))
        assertEquals("1b000000e8d4a51000", hex(CborWriter().int(1_000_000_000_000L)))
        assertEquals("20", hex(CborWriter().int(-1)))
        assertEquals("29", hex(CborWriter().int(-10)))
        assertEquals("3863", hex(CborWriter().int(-100)))
        assertEquals("3903e7", hex(CborWriter().int(-1000)))
        assertEquals("4401020304", hex(CborWriter().bytes(byteArrayOf(1, 2, 3, 4))))
        assertEquals("6449455446", hex(CborWriter().text("IETF")))
        assertEquals("a0", hex(CborWriter().map(0)))
    }

    // ---- Registration ----

    @Test fun registrationProducesVerifiableAttestation() {
        val reg = register()
        val json = Json.parseToJsonElement(reg.responseJson).jsonObject
        val response = json["response"]!!.jsonObject
        assertEquals("public-key", json["type"]!!.jsonPrimitive.content)
        assertEquals(json["id"]!!.jsonPrimitive.content, reg.passkey.credentialId)

        // attestationObject decodes to {fmt: "none", attStmt: {}, authData}
        @Suppress("UNCHECKED_CAST")
        val att = TestCbor.decode(Base64Url.decode(response["attestationObject"]!!.jsonPrimitive.content)) as Map<Any, Any>
        assertEquals("none", att["fmt"])
        assertEquals(emptyMap<Any, Any>(), att["attStmt"])
        val authData = att["authData"] as ByteArray
        assertContentEquals(authData, Base64Url.decode(response["authenticatorData"]!!.jsonPrimitive.content))

        // authenticatorData layout
        assertContentEquals(sha256("example.com".toByteArray()), authData.copyOfRange(0, 32))
        val flags = authData[32].toInt() and 0xff
        assertTrue(flags and PasskeyAuthenticator.FLAG_UP != 0, "UP")
        assertTrue(flags and PasskeyAuthenticator.FLAG_UV != 0, "UV")
        assertTrue(flags and PasskeyAuthenticator.FLAG_BE != 0, "BE")
        assertTrue(flags and PasskeyAuthenticator.FLAG_AT != 0, "AT")
        assertEquals(0, flags and PasskeyAuthenticator.FLAG_BS, "BS must be 0 at creation")
        assertContentEquals(ByteArray(4), authData.copyOfRange(33, 37))
        assertContentEquals(ByteArray(16), authData.copyOfRange(37, 53)) // AAGUID
        val idLen = ((authData[53].toInt() and 0xff) shl 8) or (authData[54].toInt() and 0xff)
        assertEquals(16, idLen)
        assertContentEquals(Base64Url.decode(reg.passkey.credentialId), authData.copyOfRange(55, 55 + idLen))

        // The COSE key and the SPKI publicKey describe the same point.
        @Suppress("UNCHECKED_CAST")
        val cose = TestCbor.decode(authData.copyOfRange(55 + idLen, authData.size)) as Map<Any, Any>
        assertEquals(2L, cose[1L]); assertEquals(-7L, cose[3L]); assertEquals(1L, cose[-1L])
        val spki = KeyFactory.getInstance("EC").generatePublic(
            X509EncodedKeySpec(Base64Url.decode(response["publicKey"]!!.jsonPrimitive.content)),
        ) as ECPublicKey
        assertEquals(spki.w.affineX, BigInteger(1, cose[-2L] as ByteArray))
        assertEquals(spki.w.affineY, BigInteger(1, cose[-3L] as ByteArray))
        assertEquals(32, (cose[-2L] as ByteArray).size)

        // clientDataJSON for a non-privileged caller
        val cd = Json.parseToJsonElement(String(Base64Url.decode(response["clientDataJSON"]!!.jsonPrimitive.content))).jsonObject
        assertEquals("webauthn.create", cd["type"]!!.jsonPrimitive.content)
        assertEquals(Base64Url.encode(challenge), cd["challenge"]!!.jsonPrimitive.content)
        assertEquals("https://example.com", cd["origin"]!!.jsonPrimitive.content)

        assertEquals(Base64Url.encode("user-123".toByteArray()), reg.passkey.userHandle)
        assertEquals("alice@example.com", reg.passkey.userName)
    }

    @Test fun canonicalCborKeyOrderForCoseKey() {
        val key = KeyFactory.getInstance("EC").generatePublic(
            X509EncodedKeySpec(Base64Url.decode(Json.parseToJsonElement(register().responseJson).jsonObject["response"]!!.jsonObject["publicKey"]!!.jsonPrimitive.content)),
        ) as ECPublicKey
        val cose = PasskeyAuthenticator.coseKey(key)
        // a5 | 01 02 | 03 26 | 20 01 | 21 58 20 <x> | 22 58 20 <y>
        assertContentEquals(byteArrayOf(0xa5.toByte(), 0x01, 0x02, 0x03, 0x26, 0x20, 0x01, 0x21, 0x58, 0x20), cose.copyOfRange(0, 10))
        assertContentEquals(byteArrayOf(0x22, 0x58, 0x20), cose.copyOfRange(42, 45))
        assertEquals(77, cose.size)
    }

    @Test fun privilegedCallerOmitsClientDataJson() {
        val reg = register(clientDataHash = ByteArray(32) { 7 })
        val response = Json.parseToJsonElement(reg.responseJson).jsonObject["response"]!!.jsonObject
        assertNull(response["clientDataJSON"])
    }

    // ---- Assertion ----

    @Test fun assertionSignatureVerifies() {
        val reg = register()
        val spki = publicKeyOf(reg.responseJson)
        val request = PasskeyAuthenticator.parseRequestOptions("""{"challenge":"${Base64Url.encode(challenge)}","rpId":"example.com","userVerification":"required"}""")
        val out = Json.parseToJsonElement(
            auth.assert(reg.passkey, request, "android:apk-key-hash:abc", "com.example.app", null, userVerified = true, backedUp = true),
        ).jsonObject
        val r = out["response"]!!.jsonObject
        val authData = Base64Url.decode(r["authenticatorData"]!!.jsonPrimitive.content)
        val clientData = Base64Url.decode(r["clientDataJSON"]!!.jsonPrimitive.content)
        val sig = Base64Url.decode(r["signature"]!!.jsonPrimitive.content)

        assertEquals(37, authData.size) // no attested data in assertions
        val flags = authData[32].toInt() and 0xff
        assertTrue(flags and PasskeyAuthenticator.FLAG_BS != 0)
        assertEquals(0, flags and PasskeyAuthenticator.FLAG_AT)
        assertTrue(Signature.getInstance("SHA256withECDSA").run { initVerify(spki); update(authData); update(sha256(clientData)); verify(sig) })
        assertEquals(reg.passkey.userHandle, r["userHandle"]!!.jsonPrimitive.content)

        val cd = Json.parseToJsonElement(String(clientData)).jsonObject
        assertEquals("webauthn.get", cd["type"]!!.jsonPrimitive.content)
        assertEquals("com.example.app", cd["androidPackageName"]!!.jsonPrimitive.content)
    }

    @Test fun privilegedAssertionSignsTheBrowsersHash() {
        val reg = register()
        val request = PasskeyAuthenticator.parseRequestOptions("""{"challenge":"${Base64Url.encode(challenge)}","rpId":"example.com"}""")
        val hash = sha256("browser-built clientDataJSON".toByteArray())
        val r = Json.parseToJsonElement(auth.assert(reg.passkey, request, "https://example.com", null, hash, true, false)).jsonObject["response"]!!.jsonObject
        assertNull(r["clientDataJSON"])
        val authData = Base64Url.decode(r["authenticatorData"]!!.jsonPrimitive.content)
        val sig = Base64Url.decode(r["signature"]!!.jsonPrimitive.content)
        assertTrue(Signature.getInstance("SHA256withECDSA").run { initVerify(publicKeyOf(reg.responseJson)); update(authData); update(hash); verify(sig) })
        // Tampering with authenticator data breaks the signature.
        authData[32] = (authData[32].toInt() xor PasskeyAuthenticator.FLAG_UV).toByte()
        assertFalse(Signature.getInstance("SHA256withECDSA").run { initVerify(publicKeyOf(reg.responseJson)); update(authData); update(hash); verify(sig) })
    }

    // ---- Request parsing and origin rules ----

    @Test fun rejectsRequestsWithoutEs256() {
        val e = assertFailsWith<WebAuthnException> { PasskeyAuthenticator.parseCreationOptions(creationJson("""[{"type":"public-key","alg":-257}]""")) }
        assertEquals(WebAuthnException.Kind.NOT_SUPPORTED, e.kind)
        // An empty list means client defaults, which include ES256.
        PasskeyAuthenticator.parseCreationOptions(creationJson("[]"))
    }

    @Test fun credentialIdsAreNormalised() {
        val o = PasskeyAuthenticator.parseCreationOptions(creationJson())
        assertEquals(listOf("AAECAw"), o.excludeCredentialIds) // padded standard base64 in, unpadded base64url out
        assertFailsWith<WebAuthnException> { PasskeyAuthenticator.parseRequestOptions("not json") }
        assertFailsWith<WebAuthnException> { PasskeyAuthenticator.parseRequestOptions("""{"rpId":"example.com"}""") }
    }

    @Test fun rpIdMustBelongToTheOrigin() {
        assertTrue(PasskeyAuthenticator.rpIdValidForOrigin("example.com", "https://example.com"))
        assertTrue(PasskeyAuthenticator.rpIdValidForOrigin("example.com", "https://login.example.com/"))
        assertTrue(PasskeyAuthenticator.rpIdValidForOrigin("example.com", "https://example.com:8443"))
        assertFalse(PasskeyAuthenticator.rpIdValidForOrigin("example.com", "https://badexample.com"))
        assertFalse(PasskeyAuthenticator.rpIdValidForOrigin("login.example.com", "https://example.com"))
        assertFalse(PasskeyAuthenticator.rpIdValidForOrigin("example.com", "http://example.com"))
        assertFalse(PasskeyAuthenticator.rpIdValidForOrigin("com", "https://example.com"))
        assertFalse(PasskeyAuthenticator.rpIdValidForOrigin("example.com", "android:apk-key-hash:abc"))
        assertEquals("login.example.com", PasskeyAuthenticator.hostOf("https://login.example.com:443/path"))
    }

    @Test fun androidOriginIsTheCertificateHash() {
        val cert = byteArrayOf(1, 2, 3)
        assertEquals("android:apk-key-hash:" + Base64Url.encode(sha256(cert)), PasskeyAuthenticator.androidOrigin(cert))
    }

    @Test fun coordinatesAreAlways32Bytes() {
        assertEquals(32, PasskeyAuthenticator.coordinate(BigInteger.ONE).size)
        assertEquals(32, PasskeyAuthenticator.coordinate(BigInteger.ONE.shiftLeft(255)).size) // 33-byte two's complement
    }

    private fun publicKeyOf(responseJson: String) = KeyFactory.getInstance("EC").generatePublic(
        X509EncodedKeySpec(Base64Url.decode(Json.parseToJsonElement(responseJson).jsonObject["response"]!!.jsonObject["publicKey"]!!.jsonPrimitive.content)),
    )

    private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)
}

/** Independent test-only CBOR decoder (ints, byte/text strings, arrays, maps). */
object TestCbor {
    fun decode(b: ByteArray): Any {
        val (value, end) = read(b, 0)
        require(end == b.size) { "trailing bytes" }
        return value
    }

    private fun read(b: ByteArray, start: Int): Pair<Any, Int> {
        var p = start
        val ib = b[p++].toInt() and 0xff
        val major = ib ushr 5
        val info = ib and 0x1f
        var n = when {
            info < 24 -> info.toLong()
            info in 24..27 -> {
                val len = 1 shl (info - 24)
                var v = 0L
                repeat(len) { v = (v shl 8) or (b[p++].toLong() and 0xff) }
                v
            }
            else -> error("unsupported info $info")
        }
        return when (major) {
            0 -> n to p
            1 -> (-1 - n) to p
            2 -> b.copyOfRange(p, p + n.toInt()) to p + n.toInt()
            3 -> String(b, p, n.toInt(), Charsets.UTF_8) to p + n.toInt()
            4 -> {
                val list = ArrayList<Any>()
                while (n-- > 0) { val (v, e) = read(b, p); list += v; p = e }
                list to p
            }
            5 -> {
                val map = LinkedHashMap<Any, Any>()
                while (n-- > 0) {
                    val (k, e1) = read(b, p); val (v, e2) = read(b, e1)
                    map[k] = v; p = e2
                }
                map to p
            }
            else -> error("unsupported major $major")
        }
    }
}
