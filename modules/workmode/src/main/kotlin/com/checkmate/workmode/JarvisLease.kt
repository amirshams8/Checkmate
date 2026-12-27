package com.checkmate.workmode

import android.content.Context
import android.net.Uri
import android.provider.Settings

/**
 * Short-lived ADB/Jarvis automation lease stored in Settings.Global.
 *
 * Only privileged shell (ADB) can write Settings.Global; normal apps and the user UI
 * cannot. While active, Checkmate yields NightCurfew and distraction-app bounces so
 * Jarvis tools and qbank_capture can drive the screen without interference, while
 * UninstallGuard stays 100% active.
 *
 * Grant via ADB:
 *   adb shell settings put global checkmate_jarvis_lease_until $(( $(date +%s) * 1000 + 600000 ))
 * Revoke via ADB:
 *   adb shell settings put global checkmate_jarvis_lease_until 0
 */
object JarvisLease {
    const val SETTING_KEY = "checkmate_jarvis_lease_until"
    const val MAX_LEASE_MS = 30L * 60_000L

    val settingUri: Uri
        get() = Settings.Global.getUriFor(SETTING_KEY)

    fun isActive(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        val until = try {
            Settings.Global.getLong(context.contentResolver, SETTING_KEY, 0L)
        } catch (_: Exception) {
            0L
        }
        if (until <= nowMs) return false
        return (until - nowMs) <= MAX_LEASE_MS
    }
}
