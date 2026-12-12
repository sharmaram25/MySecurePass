package com.mysecurepass.core.vault

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Schema3Test {
    private val passkey = Passkey(
        credentialId = "AAECAw", rpId = "example.com", rpName = "Example", userHandle = "dXNlcg",
        userName = "alice", privateKey = "c2VjcmV0", createdAt = 1,
    )

    @Test fun passkeysAndPinsRoundTrip() {
        val e = VaultEntry(
            id = "a", title = "Example", createdAt = 1, updatedAt = 2,
            appSignatures = mapOf("com.example" to "ab".repeat(32)), passkeys = listOf(passkey),
        )
        val decoded = VaultJson.decode(VaultJson.encode(VaultData(entries = listOf(e))))
        assertEquals(3, decoded.schema)
        assertEquals(e, decoded.entries.single())
    }

    @Test fun schema2VaultsDecodeWithEmptyDefaults() {
        val v2 = """{"schema":2,"entries":[{"id":"a","title":"Old","type":"LOGIN","createdAt":5,"updatedAt":6}]}"""
        val e = VaultJson.decode(v2.toByteArray()).entries.single()
        assertTrue(e.passkeys.isEmpty())
        assertTrue(e.appSignatures.isEmpty())
    }

    @Test fun secretsNeverAppearInToStringOrSearch() {
        assertFalse(passkey.toString().contains("c2VjcmV0"))
        val e = VaultEntry(id = "a", title = "T", createdAt = 1, updatedAt = 1, passkeys = listOf(passkey))
        assertTrue(e.searchText().contains("example.com"))
        assertFalse(e.searchText().contains("c2vjcmv0"))
    }

    @Test fun passkeyCountsAsSecondFactorCoverage() {
        val withPasskey = VaultEntry(id = "a", title = "T", password = "Correct-Horse-Battery-9", urls = listOf("example.com"), createdAt = 1, updatedAt = 1, passwordChangedAt = 1, passkeys = listOf(passkey))
        val without = withPasskey.copy(id = "b", password = "Another-Unique-Phrase-7", passkeys = emptyList())
        val report = PasswordHealth.analyze(listOf(withPasskey, without), now = 2) { 4 }
        assertEquals(null, report.issues["a"])
        assertEquals(setOf(HealthIssue.MISSING_2FA), report.issues["b"])
    }
}
