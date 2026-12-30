package com.checkmate.workmode

/**
 * DomainPolicy — pure decision helper for AppAutomationService's browser URL check.
 *
 * BUGFIX (post-skip lockdown website bypass): the URL check ran only while
 * WorkModeManager.isEnforcing() and only looked at the "blocked_domains" pref, while the
 * post-skip lockdown works on package names (the escalation watchlist). Outside the
 * scheduled window, with no active session, a lockdown therefore bounced the Instagram /
 * YouTube apps but left instagram.com / youtube.com open in any browser. During a lockdown
 * the check now also runs, and also blocks the web addresses of the default watchlist apps.
 *
 * Kept free of Android and prefs access so it can be unit tested on the JVM.
 */
object DomainPolicy {

    /** Web addresses of the apps in WorkModeManager's default escalation watchlist. */
    val LOCKDOWN_DOMAINS: Set<String> = setOf(
        "instagram.com",
        "youtube.com",
        "youtu.be",
        "tiktok.com",
        "snapchat.com",
        "facebook.com",
        "fb.com",
        "twitter.com",
        "x.com",
        "reddit.com"
    )

    /**
     * True when the browser URL check must run: Work Mode enforcement, a post-skip lockdown,
     * or (M51 build) [BrowserLock] / the 00:00-10:00 social lock being on.
     */
    fun urlCheckActive(
        enforcing: Boolean,
        inLockdown: Boolean,
        browserLock: Boolean = false,
        socialLock: Boolean = false
    ): Boolean = enforcing || inLockdown || browserLock || socialLock

    /**
     * Domains treated as blocked: the guardian's blocked list while enforcing, that list
     * plus [LOCKDOWN_DOMAINS] while a lockdown is active, (M51 build) [BrowserLock.DOMAINS]
     * (claude.ai) while the browser lock is on, and [BrowserLock.SOCIAL_DOMAINS]
     * (youtube.com / youtu.be / instagram.com) while the 00:00-10:00 social lock is on.
     */
    fun blockedDomains(
        enforcing: Boolean,
        inLockdown: Boolean,
        blocked: Set<String>,
        browserLock: Boolean = false,
        socialLock: Boolean = false
    ): Set<String> {
        val result = mutableSetOf<String>()
        if (enforcing || inLockdown) result += blocked
        if (inLockdown) result += LOCKDOWN_DOMAINS
        if (browserLock) result += BrowserLock.DOMAINS
        if (socialLock) result += BrowserLock.SOCIAL_DOMAINS
        return result
    }

    /** The blocked domain [hostname] equals or is a subdomain of, or null. */
    fun match(hostname: String, domains: Set<String>): String? =
        domains.firstOrNull { d -> hostname == d || hostname.endsWith(".$d") }
}
