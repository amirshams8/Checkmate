package com.checkmate.workmode

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.SystemClock
import java.util.Calendar

/**
 * BrowserLock — M51 build: Play Store, Chrome, Samsung Internet and every other browser are
 * blocked at ALL times except the daily 16:30-18:00 free slot.
 *
 * App block only (the normal blocked-app path in AppAutomationService / ForegroundPinGate):
 * a blocked app is bounced Home, floating windows are swept and covered. No touch freeze.
 *
 * Deliberately independent of Work Mode / [WorkModeManager.isEnforcing]: HolidaySchedule can
 * ease the usual 18:00-07:00 window on a guardian-marked holiday, and that must NOT open the
 * browsers. The only way these apps are reachable is the 16:30-18:00 slot itself
 * ([WorkModeSchedule.isInFreeWindow], trusted clock, same slot Work Mode and ScreenTimeLock use).
 *
 * "All other browsers" is two layers:
 *  1. [PACKAGES]: Play Store plus a fixed list of known browsers.
 *  2. [installedBrowsers]: every installed app that resolves a plain https:// link, found through
 *     PackageManager, so a browser installed from anywhere (APK, Galaxy Store, ...) is covered
 *     without a rebuild. Needs <queries> / QUERY_ALL_PACKAGES, which the manifest already has.
 *
 * Essential packages (launcher, dialer, Settings, Checkmate, doubt-solving apps) are always
 * subtracted, so a dynamic match can never lock the student out of the phone.
 */
object BrowserLock {

    /** Play Store plus known browsers. Package names, matched against the event package. */
    val PACKAGES: Set<String> = setOf(
        "com.android.vending",            // Play Store
        // Browsers (superset of AppAutomationService.BROWSER_PACKAGES)
        "com.android.chrome",
        "com.chrome.beta",
        "com.chrome.dev",
        "com.chrome.canary",
        "com.google.android.apps.chrome",
        "org.mozilla.firefox",
        "org.mozilla.firefox_beta",
        "org.mozilla.fenix",
        "org.mozilla.focus",
        "com.microsoft.emmx",             // Edge
        "com.brave.browser",
        "com.opera.browser",
        "com.opera.mini.native",
        "com.opera.gx",
        "com.sec.android.app.sbrowser",   // Samsung Internet (M51 stock browser)
        "com.sec.android.app.sbrowser.beta",
        "com.UCMobile.intl",
        "com.uc.browser.en",
        "com.duckduckgo.mobile.android",
        "mark.via.gp",
        "com.kiwibrowser.browser",
        "com.vivaldi.browser",
        "com.yandex.browser",
        "com.ecosia.android",
        "com.mi.globalbrowser",
        "com.android.browser",
        "org.chromium.chrome",
        "com.cloudmosa.puffinFree",
        "acr.browser.lightning",
        "org.torproject.torbrowser"
    )

    private const val CACHE_MS = 60_000L
    @Volatile private var cached: Set<String> = emptySet()
    @Volatile private var cachedAt = 0L

    /** True whenever the browsers and Play Store must be blocked: everything outside 16:30-18:00. */
    fun isActive(
        cal: Calendar = Calendar.getInstance().apply { timeInMillis = TrustedTime.nowMillis() }
    ): Boolean = !WorkModeSchedule.isInFreeWindow(cal)

    /** 24h hour the night curfew begins (11 PM) / ends on the next calendar day (6 AM). */
    const val NIGHT_START_HOUR = 23
    const val NIGHT_END_HOUR = 6

    /**
     * Apps blocked only during the 23:00-06:00 night curfew: the Claude app. The claude.ai
     * website needs no separate rule here: every browser is already blocked all night
     * ([isActive] is always true then, the free slot is 16:30-18:00), so it cannot be opened.
     */
    val NIGHT_PACKAGES: Set<String> = setOf("com.anthropic.claude")

    /**
     * Websites blocked in every browser at ALL times, including the 16:30-18:00 free slot when
     * the browsers themselves are open. Checked by AppAutomationService's URL scan (address bar
     * read, Back on a match). Independent of Work Mode, like the rest of this object.
     */
    val ALWAYS_BLOCKED_DOMAINS: Set<String> = setOf("claude.ai")

    /** True while the trusted clock is inside 23:00-06:00. */
    fun isNight(
        cal: Calendar = Calendar.getInstance().apply { timeInMillis = TrustedTime.nowMillis() }
    ): Boolean {
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        return hour >= NIGHT_START_HOUR || hour < NIGHT_END_HOUR
    }

    /** Every installed app that can open a plain https:// link (i.e. a browser). Cached for 60 s. */
    private fun installedBrowsers(context: Context): Set<String> {
        val now = SystemClock.elapsedRealtime()
        if (now - cachedAt < CACHE_MS && cached.isNotEmpty()) return cached
        val found = mutableSetOf<String>()
        try {
            val probe = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.example.com"))
                .addCategory(Intent.CATEGORY_BROWSABLE)
            context.packageManager.queryIntentActivities(probe, PackageManager.MATCH_ALL)
                .forEach { info -> info.activityInfo?.packageName?.let { found.add(it) } }
        } catch (_: Exception) { /* best-effort: the fixed list still applies */ }
        cached = found
        cachedAt = now
        return found
    }

    /**
     * Packages to block while [isActive]: [PACKAGES] plus every installed browser, minus the
     * essentials. Call only when [isActive] is true; it does not check the clock itself.
     */
    fun targets(context: Context): Set<String> {
        val essential = try { WorkModeManager.essentialPackages(context) } catch (_: Exception) { emptySet() }
        return (PACKAGES + installedBrowsers(context)) - essential
    }
}
