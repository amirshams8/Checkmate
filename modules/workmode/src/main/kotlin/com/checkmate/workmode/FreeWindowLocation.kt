package com.checkmate.workmode

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.checkmate.core.CheckmatePrefs
import java.util.Calendar

/**
 * Location-aware free window.
 *
 * At home the free window opens at 16:30 ([WorkModeSchedule.SPECIAL_END_HOUR]); when Sir is away
 * from home (coaching in Dhanbad, travelling) it opens at 15:15 because the trip home eats that time.
 *
 * The decision is taken ONCE per day from a single fix sampled in the 15:00-15:30 decision window,
 * and persisted for that day, so walking home later cannot flip it. Everything fails strict: no
 * permission, no fix, a stale or imprecise fix, a mock-provider fix, or a missed decision window
 * all mean "home" (16:30). Location can only ever make the window open EARLIER, never later.
 *
 * Needs ACCESS_FINE_LOCATION + ACCESS_BACKGROUND_LOCATION granted (adb pm grant works).
 */
object FreeWindowLocation {

    // Home: 23.6593851, 86.4655311 (Sindri). Coaching (Aakash, Saraidhela Rd, Dhanbad) is ~17 km
    // away, so any fix more than HOME_RADIUS_M from home counts as "away", coaching included.
    const val HOME_LAT = 23.6593851
    const val HOME_LON = 86.4655311
    const val HOME_RADIUS_M = 3000f

    /** Free window start when away from home. */
    const val AWAY_END_HOUR = 15
    const val AWAY_END_MINUTE = 15

    private const val DECIDE_FROM_MIN = 15 * 60
    private const val DECIDE_UNTIL_MIN = 15 * 60 + 30
    private const val MAX_FIX_AGE_MS = 20 * 60_000L
    private const val MAX_FIX_ACCURACY_M = 2500f
    private const val KEY_DECISION = "free_window_location_decision" // "yyyyMMdd:away" | "yyyyMMdd:home"

    @Volatile private var inFlight = false

    private fun trustedCal(): Calendar =
        Calendar.getInstance().apply { timeInMillis = TrustedTime.nowMillis() }

    private fun dayKey(cal: Calendar): String =
        (cal.get(Calendar.YEAR) * 10000 + (cal.get(Calendar.MONTH) + 1) * 100 + cal.get(Calendar.DAY_OF_MONTH)).toString()

    /** True only if today's decision was taken and was "away". Undecided means home. */
    fun isAwayToday(cal: Calendar = trustedCal()): Boolean =
        CheckmatePrefs.getString(KEY_DECISION, "") == "${dayKey(cal)}:away"

    private fun decidedToday(cal: Calendar): Boolean =
        (CheckmatePrefs.getString(KEY_DECISION, "") ?: "").startsWith("${dayKey(cal)}:")

    /** Call from the 15:00 alarm and the periodic service tick; a no-op outside the decision window. */
    fun refreshIfDue(context: Context) {
        val cal = trustedCal()
        val minuteOfDay = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        if (minuteOfDay < DECIDE_FROM_MIN || minuteOfDay >= DECIDE_UNTIL_MIN) return
        if (decidedToday(cal)) return
        if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
        try {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val fix = freshestUsableFix(lm)
            if (fix != null) decide(context, fix) else requestCurrent(context, lm)
        } catch (_: Exception) { /* fail strict: stay undecided = home window */ }
    }

    @Suppress("DEPRECATION")
    private fun usable(loc: Location): Boolean {
        val mock = if (Build.VERSION.SDK_INT >= 31) loc.isMock else loc.isFromMockProvider
        if (mock) return false
        val ageMs = (SystemClock.elapsedRealtimeNanos() - loc.elapsedRealtimeNanos) / 1_000_000L
        if (ageMs < 0 || ageMs > MAX_FIX_AGE_MS) return false
        return !loc.hasAccuracy() || loc.accuracy <= MAX_FIX_ACCURACY_M
    }

    @Suppress("MissingPermission")
    private fun freshestUsableFix(lm: LocationManager): Location? =
        lm.getProviders(true)
            .mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }
            .filter { usable(it) }
            .maxByOrNull { it.elapsedRealtimeNanos }

    @Suppress("MissingPermission")
    private fun requestCurrent(context: Context, lm: LocationManager) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || inFlight) return
        val provider = listOf("fused", LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            .firstOrNull { runCatching { lm.isProviderEnabled(it) }.getOrDefault(false) } ?: return
        inFlight = true
        val cancel = CancellationSignal()
        Handler(Looper.getMainLooper()).postDelayed({ cancel.cancel(); inFlight = false }, 25_000L)
        lm.getCurrentLocation(provider, cancel, androidx.core.content.ContextCompat.getMainExecutor(context)) { loc ->
            inFlight = false
            if (loc != null && usable(loc)) decide(context, loc)
        }
    }

    private fun decide(context: Context, loc: Location) {
        val cal = trustedCal()
        if (decidedToday(cal)) return
        val out = FloatArray(1)
        Location.distanceBetween(HOME_LAT, HOME_LON, loc.latitude, loc.longitude, out)
        val away = out[0] > HOME_RADIUS_M
        CheckmatePrefs.putString(KEY_DECISION, "${dayKey(cal)}:${if (away) "away" else "home"}")
        WorkModeManager.evaluateSchedule(context)
    }
}
