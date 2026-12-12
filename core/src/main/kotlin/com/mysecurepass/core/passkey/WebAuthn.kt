package com.mysecurepass.core.passkey

import com.mysecurepass.core.vault.Passkey
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64

object Base64Url {
    fun encode(b: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(b)

    /** Lenient: accepts base64url or standard base64, with or without padding. */
    fun decode(s: String): ByteArray =
        Base64.getUrlDecoder().decode(s.trim().trimEnd('=').replace('+', '-').replace('/', '_'))
}

class WebAuthnException(val kind: Kind, message: String) : Exception(message) {
    enum class Kind { NOT_SUPPORTED, INVALID_STATE, SECURITY, DATA }
}

/** The parts of `PublicKeyCredentialCreationOptions` an authenticator acts on. */
class CreationOptions(
    val rpId: String?,
    val rpName: String,
    val userId: ByteArray,
    val userName: String,
    val userDisplayName: String,
    val challenge: ByteArray,
    val excludeCredentialIds: List<String>,
    val userVerification: String,
)

/** The parts of `PublicKeyCredentialRequestOptions` an authenticator acts on. */
class RequestOptions(
    val rpId: String?,
    val challenge: ByteArray,
    val allowCredentialIds: List<String>,
    val userVerification: String,
)

/**
 * A WebAuthn Level 3 platform authenticator for discoverable ES256 credentials with "none"
 * attestation, as used by passkey providers on Android 14+.
 *
 * All encoding is byte-exact per spec: authenticator data (rpIdHash | flags | signCount |
 * attestedCredentialData), COSE_Key in CTAP2 canonical CBOR, and DER ECDSA signatures over
 * `authenticatorData || SHA-256(clientDataJSON)`.
 */
class PasskeyAuthenticator(private val random: SecureRandom = SecureRandom()) {

    class Registration(val passkey: Passkey, val responseJson: String)

    /**
     * Creates a new passkey.
     *
     * @param origin `https://…` for a verified browser, or `android:apk-key-hash:…` for an app.
     * @param clientDataHash supplied by verified browsers, which build clientDataJSON themselves.
     */
    fun register(
        options: CreationOptions,
        rpId: String,
        origin: String,
        androidPackageName: String?,
        clientDataHash: ByteArray?,
        userVerified: Boolean,
        now: Long,
    ): Registration {
        val keyPair = KeyPairGenerator.getInstance("EC").run {
            initialize(ECGenParameterSpec("secp256r1"), random)
            generateKeyPair()
        }
        val credentialId = ByteArray(CREDENTIAL_ID_BYTES).also(random::nextBytes)
        val publicKey = keyPair.public as ECPublicKey
        val attested = ByteArrayOutputStream().apply {
            write(AAGUID)
            write(credentialId.size ushr 8); write(credentialId.size and 0xff)
            write(credentialId)
            write(coseKey(publicKey))
        }.toByteArray()
        val flags = FLAG_UP or (if (userVerified) FLAG_UV else 0) or FLAG_BE or FLAG_AT
        val authData = authenticatorData(rpId, flags, attested)
        val clientData = if (clientDataHash == null) clientDataJson("webauthn.create", options.challenge, origin, androidPackageName) else null

        val response = buildJsonObject {
            put("id", Base64Url.encode(credentialId))
            put("rawId", Base64Url.encode(credentialId))
            put("type", "public-key")
            put("authenticatorAttachment", "platform")
            putJsonObject("response") {
                if (clientData != null) put("clientDataJSON", Base64Url.encode(clientData))
                put("attestationObject", Base64Url.encode(attestationObject(authData)))
                put("authenticatorData", Base64Url.encode(authData))
                put("publicKey", Base64Url.encode(publicKey.encoded)) // SubjectPublicKeyInfo DER
                put("publicKeyAlgorithm", COSE_ES256)
                putJsonArray("transports") { add("internal"); add("hybrid") }
            }
            putJsonObject("clientExtensionResults") { putJsonObject("credProps") { put("rk", true) } }
        }

        val passkey = Passkey(
            credentialId = Base64Url.encode(credentialId),
            rpId = rpId,
            rpName = options.rpName,
            userHandle = Base64Url.encode(options.userId),
            userName = options.userName,
            userDisplayName = options.userDisplayName,
            privateKey = Base64Url.encode(keyPair.private.encoded),
            createdAt = now,
        )
        return Registration(passkey, response.toString())
    }

    /**
     * Signs an authentication challenge with [passkey].
     *
     * @param backedUp whether an encrypted backup containing this passkey exists (the BS flag).
     */
    fun assert(
        passkey: Passkey,
        options: RequestOptions,
        origin: String,
        androidPackageName: String?,
        clientDataHash: ByteArray?,
        userVerified: Boolean,
        backedUp: Boolean,
    ): String {
        val flags = FLAG_UP or (if (userVerified) FLAG_UV else 0) or FLAG_BE or (if (backedUp) FLAG_BS else 0)
        val authData = authenticatorData(passkey.rpId, flags, null)
        val clientData = if (clientDataHash == null) clientDataJson("webauthn.get", options.challenge, origin, androidPackageName) else null
        val hash = clientDataHash ?: sha256(clientData!!)

        val keyBytes = Base64Url.decode(passkey.privateKey)
        val signature = try {
            val key = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(keyBytes))
            Signature.getInstance("SHA256withECDSA").run {
                initSign(key)
                update(authData)
                update(hash)
                sign()
            }
        } finally {
            keyBytes.fill(0)
        }

        return buildJsonObject {
            put("id", passkey.credentialId)
            put("rawId", passkey.credentialId)
            put("type", "public-key")
            put("authenticatorAttachment", "platform")
            putJsonObject("response") {
                if (clientData != null) put("clientDataJSON", Base64Url.encode(clientData))
                put("authenticatorData", Base64Url.encode(authData))
                put("signature", Base64Url.encode(signature))
                put("userHandle", passkey.userHandle)
            }
            putJsonObject("clientExtensionResults") {}
        }.toString()
    }

    companion object {
        const val COSE_ES256 = -7
        const val CREDENTIAL_ID_BYTES = 16

        const val FLAG_UP = 0x01 // user present
        const val FLAG_UV = 0x04 // user verified
        const val FLAG_BE = 0x08 // backup eligible (exportable in encrypted backups)
        const val FLAG_BS = 0x10 // backed up
        const val FLAG_AT = 0x40 // attested credential data included

        /** All-zero AAGUID: the conventional value for "none" attestation. */
        val AAGUID = ByteArray(16)

        private val json = Json { ignoreUnknownKeys = true; isLenient = true }

        fun sha256(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(b)

        fun authenticatorData(rpId: String, flags: Int, attestedCredentialData: ByteArray?): ByteArray =
            ByteArrayOutputStream().apply {
                write(sha256(rpId.toByteArray(Charsets.UTF_8)))
                write(flags)
                write(ByteArray(4)) // signCount: constant 0, as for synced/exportable passkeys
                attestedCredentialData?.let { write(it) }
            }.toByteArray()

        /** COSE_Key for an EC2 P-256 public key, in CTAP2 canonical key order: 1, 3, -1, -2, -3. */
        fun coseKey(key: ECPublicKey): ByteArray = CborWriter().map(5)
            .int(1).int(2) // kty: EC2
            .int(3).int(COSE_ES256) // alg: ES256
            .int(-1).int(1) // crv: P-256
            .int(-2).bytes(coordinate(key.w.affineX))
            .int(-3).bytes(coordinate(key.w.affineY))
            .toByteArray()

        /** attestationObject with "none" attestation; keys in canonical order: fmt, attStmt, authData. */
        fun attestationObject(authData: ByteArray): ByteArray = CborWriter().map(3)
            .text("fmt").text("none")
            .text("attStmt").map(0)
            .text("authData").bytes(authData)
            .toByteArray()

        /** Fixed 32-byte big-endian field element (BigInteger may add a sign byte or drop leading zeros). */
        internal fun coordinate(v: BigInteger): ByteArray {
            val b = v.toByteArray()
            return when {
                b.size == 32 -> b
                b.size > 32 -> b.copyOfRange(b.size - 32, b.size)
                else -> ByteArray(32 - b.size) + b
            }
        }

        /** clientDataJSON in spec member order (type, challenge, origin) plus Android's package hint. */
        fun clientDataJson(type: String, challenge: ByteArray, origin: String, androidPackageName: String?): ByteArray =
            buildJsonObject {
                put("type", type)
                put("challenge", Base64Url.encode(challenge))
                put("origin", origin)
                if (androidPackageName != null) put("androidPackageName", androidPackageName)
            }.toString().toByteArray(Charsets.UTF_8)

        /** Origin that relying parties expect for a native Android app: its signing-certificate hash. */
        fun androidOrigin(signingCertificate: ByteArray): String = "android:apk-key-hash:" + Base64Url.encode(sha256(signingCertificate))

        /**
         * WebAuthn RP ID check: the RP ID must be the origin's host or a parent domain of it, over
         * HTTPS. Bare top-level domains are rejected (a crude stand-in for the public suffix list;
         * browsers have already applied the real one before calling a provider).
         */
        fun rpIdValidForOrigin(rpId: String, origin: String): Boolean {
            val o = origin.trim().lowercase().trimEnd('/')
            if (!o.startsWith("https://")) return false
            val host = o.removePrefix("https://").substringBefore('/').substringBefore(':')
            val rp = rpId.trim().lowercase()
            if (rp.isEmpty() || !rp.contains('.') || rp.startsWith('.') || rp.endsWith('.')) return false
            return host == rp || host.endsWith(".$rp")
        }

        /** Host part of an https origin, used as the RP ID when a browser request omits it. */
        fun hostOf(origin: String): String? =
            origin.trim().lowercase().takeIf { it.startsWith("https://") }
                ?.removePrefix("https://")?.substringBefore('/')?.substringBefore(':')?.takeIf { it.isNotEmpty() }

        fun parseCreationOptions(requestJson: String): CreationOptions {
            val o = parse(requestJson)
            val rp = o["rp"]?.jsonObject ?: throw WebAuthnException(WebAuthnException.Kind.DATA, "Missing rp")
            val user = o["user"]?.jsonObject ?: throw WebAuthnException(WebAuthnException.Kind.DATA, "Missing user")
            val params = o["pubKeyCredParams"]?.jsonArray.orEmpty()
            // An empty list means "the client's defaults" (ES256 and RS256); otherwise ES256 must be offered.
            val algs = params.mapNotNull { (it as? JsonObject)?.get("alg")?.jsonPrimitive?.intOrNull }
            if (params.isNotEmpty() && COSE_ES256 !in algs) {
                throw WebAuthnException(WebAuthnException.Kind.NOT_SUPPORTED, "Only ES256 passkeys are supported")
            }
            val userId = Base64Url.decode(user.string("id") ?: throw WebAuthnException(WebAuthnException.Kind.DATA, "Missing user.id"))
            if (userId.isEmpty() || userId.size > 64) throw WebAuthnException(WebAuthnException.Kind.DATA, "Invalid user.id")
            return CreationOptions(
                rpId = rp.string("id"),
                rpName = rp.string("name").orEmpty(),
                userId = userId,
                userName = user.string("name").orEmpty(),
                userDisplayName = user.string("displayName").orEmpty(),
                challenge = challenge(o),
                excludeCredentialIds = credentialIds(o["excludeCredentials"]),
                userVerification = o["authenticatorSelection"]?.jsonObject?.string("userVerification") ?: "preferred",
            )
        }

        fun parseRequestOptions(requestJson: String): RequestOptions {
            val o = parse(requestJson)
            return RequestOptions(
                rpId = o.string("rpId"),
                challenge = challenge(o),
                allowCredentialIds = credentialIds(o["allowCredentials"]),
                userVerification = o.string("userVerification") ?: "preferred",
            )
        }

        private fun parse(s: String): JsonObject =
            runCatching { json.parseToJsonElement(s).jsonObject }.getOrElse { throw WebAuthnException(WebAuthnException.Kind.DATA, "Malformed request") }

        private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

        private fun challenge(o: JsonObject): ByteArray {
            val c = o.string("challenge") ?: throw WebAuthnException(WebAuthnException.Kind.DATA, "Missing challenge")
            val bytes = runCatching { Base64Url.decode(c) }.getOrElse { throw WebAuthnException(WebAuthnException.Kind.DATA, "Bad challenge") }
            if (bytes.isEmpty()) throw WebAuthnException(WebAuthnException.Kind.DATA, "Empty challenge")
            return bytes
        }

        /** Credential IDs normalised to unpadded base64url so they compare equal to stored IDs. */
        private fun credentialIds(e: kotlinx.serialization.json.JsonElement?): List<String> =
            (e as? JsonArray).orEmpty().mapNotNull { item ->
                (item as? JsonObject)?.string("id")?.let { id -> runCatching { Base64Url.encode(Base64Url.decode(id)) }.getOrNull() }
            }
    }
}
