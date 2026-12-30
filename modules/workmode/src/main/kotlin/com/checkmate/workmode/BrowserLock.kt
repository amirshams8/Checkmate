package com.checkmate.workmode

import android.content.Context
import java.util.Calendar

/**
 * BrowserLock — M51 build: the Play Store, the Claude app, Chrome, Brave and the claude.ai website
 * (in any other browser) are blocked at ALL times except the daily 16:30-18:00 free slot.
 *
 * NARROWED (misfire fix): this used to block every browser plus every installed app that
 * resolves a plain https:// link (PackageManager probe). That dynamic layer swept up the
 * Samsung dialer and other apps that merely handle web links, so it is gone. Now only the
 * named packages in [PACKAGES] are bounced, and only the [DOMAINS] are blocked in browsers
 * (URL-bar check in AppAutomationService via [DomainPolicy]). Browsers in general, Instagram,
 * YouTube and the dialer are NOT touched by this lock (ScrollGuard is also switched off for
 * Instagram/YouTube in this build).
 *
 * App block only (the normal blocked-app path in AppAutomationService / ForegroundPinGate):
 * a blocked app is bounced Home, floating windows are swept and covered. No touch freeze.
 *
 * Deliberately independent of Work Mode / [WorkModeManager.isEnforcing]: HolidaySchedule can
 * ease the usual 18:00-07:00 window on a guardian-marked holiday, and that must NOT open the
 * Play Store or claude.ai. The only way they are reachable is the 16:30-18:00 slot itself
 * ([WorkModeSchedule.isInFreeWindow], trusted clock, same slot Work Mode and ScreenTimeLock use).
 *
 * Essential packages (launcher, dialer, Settings, Checkmate, doubt-solving apps) are always
 * subtracted in [targets] as a safety net.
 */
object BrowserLock {

    /** Apps bounced while the lock is on. Package names, matched against the event package. */
    val PACKAGES: Set<String> = setOf(
        "com.android.vending",            // Play Store
        "com.anthropic.claude",           // Claude app
        "com.android.chrome",             // Chrome
        "com.brave.browser"               // Brave
    )

    /** Websites blocked in browsers while the lock is on (host or any subdomain). */
    val DOMAINS: Set<String> = setOf(
        "claude.ai"
    )

    /** 24h hour the overnight/morning YouTube & Instagram lock ends (10:00 AM, exclusive). */
    const val SOCIAL_END_HOUR = 10

    /** YouTube & Instagram apps blocked during 00:00-10:00 (YouTube Music stays allowed). */
    val SOCIAL_PACKAGES: Set<String> = setOf(
        "com.google.android.youtube",     // YouTube
        "com.instagram.android"           // Instagram
    )

    /** YouTube & Instagram websites blocked in browsers during 00:00-10:00. */
    val SOCIAL_DOMAINS: Set<String> = setOf(
        "youtube.com",
        "youtu.be",
        "instagram.com"
    )

    /** True whenever the lock must be enforced: everything outside 16:30-18:00. */
    fun isActive(
        cal: Calendar = Calendar.getInstance().apply { timeInMillis = TrustedTime.nowMillis() }
    ): Boolean = !WorkModeSchedule.isInFreeWindow(cal)

    /** True while the trusted clock is between 00:00 (inclusive) and 10:00 (exclusive). */
    fun isSocialLockActive(
        cal: Calendar = Calendar.getInstance().apply { timeInMillis = TrustedTime.nowMillis() }
    ): Boolean = cal.get(Calendar.HOUR_OF_DAY) < SOCIAL_END_HOUR

    /**
     * Packages to block while [isActive]: [PACKAGES] minus the essentials. Call only when
     * [isActive] is true; it does not check the clock itself.
     */
    fun targets(context: Context): Set<String> {
        val essential = try { WorkModeManager.essentialPackages(context) } catch (_: Exception) { emptySet() }
        return PACKAGES - essential
    }

    /**
     * Social packages to block while [isSocialLockActive] (00:00-10:00): [SOCIAL_PACKAGES]
     * minus essentials.
     */
    fun socialTargets(context: Context): Set<String> {
        val essential = try { WorkModeManager.essentialPackages(context) } catch (_: Exception) { emptySet() }
        return SOCIAL_PACKAGES - essential
    }
}
