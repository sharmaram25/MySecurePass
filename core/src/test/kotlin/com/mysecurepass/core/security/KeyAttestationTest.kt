package com.mysecurepass.core.security

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KeyAttestationTest {

    // ---- Tiny DER encoder (test only) ----

    private fun tlv(identifier: ByteArray, content: ByteArray): ByteArray = ByteArrayOutputStream().apply {
        write(identifier)
        when {
            content.size < 0x80 -> write(content.size)
            content.size < 0x100 -> { write(0x81); write(content.size) }
            else -> { write(0x82); write(content.size ushr 8); write(content.size and 0xff) }
        }
        write(content)
    }.toByteArray()

    private fun universal(tag: Int, content: ByteArray, constructed: Boolean = false) =
        tlv(byteArrayOf((tag or if (constructed) 0x20 else 0).toByte()), content)

    private fun int(v: Long) = universal(0x02, BigInteger.valueOf(v).toByteArray())
    private fun enum(v: Int) = universal(0x0a, BigInteger.valueOf(v.toLong()).toByteArray())
    private fun octets(b: ByteArray) = universal(0x04, b)
    private fun bool(v: Boolean) = universal(0x01, byteArrayOf(if (v) 0xff.toByte() else 0))
    private fun seq(vararg parts: ByteArray) = universal(0x10, parts.fold(ByteArray(0)) { a, b -> a + b }, constructed = true)

    /** Context-specific, constructed, high-tag-number form (EXPLICIT [tag]). */
    private fun explicit(tag: Int, inner: ByteArray): ByteArray {
        val id = ByteArrayOutputStream().apply {
            write(0xbf)
            val groups = generateSequence(tag) { it ushr 7 }.takeWhile { it > 0 }.map { it and 0x7f }.toList().reversed()
            groups.forEachIndexed { i, g -> write(if (i < groups.lastIndex) g or 0x80 else g) }
        }.toByteArray()
        return tlv(id, inner)
    }

    private val bootKey = ByteArray(32) { 9 }
    private val challenge = "nonce-1234".toByteArray()

    private fun keyDescription(locked: Boolean, state: Int, inHardware: Boolean = true): ByteArray {
        val rot = explicit(704, seq(octets(bootKey), bool(locked), enum(state), octets(ByteArray(32))))
        val hw = seq(
            *listOfNotNull(
                explicit(1, universal(0x11, int(2), constructed = true)), // purpose (low tag, ignored)
                if (inHardware) rot else null,
                explicit(705, int(150000)),
                explicit(706, int(202611)),
                explicit(718, int(20261105)),
                explicit(719, int(20261101)),
            ).toTypedArray(),
        )
        val sw = if (inHardware) seq() else seq(rot)
        return seq(int(300), enum(1), int(300), enum(1), octets(challenge), octets(ByteArray(0)), sw, hw)
    }

    @Test fun highTagNumbersAreEncodedAsExpected() {
        // [704] constructed context-specific: 0xBF 0x85 0x40
        assertContentEquals(byteArrayOf(0xbf.toByte(), 0x85.toByte(), 0x40, 0x00), explicit(704, ByteArray(0)))
        val e = Der.parse(explicit(704, int(1)))
        assertEquals(Der.CLASS_CONTEXT, e.tagClass)
        assertEquals(704L, e.tag)
        assertTrue(e.constructed)
    }

    @Test fun parsesALockedVerifiedDevice() {
        val ext = octets(keyDescription(locked = true, state = 0)) // as returned by getExtensionValue
        val r = KeyAttestation.parseExtensionValue(ext)
        assertEquals(300, r.attestationVersion)
        assertEquals(SecurityLevel.TRUSTED_ENVIRONMENT, r.attestationSecurityLevel)
        assertContentEquals(challenge, r.challenge)
        val rot = r.rootOfTrust!!
        assertTrue(rot.deviceLocked)
        assertEquals(VerifiedBootState.VERIFIED, rot.verifiedBootState)
        assertContentEquals(bootKey, rot.verifiedBootKey)
        assertEquals(150000, r.osVersion)
        assertEquals(202611, r.osPatchLevel)
        assertEquals("2026-11", KeyAttestation.formatPatchLevel(r.osPatchLevel))
        assertEquals("2026-11-05", KeyAttestation.formatPatchLevel(r.vendorPatchLevel))
    }

    @Test fun reportsAnUnlockedBootloader() {
        val r = KeyAttestation.parseKeyDescription(keyDescription(locked = false, state = 2))
        assertEquals(false, r.rootOfTrust!!.deviceLocked)
        assertEquals(VerifiedBootState.UNVERIFIED, r.rootOfTrust!!.verifiedBootState)
    }

    @Test fun fallsBackToSoftwareEnforcedList() {
        val r = KeyAttestation.parseKeyDescription(keyDescription(locked = true, state = 1, inHardware = false))
        assertEquals(VerifiedBootState.SELF_SIGNED, r.rootOfTrust!!.verifiedBootState)
    }

    @Test fun rejectsMalformedInput() {
        assertFailsWith<Der.DerException> { Der.parse(byteArrayOf(0x30, 0x05, 0x02)) } // overrun
        assertFailsWith<Der.DerException> { Der.parse(byteArrayOf(0x30, 0x80.toByte(), 0x00, 0x00)) } // indefinite
        assertFailsWith<Der.DerException> { Der.parse(byteArrayOf(0x02, 0x01, 0x01, 0x02, 0x01, 0x01)) } // two elements
        assertFailsWith<Der.DerException> { Der.parse(byteArrayOf(0x30, 0x84.toByte(), 0x7f, 0xff.toByte(), 0xff.toByte(), 0xff.toByte())) }
        assertFailsWith<Der.DerException> { KeyAttestation.parseExtensionValue(int(1)) }
        assertFailsWith<Der.DerException> { KeyAttestation.parseKeyDescription(seq(int(1), int(2))) }
        assertNull(KeyAttestation.formatPatchLevel(0))
    }
}
