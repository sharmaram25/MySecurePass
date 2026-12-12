package com.mysecurepass.core.vault

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MatchingTest {
    private val bankSig = "a".repeat(64)
    private val evilSig = "b".repeat(64)

    private fun entry(vararg urls: String, sigs: Map<String, String> = emptyMap()) =
        VaultEntry(id = "1", title = "t", urls = urls.toList(), createdAt = 0, updatedAt = 0, appSignatures = sigs)

    private fun app(pkg: String, vararg sigs: String) = Requester(pkg, sigs.toSet(), verifiedWebDomain = null)
    private fun browser(domain: String) = Requester("com.android.chrome", setOf("c".repeat(64)), verifiedWebDomain = domain)

    @Test fun phishingAppClaimingAWebDomainGetsNothing() {
        // The old matcher trusted the domain an app reported for its own fields.
        val bank = entry("bank.com")
        assertTrue(Matching.matches(bank, "com.evil", "bank.com"))
        // The new one only honours domains vouched for by a verified browser.
        assertEquals(MatchKind.NONE, Matching.classify(bank, app("com.evil", evilSig)))
    }

    @Test fun verifiedBrowsersMatchBySite() {
        val bank = entry("https://www.bank.com/login")
        assertEquals(MatchKind.DOMAIN, Matching.classify(bank, browser("bank.com")))
        assertEquals(MatchKind.DOMAIN, Matching.classify(bank, browser("accounts.bank.com")))
        assertEquals(MatchKind.NONE, Matching.classify(bank, browser("notbank.com")))
        assertEquals(MatchKind.NONE, Matching.classify(bank, browser("bank.com.evil.net")))
    }

    @Test fun browsersNeverMatchOnTheirOwnPackage() {
        // Linking a login to "Chrome" would offer it on every website.
        val e = entry("androidapp://com.android.chrome")
        assertEquals(MatchKind.NONE, Matching.classify(e, browser("bank.com")))
    }

    @Test fun appSignaturesArePinned() {
        val linked = entry("androidapp://com.bank", sigs = mapOf("com.bank" to bankSig.uppercase()))
        assertEquals(MatchKind.APP_VERIFIED, Matching.classify(linked, app("com.bank", bankSig)))
        assertEquals(MatchKind.APP_MISMATCH, Matching.classify(linked, app("com.bank", evilSig)))
        assertEquals(MatchKind.NONE, Matching.classify(linked, app("com.other", bankSig)))
        assertTrue(MatchKind.APP_VERIFIED.direct)
        assertFalse(MatchKind.APP_MISMATCH.direct)
    }

    @Test fun unpinnedAppsNeedConfirmation() {
        val typedIn = entry("androidapp://com.bank")
        assertEquals(MatchKind.APP_UNPINNED, Matching.classify(typedIn, app("com.bank", bankSig)))
        assertFalse(MatchKind.APP_UNPINNED.direct)
        // When the certificate can't be read, a pinned app is still not filled silently.
        val pinned = entry("androidapp://com.bank", sigs = mapOf("com.bank" to bankSig))
        assertEquals(MatchKind.APP_UNPINNED, Matching.classify(pinned, app("com.bank")))
    }

    @Test fun linkingAddsTheAppOnceAndPinsIt() {
        val e = entry("bank.com").linkedToApp("com.bank", bankSig.uppercase(), now = 5)
        assertEquals(listOf("bank.com", "androidapp://com.bank"), e.urls)
        assertEquals(bankSig, e.appSignatures["com.bank"])
        assertEquals(5, e.updatedAt)
        val again = e.linkedToApp("com.bank", bankSig, now = 6)
        assertEquals(2, again.urls.size)
    }
}
