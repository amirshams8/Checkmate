package com.checkmate.workmode

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import com.checkmate.core.AppUsageTracker
import com.checkmate.core.CheckmatePrefs

/**
 * Daily screen-time lock, two layers. Both count ALL foreground time (non-distracting
 * apps included) but only ever block "limited" apps, i.e. launcher apps NOT on the
 * non-distracting allowlist below (video, gallery/photos, browsers, games, social, ...).
 *
 *  1. Total cap: once today's total foreground time reaches the limit (default 3 h), every
 *     limited app is sent Home. Suspended during the daily 16:30-18:00 free window
 *     (see [WorkModeSchedule.isInFreeWindow]).
 *  2. Single-app cap: once ONE limited app has run for the per-app limit (default 2 h today),
 *     that app is sent Home even if the 3 h total is not reached. No free-window or other
 *     exemption: it stops binge sessions (a movie marathon in one player) outright.
 *
 * Resets at midnight with the usage stats. New installs are limited by default.
 *
 * Deliberately separate from [WorkModeManager.essentialPackages]: that set exempts apps
 * from the study-time blocklist, and widening it (WhatsApp, Apple Music, ...) would
 * weaken study blocking. This allowlist only applies once the daily limit is hit.
 *
 * Safety: only packages with a launcher activity can be blocked, so system UI, the
 * keyboard, permission/ADB dialogs and the in-call UI are never touched.
 */
object ScreenTimeLock {

    const val DEFAULT_LIMIT_MS = 3L * 60 * 60 * 1000
    const val DEFAULT_APP_LIMIT_MS = 2L * 60 * 60 * 1000

    // Stored as strings through CheckmatePrefs, same idiom as the rest of WorkModeManager.
    private const val KEY_ENABLED = "screen_time_lock_enabled"      // "0" disables; default on
    private const val KEY_LIMIT_MS = "screen_time_limit_ms"
    private const val KEY_APP_LIMIT_MS = "screen_time_app_limit_ms"
    private const val KEY_EXTRA = "screen_time_allowed_extra"        // comma-separated pkgs

    private const val USAGE_CACHE_MS = 30_000L
    private const val ALLOWED_CACHE_MS = 60_000L

    /**
     * Non-distracting apps: never blocked by either layer. Built from the installed-apps
     * list. Deliberately NOT here (so they count and get capped): OnePlus Gallery, Google
     * Photos, YouTube, VLC, MX Player, ColorOS Video, browsers, Play Store, games, Discord,
     * Viz, uTorrent, YTDLnis, VPN, OnePlus Forums, Theme Store.
     */
    private val FIXED_ALLOWED = setOf(
        // Phone, messaging, assistants, study
        "com.google.android.dialer",
        "com.truecaller",
        "com.google.android.apps.bard",                 // Gemini
        "com.whatsapp",
        "org.telegram.messenger",
        "com.openai.chatgpt",
        "xyz.penpencil.physicswala",                    // PW (PhysicsWallah)
        "com.tribyte.iTutor2",
        "com.examgoal.android.app",
        "com.aakash.myaakashapp",
        "com.quran.labs.androidquran",
        "com.duolingo",
        // Checkmate / Jarvis / dev tooling
        "com.jarvismini",
        "com.jarvismini.devtools",
        "com.termux", "com.termux.api", "com.termux.boot",
        "com.syncwave.app.debug",
        "ca.zgrs.clipper",
        "com.android.adbkeyboard",
        // Shopping, food, travel, payments, telecom
        "com.flipkart.android",
        "in.amazon.mShop.android.shopping",
        "com.oneplus.mall",
        "com.Dominos",
        "com.makemytrip",
        "com.olacabs.customer",
        "com.fampay.in",                                // FamApp
        "com.digilocker.android",
        "com.jio.myjio",
        "com.myairtelapp",
        // Utilities and OEM tools
        "com.oneplus.calculator",
        "com.oneplus.deskclock",
        "com.oneplus.filemanager",
        "com.oneplus.note",
        "com.oneplus.soundrecorder",
        "com.oneplus.backuprestore",
        "com.oneplus.brickmode",
        "net.oneplus.weather",
        "com.oplus.camera",                             // Camera (always allowed)
        "com.oplus.phonemanager",
        "com.oplus.consumerIRApp",
        "com.coloros.compass2",
        "com.compassfree.digitalcompass.forandroid.app",
        "com.android.stk",
        "com.redteamobile.roaming",
        "ru.zdevs.zarchiver",
        "com.rhmsoft.edit",
        "com.aj.renamer",
        "com.simplemobilephotoresizer",
        "com.adobe.scan.android",
        "com.adobe.lrmobile",
        "com.yeahh.pptone",
        "com.brunoschalch.timeuntil",
        "com.monect.portable",
        "com.cuvora.carinfo",
        "com.ivuu",
        "com.connect.enduser",
        // Music apps and audio gear (listening, not watching)
        "com.google.android.apps.youtube.music",        // YT Music
        "com.apple.android.music",                      // Apple Music
        "com.sony.songpal",                             // Music Center
        "com.sony.songpal.mdr",                         // Sound Connect
        "com.fiio.control",
        "com.pittvandewitt.wavelet",
        "com.android.musicfx"
    )

    /** Google packages that the com.google.* wildcard below must NOT allow. */
    private val GOOGLE_LIMITED = setOf(
        "com.google.android.play.games",
        "com.google.android.apps.photos",
        "com.google.android.videos",
        "com.google.android.apps.tv"
    )

    private var cachedLocked = false
    private var cachedLockedAt = -USAGE_CACHE_MS
    private var cachedUsage: Map<String, Long> = emptyMap()
    private var cachedUsageAt = -USAGE_CACHE_MS
    private var cachedAllowed: Set<String> = emptySet()
    private var cachedAllowedAt = -ALLOWED_CACHE_MS

    fun isEnabled(): Boolean = (CheckmatePrefs.getString(KEY_ENABLED, "") ?: "") != "0"

    fun setEnabled(enabled: Boolean) {
        CheckmatePrefs.putString(KEY_ENABLED, if (enabled) "1" else "0")
        cachedLockedAt = -USAGE_CACHE_MS
    }

    fun limitMs(): Long =
        (CheckmatePrefs.getString(KEY_LIMIT_MS, "") ?: "").toLongOrNull()?.takeIf { it > 0 }
            ?: DEFAULT_LIMIT_MS

    /**
     * True once today's total screen time has reached the limit. Cached for 30 s.
     * Never locked during the daily 16:30-18:00 free window ([WorkModeSchedule.isInFreeWindow]);
     * the lock resumes at 18:00 if the limit has been hit.
     */
    @Synchronized
    fun isLocked(context: Context): Boolean {
        if (!isEnabled()) return false
        if (WorkModeSchedule.isInFreeWindow()) return false
        val now = SystemClock.elapsedRealtime()
        if (now - cachedLockedAt >= USAGE_CACHE_MS) {
            cachedLockedAt = now
            cachedLocked = try {
                AppUsageTracker.getTodayTotalMillis(context) >= limitMs()
            } catch (_: Exception) {
                cachedLocked // keep the last known state if the usage query fails
            }
        }
        return cachedLocked
    }

    fun appLimitMs(): Long =
        (CheckmatePrefs.getString(KEY_APP_LIMIT_MS, "") ?: "").toLongOrNull()?.takeIf { it > 0 }
            ?: DEFAULT_APP_LIMIT_MS

    /**
     * True once [pkg] alone has reached the single-app limit today. Cached for 30 s.
     * Not suspended by the free window: it applies even then.
     */
    @Synchronized
    private fun isAppOverCap(context: Context, pkg: String): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - cachedUsageAt >= USAGE_CACHE_MS) {
            cachedUsageAt = now
            try {
                cachedUsage = AppUsageTracker.getTodayUsage(context, limit = Int.MAX_VALUE)
                    .associate { it.packageName to it.foregroundMillis }
            } catch (_: Exception) { /* keep the last known usage */ }
        }
        return (cachedUsage[pkg] ?: 0L) >= appLimitMs()
    }

    /** Apps that are never blocked. Cached for 60 s. */
    @Synchronized
    fun allowedPackages(context: Context): Set<String> {
        val now = SystemClock.elapsedRealtime()
        if (now - cachedAllowedAt < ALLOWED_CACHE_MS && cachedAllowed.isNotEmpty()) return cachedAllowed
        val pm = context.packageManager
        val result = mutableSetOf<String>()

        // Launcher, dialer, Settings, Checkmate, ChatGPT, Gemini, PW, YT Music, ...
        result += WorkModeManager.essentialPackages(context)
        result += FIXED_ALLOWED

        // Every installed music app, however it's packaged.
        try {
            val music = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MUSIC)
            pm.queryIntentActivities(music, 0).forEach { it.activityInfo?.packageName?.let(result::add) }
        } catch (_: Exception) { }

        // Google apps, except the Play Store, YouTube, Photos and Play Games (YT Music is allowed above).
        try {
            @Suppress("DEPRECATION")
            pm.getInstalledApplications(0)
                .map { it.packageName }
                .filter { it.startsWith("com.google.") && !it.contains("youtube") && it !in GOOGLE_LIMITED }
                .forEach(result::add)
        } catch (_: Exception) { }
        result -= "com.android.vending"

        // Guardian-extendable without a rebuild.
        (CheckmatePrefs.getString(KEY_EXTRA, "") ?: "")
            .split(",").map { it.trim() }.filterTo(result) { it.isNotBlank() }

        cachedAllowed = result
        cachedAllowedAt = now
        return result
    }

    /**
     * True if [pkg] should be bounced right now: a user-facing app that is not on the
     * non-distracting allowlist AND either the 3 h total is hit or this app alone hit
     * the single-app limit.
     */
    fun shouldBlock(context: Context, pkg: String): Boolean {
        if (!isEnabled()) return false
        if (pkg == context.packageName) return false
        if (pkg in allowedPackages(context)) return false
        if (!isLocked(context) && !isAppOverCap(context, pkg)) return false
        return try {
            context.packageManager.getLaunchIntentForPackage(pkg) != null
        } catch (_: Exception) { false }
    }
}
