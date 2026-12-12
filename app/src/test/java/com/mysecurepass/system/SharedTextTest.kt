package com.mysecurepass.system

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SharedTextTest {
    @Test fun browserShareBecomesASiteSearch() {
        assertEquals(PendingAction.Search("github.com"), AppShortcuts.fromSharedText("Sign in to GitHub https://www.github.com/login?return_to=%2F"))
        assertEquals(PendingAction.Search("example.co.uk"), AppShortcuts.fromSharedText("example.co.uk"))
    }

    @Test fun otpauthLinksBecome2faSetup() {
        val uri = "otpauth://totp/Example:alice?secret=JBSWY3DPEHPK3PXP&issuer=Example"
        assertEquals(PendingAction.AddTotp(uri), AppShortcuts.fromSharedText("  $uri  "))
    }

    @Test fun invalidInputIsIgnored() {
        assertNull(AppShortcuts.fromSharedText("just some words"))
        assertNull(AppShortcuts.fromSharedText("otpauth://totp/x?secret=!!!"))
        assertNull(AppShortcuts.fromSharedText("androidapp://com.example"))
    }
}
