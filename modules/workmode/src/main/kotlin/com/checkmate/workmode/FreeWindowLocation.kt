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

data class AwayLocationState(
    val dayKey: String?,
    val wasAwayToday: Boolean,
    val awayActive: Boolean,
    val returnedHomeToday: Boolean,
    val lastFreshAwayFixMs: Long
)

/**
 * Pure JVM geofence state machine for [FreeWindowLocation].
 *
 * Rules:
 *  - Any fresh, non-mock fix farther than [HOME_RADIUS_M] from home activates the away exemption
 *    and refreshes [AwayLocationState.lastFreshAwayFixMs].
 *  - The first accurate fix within [HOME_RADIUS_M] after having been away sets
 *    [AwayLocationState.returnedHomeToday] = true, permanently revoking the away exemption for the
 *    rest of that calendar day so walking back home immediately re-engages [PlanCompletionGate].
 *  - Missing or mock fixes drop [AwayLocationState.awayActive] immediately (fail-strict).
 *  - Noisy fixes (`accuracyMeters > MAX_ACCEPTABLE_ACCURACY_M`) are ignored so a stray cell jump
 *    neither grants nor revokes away status prematurely.
 *  - If location is turned off after leaving coaching, [isCurrentlyAway] expires automatically
 *    after [MAX_AWAY_FIX_AGE_MS] (12 min) — fail-strict back to home enforcement.
 */
object AwayGeofenceRules {

    const val HOME_RADIUS_M = 3_000f
    const val MAX_ACCEPTABLE_ACCURACY_M = 500f
    const val MAX_AWAY_FIX_AGE_MS = 12L * 60 * 1_000L

    fun onLocationSample(
        prev: AwayLocationState,
        todayKey: String,
        nowMs: Long,
        distanceFromHomeMeters: Float?,
        accuracyMeters: Float?,
        isMock: Boolean
    ): AwayLocationState {
        val base = if (prev.dayKey == todayKey) {
            prev
        } else {
            AwayLocationState(
                dayKey = todayKey,
                wasAwayToday = false,
                awayActive = false,
                returnedHomeToday = false,
                lastFreshAwayFixMs = 0L
            )
        }

        if (base.returnedHomeToday) return base.copy(awayActive = false)

        if (isMock || distanceFromHomeMeters == null || accuracyMeters == null) {
            return base.copy(awayActive = false)
        }

        if (accuracyMeters > MAX_ACCEPTABLE_ACCURACY_M) return base

        return if (distanceFromHomeMeters > HOME_RADIUS_M) {
            base.copy(
                wasAwayToday = true,
                awayActive = true,
                lastFreshAwayFixMs = nowMs
            )
        } else {
            base.copy(
                awayActive = false,
                returnedHomeToday = base.wasAwayToday || base.returnedHomeToday
            )
        }
    }

    fun isCurrentlyAway(state: AwayLocationState, todayKey: String, nowMs: Long): Boolean {
        if (state.dayKey != todayKey) return false
        if (state.returnedHomeToday || !state.awayActive) return false
        val ageMs = nowMs - state.lastFreshAwayFixMs
        return ageMs in 0..MAX_AWAY_FIX_AGE_MS
    }
}

/**
 * Location-aware free window with live return-home enforcement.
 *
 * While Sir is away from home (coaching in Dhanbad, travelling — > 3 km from home), the free
 * window opens at 15:15 and stays exempt from [PlanCompletionGate] until 18:00. Polled continuously
 * during 15:00–18:00: the moment an accurate, non-mock fix lands within 3 km of home, the away
 * exemption is revoked for the rest of the day and [PlanCompletionGate] immediately enforces the
 * daily verified-QP floor.
 *
 * Everything fails strict: no permission, no fix, a stale or mocked fix, or disabling location
 * services all fall back to home enforcement.
 *
 * Needs ACCESS_FINE_LOCATION + ACCESS_BACKGROUND_LOCATION granted (adb pm grant works).
 */
object FreeWindowLocation {

    // Home: 23.6593851, 86.4655311 (Sindri). Coaching (Aakash, Saraidhela Rd, Dhanbad) is ~17 km
    // away, so any fix more than HOME_RADIUS_M from home counts as "away", coaching included.
    const val HOME_LAT = 23.6593851
    const val HOME_LON = 86.4655311
    const val HOME_RADIUS_M = AwayGeofenceRules.HOME_RADIUS_M

    /** Free window start when away from home. */
    const val AWAY_END_HOUR = 15
    const val AWAY_END_MINUTE = 15

    private const val WATCH_FROM_MIN = 15 * 60
    private const val WATCH_UNTIL_MIN = 18 * 60
    private const val POLL_INTERVAL_MS = 3L * 60_000L
    private const val MAX_CACHED_FIX_AGE_MS = 3L * 60_000L

    private const val KEY_DAY = "free_window_loc_day"
    private const val KEY_WAS_AWAY = "free_window_loc_was_away"
    private const val KEY_AWAY_ACTIVE = "free_window_loc_away_active"
    private const val KEY_RETURNED_HOME = "free_window_loc_returned_home"
    private const val KEY_LAST_AWAY_MS = "free_window_loc_last_away_ms"

    @Volatile private var inFlight = false
    @Volatile private var lastPollElapsedMs = -POLL_INTERVAL_MS

    private fun trustedCal(): Calendar =
        Calendar.getInstance().apply { timeInMillis = TrustedTime.nowMillis() }

    private fun dayKey(cal: Calendar): String =
        (cal.get(Calendar.YEAR) * 10000 +
            (cal.get(Calendar.MONTH) + 1) * 100 +
            cal.get(Calendar.DAY_OF_MONTH)).toString()

    private fun loadState(): AwayLocationState = AwayLocationState(
        dayKey = CheckmatePrefs.getString(KEY_DAY, null)?.takeIf { it.isNotBlank() },
        wasAwayToday = CheckmatePrefs.getBoolean(KEY_WAS_AWAY, false),
        awayActive = CheckmatePrefs.getBoolean(KEY_AWAY_ACTIVE, false),
        returnedHomeToday = CheckmatePrefs.getBoolean(KEY_RETURNED_HOME, false),
        lastFreshAwayFixMs = CheckmatePrefs.getLong(KEY_LAST_AWAY_MS, 0L)
    )

    private fun saveState(state: AwayLocationState) {
        CheckmatePrefs.putString(KEY_DAY, state.dayKey ?: "")
        CheckmatePrefs.putBoolean(KEY_WAS_AWAY, state.wasAwayToday)
        CheckmatePrefs.putBoolean(KEY_AWAY_ACTIVE, state.awayActive)
        CheckmatePrefs.putBoolean(KEY_RETURNED_HOME, state.returnedHomeToday)
        CheckmatePrefs.putLong(KEY_LAST_AWAY_MS, state.lastFreshAwayFixMs)
    }

    /** True only while a fresh, non-mock away fix is active and Sir has not returned home today. */
    fun isCurrentlyAway(cal: Calendar = trustedCal()): Boolean =
        AwayGeofenceRules.isCurrentlyAway(
            state = loadState(),
            todayKey = dayKey(cal),
            nowMs = cal.timeInMillis
        )

    /** Compatibility alias kept for existing callers. */
    fun isAwayToday(cal: Calendar = trustedCal()): Boolean = isCurrentlyAway(cal)

    fun hasReturnedHomeToday(cal: Calendar = trustedCal()): Boolean {
        val state = loadState()
        return state.dayKey == dayKey(cal) && state.returnedHomeToday
    }

    /**
     * Call from the 15:00/15:15 alarms, AppAutomationService's 30 s tick, and ReminderService's
     * 5-min geofence loop. Throttled to once every [POLL_INTERVAL_MS] inside 15:00–18:00; no-op
     * outside that window or once Sir has returned home for the day.
     */
    fun refreshIfDue(context: Context, force: Boolean = false) {
        val cal = trustedCal()
        val minuteOfDay = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        if (minuteOfDay < WATCH_FROM_MIN || minuteOfDay >= WATCH_UNTIL_MIN) return

        val today = dayKey(cal)
        val current = loadState()
        if (current.dayKey == today && current.returnedHomeToday) return

        val elapsed = SystemClock.elapsedRealtime()
        if (!force && elapsed - lastPollElapsedMs < POLL_INTERVAL_MS) return
        lastPollElapsedMs = elapsed

        if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            applySample(context, cal, distanceMeters = null, accuracyMeters = null, isMock = false)
            return
        }
        try {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val fix = freshestCachedFix(lm)
            if (fix != null) {
                applyFix(context, fix)
            } else {
                requestCurrent(context, lm)
            }
        } catch (_: Exception) {
            /* fail strict: let any active away fix expire on its own */
        }
    }

    @Suppress("DEPRECATION")
    private fun isMockLocation(loc: Location): Boolean =
        if (Build.VERSION.SDK_INT >= 31) loc.isMock else loc.isFromMockProvider

    private fun isFreshCached(loc: Location): Boolean {
        if (isMockLocation(loc)) return false
        val ageMs = (SystemClock.elapsedRealtimeNanos() - loc.elapsedRealtimeNanos) / 1_000_000L
        if (ageMs < 0 || ageMs > MAX_CACHED_FIX_AGE_MS) return false
        return loc.hasAccuracy() && loc.accuracy <= AwayGeofenceRules.MAX_ACCEPTABLE_ACCURACY_M
    }

    @Suppress("MissingPermission")
    private fun freshestCachedFix(lm: LocationManager): Location? =
        lm.getProviders(true)
            .mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }
            .filter { isFreshCached(it) }
            .maxByOrNull { it.elapsedRealtimeNanos }

    @Suppress("MissingPermission")
    private fun requestCurrent(context: Context, lm: LocationManager) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || inFlight) return
        val provider = listOf("fused", LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            .firstOrNull { runCatching { lm.isProviderEnabled(it) }.getOrDefault(false) }
        if (provider == null) {
            applySample(context, trustedCal(), distanceMeters = null, accuracyMeters = null, isMock = false)
            return
        }
        inFlight = true
        val cancel = CancellationSignal()
        Handler(Looper.getMainLooper()).postDelayed({ cancel.cancel(); inFlight = false }, 25_000L)
        lm.getCurrentLocation(provider, cancel, androidx.core.content.ContextCompat.getMainExecutor(context)) { loc ->
            inFlight = false
            if (loc != null) {
                applyFix(context, loc)
            } else {
                // Keep previous state until MAX_AWAY_FIX_AGE_MS expires; re-evaluate schedule in case it expired.
                WorkModeManager.evaluateSchedule(context)
            }
        }
    }

    private fun applyFix(context: Context, loc: Location) {
        val cal = trustedCal()
        val out = FloatArray(1)
        Location.distanceBetween(HOME_LAT, HOME_LON, loc.latitude, loc.longitude, out)
        val accuracy = if (loc.hasAccuracy()) loc.accuracy else null
        applySample(
            context = context,
            cal = cal,
            distanceMeters = out[0],
            accuracyMeters = accuracy,
            isMock = isMockLocation(loc)
        )
    }

    private fun applySample(
        context: Context,
        cal: Calendar,
        distanceMeters: Float?,
        accuracyMeters: Float?,
        isMock: Boolean
    ) {
        val prev = loadState()
        val next = AwayGeofenceRules.onLocationSample(
            prev = prev,
            todayKey = dayKey(cal),
            nowMs = cal.timeInMillis,
            distanceFromHomeMeters = distanceMeters,
            accuracyMeters = accuracyMeters,
            isMock = isMock
        )
        saveState(next)
        WorkModeManager.evaluateSchedule(context)
    }
}
