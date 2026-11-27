package com.checkmate.workmode

import java.util.Calendar

/**
 * NightCurfew — M51 build: fixed 23:00-06:00 daily app block (NO touch freeze).
 *
 * During the curfew Play Store, Claude, Chrome and the other browsers are bounced Home by the
 * normal blocked-app path (AppAutomationService). The touch freeze on this build stays reserved
 * for the uninstall-guard escalation only; nothing here arms it.
 *
 * Same compile-time-constant idea as [WorkModeSchedule]: no Settings screen, pref or remote
 * config changes these hours, and the clock is [TrustedTime] (network-anchored +
 * elapsedRealtime), not the raw device clock, so changing Settings > Date & time cannot end it.
 */
object NightCurfew {

    /** 24h hour the curfew begins (11 PM). */
    const val START_HOUR = 23

    /** 24h hour the curfew ends on the next calendar day (6 AM). */
    const val END_HOUR = 6

    /** Apps blocked only during the curfew. Package names, matched against the event package. */
    val BLOCKED_APPS: Set<String> = setOf(
        "com.android.vending",            // Play Store
        "com.anthropic.claude",           // Claude
        // Browsers (superset of AppAutomationService.BROWSER_PACKAGES)
        "com.android.chrome",
        "com.chrome.beta",
        "com.chrome.dev",
        "com.chrome.canary",
        "org.mozilla.firefox",
        "org.mozilla.firefox_beta",
        "org.mozilla.focus",
        "com.microsoft.emmx",             // Edge
        "com.brave.browser",
        "com.opera.browser",
        "com.opera.mini.native",
        "com.sec.android.app.sbrowser",   // Samsung Internet (M51 stock browser)
        "com.UCMobile.intl",
        "com.duckduckgo.mobile.android",
        "mark.via.gp",
        "com.kiwibrowser.browser"
    )

    /** True while the trusted clock is inside 23:00-06:00. */
    fun isWithinCurfew(
        cal: Calendar = Calendar.getInstance().apply { timeInMillis = TrustedTime.nowMillis() }
    ): Boolean {
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        return hour >= START_HOUR || hour < END_HOUR
    }
}
