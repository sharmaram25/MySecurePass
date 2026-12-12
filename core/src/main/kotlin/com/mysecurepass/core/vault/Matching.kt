package com.mysecurepass.core.vault

/**
 * Who is asking for a credential, as established by the operating system rather than by the
 * content of the screen. The distinction matters: any app can label its own text fields with a
 * web domain, so a domain is only trusted when a verified browser reports it.
 */
data class Requester(
    val packageName: String,
    /** Lowercase hex SHA-256 digests of the app's signing certificates (empty if unknown). */
    val signerDigests: Set<String>,
    /** The page's domain, set only when [packageName] is a verified browser. */
    val verifiedWebDomain: String?,
)

enum class MatchKind {
    NONE,

    /** Saved website matches the page a verified browser is showing. */
    DOMAIN,

    /** Saved app, and its signing certificate matches the one pinned on first use. */
    APP_VERIFIED,

    /** Saved app with no pinned certificate yet (e.g. typed in or imported). Needs one confirmation. */
    APP_UNPINNED,

    /** Saved app, but a *different* signing certificate: an impostor reusing the package name. */
    APP_MISMATCH,
    ;

    /** Safe to offer without the user confirming the app first. */
    val direct: Boolean get() = this == DOMAIN || this == APP_VERIFIED
}

/** Matches vault entries against an Android package or a web domain (for autofill, passkeys and search). */
object Matching {
    const val ANDROID_APP_SCHEME = "androidapp://"

    /** Normalises user input like `https://www.Example.com/login` to `example.com`. */
    fun normalizeHost(input: String): String? {
        var s = input.trim().lowercase()
        if (s.isEmpty() || s.startsWith(ANDROID_APP_SCHEME)) return null
        s = s.substringAfter("://")
        s = s.substringBefore('/').substringBefore('?').substringBefore('#')
        s = s.substringAfterLast('@').substringBefore(':')
        s = s.removePrefix("www.").trimEnd('.')
        if (s.isEmpty() || !s.contains('.') || s.any { !(it.isLetterOrDigit() || it == '.' || it == '-') }) return null
        return s
    }

    fun packageOf(url: String): String? =
        url.trim().takeIf { it.startsWith(ANDROID_APP_SCHEME, ignoreCase = true) }
            ?.substring(ANDROID_APP_SCHEME.length)?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * Exact host or a subdomain of the saved host (`accounts.example.com` matches a saved
     * `example.com`), never the other way round and never by suffix alone (`badexample.com` does
     * not match `example.com`).
     */
    fun hostMatches(saved: String, host: String): Boolean = host == saved || host.endsWith(".$saved")

    /** True if any saved website of [entry] matches [webDomain]. */
    fun domainMatches(entry: VaultEntry, webDomain: String): Boolean {
        val host = normalizeHost(webDomain) ?: return false
        return entry.urls.any { url -> normalizeHost(url)?.let { hostMatches(it, host) } == true }
    }

    /** How [entry] relates to [requester]. Browsers match on the site, never on their own package. */
    fun classify(entry: VaultEntry, requester: Requester): MatchKind {
        requester.verifiedWebDomain?.let { return if (domainMatches(entry, it)) MatchKind.DOMAIN else MatchKind.NONE }
        if (entry.urls.none { packageOf(it) == requester.packageName }) return MatchKind.NONE
        val pinned = entry.appSignatures[requester.packageName] ?: return MatchKind.APP_UNPINNED
        return when {
            requester.signerDigests.isEmpty() -> MatchKind.APP_UNPINNED // can't check: ask the user
            pinned.lowercase() in requester.signerDigests -> MatchKind.APP_VERIFIED
            else -> MatchKind.APP_MISMATCH
        }
    }

    /**
     * Legacy, permissive check used only for search ranking and the "Match" label in pickers.
     * Never use it to decide whether a secret may be released.
     */
    fun matches(entry: VaultEntry, packageName: String?, webDomain: String?): Boolean {
        if (webDomain != null && domainMatches(entry, webDomain)) return true
        return packageName != null && entry.urls.any { packageOf(it) == packageName }
    }
}
