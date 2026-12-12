package com.mysecurepass.core.passkey

import java.io.ByteArrayOutputStream

/**
 * Minimal CBOR (RFC 8949) encoder: just what WebAuthn needs (integers, byte/text strings, maps).
 *
 * Maps are written entry by entry, so callers are responsible for CTAP2 canonical key order
 * (shorter encodings first, then bytewise). Every map in this codebase is written in that order.
 */
class CborWriter {
    private val out = ByteArrayOutputStream()

    private fun head(major: Int, value: Long) {
        require(value >= 0)
        val mt = major shl 5
        when {
            value < 24 -> out.write(mt or value.toInt())
            value < 0x100 -> { out.write(mt or 24); out.write(value.toInt()) }
            value < 0x10000 -> { out.write(mt or 25); be(value, 2) }
            value < 0x1_0000_0000L -> { out.write(mt or 26); be(value, 4) }
            else -> { out.write(mt or 27); be(value, 8) }
        }
    }

    private fun be(value: Long, bytes: Int) {
        for (i in bytes - 1 downTo 0) out.write(((value ushr (8 * i)) and 0xff).toInt())
    }

    fun int(v: Long): CborWriter = apply { if (v >= 0) head(0, v) else head(1, -1 - v) }
    fun int(v: Int): CborWriter = int(v.toLong())
    fun bytes(b: ByteArray): CborWriter = apply { head(2, b.size.toLong()); out.write(b) }
    fun text(s: String): CborWriter = apply { val b = s.toByteArray(Charsets.UTF_8); head(3, b.size.toLong()); out.write(b) }
    fun map(size: Int): CborWriter = apply { head(5, size.toLong()) }

    fun toByteArray(): ByteArray = out.toByteArray()
}
