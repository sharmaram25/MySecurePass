package com.mysecurepass.core.security

import java.math.BigInteger

/** Strict, bounds-checked DER reader (definite lengths only), sufficient for X.509 extensions. */
object Der {
    const val CLASS_UNIVERSAL = 0
    const val CLASS_CONTEXT = 2

    const val TAG_BOOLEAN = 1L
    const val TAG_INTEGER = 2L
    const val TAG_OCTET_STRING = 4L
    const val TAG_ENUMERATED = 10L
    const val TAG_SEQUENCE = 16L
    const val TAG_SET = 17L

    class Element(val tagClass: Int, val constructed: Boolean, val tag: Long, val content: ByteArray) {
        fun children(): List<Element> = parseAll(content)

        fun asBigInteger(): BigInteger {
            if (content.isEmpty()) throw DerException("Empty integer")
            return BigInteger(content)
        }

        fun asInt(): Int = asBigInteger().also { if (it.bitLength() > 31) throw DerException("Integer too large") }.toInt()
        fun asBoolean(): Boolean = content.size == 1 && content[0] != 0.toByte()

        fun isUniversal(tag: Long) = tagClass == CLASS_UNIVERSAL && this.tag == tag
    }

    class DerException(message: String) : Exception(message)

    fun parse(bytes: ByteArray): Element {
        val all = parseAll(bytes)
        if (all.size != 1) throw DerException("Expected one element, found ${all.size}")
        return all[0]
    }

    fun parseAll(bytes: ByteArray): List<Element> {
        val out = ArrayList<Element>()
        var p = 0
        while (p < bytes.size) {
            val id = bytes[p++].toInt() and 0xff
            val tagClass = id ushr 6
            val constructed = id and 0x20 != 0
            var tag = (id and 0x1f).toLong()
            if (tag == 0x1fL) { // high-tag-number form, base-128
                tag = 0
                var n = 0
                do {
                    if (p >= bytes.size) throw DerException("Truncated tag")
                    val b = bytes[p++].toInt() and 0xff
                    tag = (tag shl 7) or (b and 0x7f).toLong()
                    if (++n > 4) throw DerException("Tag too long")
                } while (b and 0x80 != 0)
            }
            if (p >= bytes.size) throw DerException("Truncated length")
            val first = bytes[p++].toInt() and 0xff
            val length: Int = when {
                first < 0x80 -> first
                first == 0x80 -> throw DerException("Indefinite length is not DER")
                else -> {
                    val n = first and 0x7f
                    if (n > 4 || p + n > bytes.size) throw DerException("Bad length")
                    var len = 0L
                    repeat(n) { len = (len shl 8) or (bytes[p++].toLong() and 0xff) }
                    if (len > Int.MAX_VALUE) throw DerException("Length too large")
                    len.toInt()
                }
            }
            // Compare against the remaining bytes: `p + length` could overflow for a hostile length.
            if (length < 0 || length > bytes.size - p) throw DerException("Element overruns input")
            out += Element(tagClass, constructed, tag, bytes.copyOfRange(p, p + length))
            p += length
        }
        return out
    }
}

enum class SecurityLevel(val label: String) {
    SOFTWARE("Software"), TRUSTED_ENVIRONMENT("Trusted Execution Environment"), STRONGBOX("StrongBox"), UNKNOWN("Unknown");

    companion object {
        fun of(v: Int) = when (v) { 0 -> SOFTWARE; 1 -> TRUSTED_ENVIRONMENT; 2 -> STRONGBOX; else -> UNKNOWN }
    }
}

enum class VerifiedBootState(val label: String) {
    VERIFIED("Verified"), SELF_SIGNED("Self-signed"), UNVERIFIED("Unverified"), FAILED("Failed"), UNKNOWN("Unknown");

    companion object {
        fun of(v: Int) = when (v) { 0 -> VERIFIED; 1 -> SELF_SIGNED; 2 -> UNVERIFIED; 3 -> FAILED; else -> UNKNOWN }
    }
}

class RootOfTrust(val verifiedBootKey: ByteArray, val deviceLocked: Boolean, val verifiedBootState: VerifiedBootState)

/** The fields of Android's KeyDescription attestation extension that describe the device. */
class AttestationRecord(
    val attestationVersion: Int,
    val attestationSecurityLevel: SecurityLevel,
    val keymasterSecurityLevel: SecurityLevel,
    val challenge: ByteArray,
    /** From the hardware-enforced list when present: the boot state as seen by secure hardware. */
    val rootOfTrust: RootOfTrust?,
    val osVersion: Int?,
    /** YYYYMM */
    val osPatchLevel: Int?,
    /** YYYYMMDD */
    val vendorPatchLevel: Int?,
    /** YYYYMMDD */
    val bootPatchLevel: Int?,
)

/**
 * Parser for the Android Key Attestation certificate extension (OID 1.3.6.1.4.1.11129.2.1.17).
 *
 * ```
 * KeyDescription ::= SEQUENCE {
 *   attestationVersion INTEGER, attestationSecurityLevel ENUMERATED,
 *   keyMintVersion INTEGER, keyMintSecurityLevel ENUMERATED,
 *   attestationChallenge OCTET STRING, uniqueId OCTET STRING,
 *   softwareEnforced AuthorizationList, hardwareEnforced AuthorizationList }
 * AuthorizationList ::= SEQUENCE { ... rootOfTrust [704] EXPLICIT RootOfTrust OPTIONAL,
 *   osVersion [705], osPatchLevel [706], ... vendorPatchLevel [718], bootPatchLevel [719] }
 * RootOfTrust ::= SEQUENCE { verifiedBootKey OCTET STRING, deviceLocked BOOLEAN,
 *   verifiedBootState ENUMERATED, verifiedBootHash OCTET STRING (v3+) }
 * ```
 */
object KeyAttestation {
    const val OID = "1.3.6.1.4.1.11129.2.1.17"

    private const val TAG_ROOT_OF_TRUST = 704L
    private const val TAG_OS_VERSION = 705L
    private const val TAG_OS_PATCH = 706L
    private const val TAG_VENDOR_PATCH = 718L
    private const val TAG_BOOT_PATCH = 719L

    /** Parses the value returned by `X509Certificate.getExtensionValue(OID)` (an OCTET STRING wrapper). */
    fun parseExtensionValue(extensionValue: ByteArray): AttestationRecord {
        val wrapper = Der.parse(extensionValue)
        if (!wrapper.isUniversal(Der.TAG_OCTET_STRING)) throw Der.DerException("Extension is not an OCTET STRING")
        return parseKeyDescription(wrapper.content)
    }

    fun parseKeyDescription(der: ByteArray): AttestationRecord {
        val seq = Der.parse(der)
        if (!seq.isUniversal(Der.TAG_SEQUENCE)) throw Der.DerException("KeyDescription is not a SEQUENCE")
        val f = seq.children()
        if (f.size < 8) throw Der.DerException("KeyDescription has ${f.size} fields")
        val software = authorizationList(f[6])
        val hardware = authorizationList(f[7])
        fun field(tag: Long): Der.Element? = hardware[tag] ?: software[tag]
        return AttestationRecord(
            attestationVersion = f[0].asInt(),
            attestationSecurityLevel = SecurityLevel.of(f[1].asInt()),
            keymasterSecurityLevel = SecurityLevel.of(f[3].asInt()),
            challenge = f[4].content,
            rootOfTrust = field(TAG_ROOT_OF_TRUST)?.let(::rootOfTrust),
            osVersion = field(TAG_OS_VERSION)?.let(::explicitInt),
            osPatchLevel = field(TAG_OS_PATCH)?.let(::explicitInt),
            vendorPatchLevel = field(TAG_VENDOR_PATCH)?.let(::explicitInt),
            bootPatchLevel = field(TAG_BOOT_PATCH)?.let(::explicitInt),
        )
    }

    private fun authorizationList(e: Der.Element): Map<Long, Der.Element> {
        if (!e.isUniversal(Der.TAG_SEQUENCE)) throw Der.DerException("AuthorizationList is not a SEQUENCE")
        return e.children().filter { it.tagClass == Der.CLASS_CONTEXT }.associateBy { it.tag }
    }

    private fun explicit(e: Der.Element): Der.Element = Der.parse(e.content)
    private fun explicitInt(e: Der.Element): Int = explicit(e).asInt()

    private fun rootOfTrust(e: Der.Element): RootOfTrust {
        val seq = explicit(e)
        val f = seq.children()
        if (f.size < 3) throw Der.DerException("RootOfTrust has ${f.size} fields")
        return RootOfTrust(f[0].content, f[1].asBoolean(), VerifiedBootState.of(f[2].asInt()))
    }

    /** `202611` -> `2026-11`; `20261105` -> `2026-11-05`. */
    fun formatPatchLevel(v: Int?): String? = when {
        v == null || v <= 0 -> null
        v >= 10_000_000 -> "%04d-%02d-%02d".format(java.util.Locale.ROOT, v / 10000, v / 100 % 100, v % 100)
        else -> "%04d-%02d".format(java.util.Locale.ROOT, v / 100, v % 100)
    }
}
