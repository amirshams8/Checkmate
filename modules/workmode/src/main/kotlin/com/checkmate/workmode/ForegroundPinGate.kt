package com.checkmate.workmode

import android.app.ActivityManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * ForegroundPinGate — an always-on, accessibility-independent "app lock" for the screens
 * that can force-stop or disable Checkmate.
 *
 * Why: UninstallGuard (via AppAutomationService) only works while the accessibility service
 * is alive, and a Force stop drops that service for good. BootGapGuard covered only the
 * first ~2 minutes after boot and had no PIN. This gate polls the foreground package via
 * UsageStats (same signal BootGapGuard uses) from process start onward and, when a gated
 * screen comes up without an active guardian unlock, puts PinGateActivity on top of it.
 *
 * Gated:
 *  - [ALWAYS_GATED] (the OnePlus/ColorOS battery screen that hosts Force stop, plus the
 *    Phone Manager / Phone Booster app, whose "Boost now" kills Checkmate): always.
 *  - everything in [UninstallGuard.WATCHED_PACKAGES] (Settings and OEM forks): only while
 *    the accessibility watchdog is NOT live, since the precise text-based guard handles
 *    Settings otherwise and a blanket Settings lock would be needlessly harsh.
 *
 *  - [UNINSTALL_SURFACES] (system package-installer / uninstall-confirmation dialog, which is
 *    where launcher long-press "Uninstall" and Settings "Uninstall" both end up): only while
 *    the accessibility watchdog is NOT live.
 *  - Work Mode blocked apps (and the post-skip escalation watchlist): only while the
 *    accessibility watchdog is NOT live. AppAutomationService normally bounces these with
 *    GLOBAL_ACTION_HOME; when that service is unbound/stopped the same blocklist used to be
 *    wide open. This is the accessibility-free "app lock" for that case.
 *
 * Correct guardian PIN -> UninstallGuard's normal 2-minute unlock window, gate stands down.
 * If no PIN has ever been generated there is nothing to type, so the battery screen is
 * bounced Home and Settings is left alone (no self-lockout).
 *
 * Limits: needs Usage Access (already required by BootGapGuard) and, for the background
 * activity start, "Display over other apps". If the activity start fails or the gated
 * screen is still in front on the next poll, it falls back to a Home bounce.
 */
object ForegroundPinGate {

    private const val TAG = "ForegroundPinGate"
    private const val GATE_ACTIVITY = "com.checkmate.ui.gate.PinGateActivity"

    private const val POLL_MS = 150L
    private const val REFIRE_MS = 700L
    private const val ESCALATE_WITHIN_MS = 3_000L
    private const val LOOKBACK_MS = 60_000L
    private const val REPAIR_EVERY_MS = 30_000L
    private const val NO_ACCESS_RETRY_MS = 10_000L
    /**
     * How long a blocked app may remain ACTIVITY_RESUMED while Accessibility IS live
     * before we conclude Accessibility cannot see/dismiss it (e.g. a maximized ColorOS
     * Flexible Window with mWindowingMode=100, which ColorOS hides from Accessibility
     * windows). Once exceeded, we raise an opaque full-screen overlay and request a
     * force-stop via the local Termux killer daemon.
     */
    private const val A11Y_BLIND_PERSIST_MS = 650L
    private const val LOCAL_KILLER_HOST = "127.0.0.1"
    private const val LOCAL_KILLER_PORT = 18923
    private const val KILL_DEBOUNCE_MS = 1_000L
    private const val RECENTS_PAUSE_MS = 1_800L

    /**
     * Hook wired by AppAutomationService to open Recents (GLOBAL_ACTION_RECENTS) when
     * the student taps the full-screen opaque cover to swipe away a stuck maximized
     * ColorOS Flexible Window (especially when Wireless Debugging / ADB is off).
     */
    @Volatile var onOpenRecents: (() -> Boolean)? = null
    /**
     * Wired by AppAutomationService while Accessibility is connected so the opaque cover
     * for accessibility-blind mWindowingMode=100 windows is drawn as TYPE_ACCESSIBILITY_OVERLAY
     * (needs no SYSTEM_ALERT_WINDOW permission and renders above ColorOS Flexible Windows).
     */
    @Volatile var onBlindCoverChanged: ((Boolean) -> Unit)? = null

    fun pauseBlindCoverForRecents() {
        overlayPausedUntilMs = SystemClock.elapsedRealtime() + RECENTS_PAUSE_MS
        releaseAudioFocus()
    }
    @Volatile private var overlayPausedUntilMs = 0L

    private val lastKillRequestAt = ConcurrentHashMap<String, Long>()
    private val recentlyForceKilled = ConcurrentHashMap<String, Long>()

    /** Gated regardless of accessibility state. */
    val ALWAYS_GATED = setOf("com.oplus.battery") + UninstallGuard.ALWAYS_GUARDED_PACKAGES

    /** Hosts of the uninstall-confirmation dialog. Gated only while accessibility is down. */
    val UNINSTALL_SURFACES = setOf(
        "com.google.android.packageinstaller",
        "com.android.packageinstaller",
        "com.oplus.appdetail",
        "com.coloros.packageinstaller"
    )

    const val REASON_GUARD = "guard"
    const val REASON_BLOCKED_APP = "blocked_app"

    private const val ESSENTIAL_CACHE_MS = 30_000L
    @Volatile private var essentialCache: Set<String> = emptySet()
    @Volatile private var essentialCacheAt = 0L

    private val running = AtomicBoolean(false)

    // ── Floating-window cover (accessibility-off only) ──────────────────────
    // FIX (floating window renders above PinGateActivity): on affected OEMs a
    // Work Mode blocked app opened as a floating/freeform window is drawn in a
    // Z-layer above a normal activity, so PinGateActivity used to open underneath
    // it — technically "on top" per the activity stack, invisible and unusable in
    // practice. A TYPE_APPLICATION_OVERLAY sits above normal app windows
    // (including floating ones), same approach BootGapGuard already uses for the
    // boot-gap case. Only raised for the blockedApp (floating-window) path, not
    // for ALWAYS_GATED/UNINSTALL_SURFACES, which aren't floating-window windows.
    private const val OVERLAY_BLOCK_MS = 1_500L
    @Volatile private var uiHandler: Handler? = null
    private var overlayView: View? = null
    private var overlayWindowManager: WindowManager? = null
    private val removeOverlayRunnable = Runnable { removeOverlay() }

    private fun ensureUiHandler(): Handler {
        uiHandler?.let { return it }
        synchronized(this) {
            uiHandler?.let { return it }
            val t = HandlerThread("ForegroundPinGate-ui").apply { isDaemon = true; start() }
            return Handler(t.looper).also { uiHandler = it }
        }
    }

    private var overlayOpaque = false
    private var audioManagerRef: AudioManager? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var holdingAudioFocus = false
    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { /* no-op */ }

    @Suppress("DEPRECATION")
    private fun grabAudioFocus(app: Context) {
        if (holdingAudioFocus) return
        try {
            val am = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            audioManagerRef = am
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(attrs)
                    .setAcceptsDelayedFocusGain(false)
                    .setOnAudioFocusChangeListener(audioFocusListener)
                    .build()
                am.requestAudioFocus(req)
                audioFocusRequest = req
            } else {
                am.requestAudioFocus(
                    audioFocusListener,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN
                )
            }
            holdingAudioFocus = true
        } catch (e: Exception) {
            Log.w(TAG, "audio focus grab failed", e)
        }
    }

    @Suppress("DEPRECATION")
    private fun releaseAudioFocus() {
        if (!holdingAudioFocus) return
        holdingAudioFocus = false
        val am = audioManagerRef
        val req = audioFocusRequest
        audioFocusRequest = null
        try {
            if (am != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && req != null) {
                    am.abandonAudioFocusRequest(req)
                } else {
                    am.abandonAudioFocus(audioFocusListener)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "audio focus release failed", e)
        }
    }

    private fun showOverlay(app: Context, opaque: Boolean = false) {
        try {
            if (opaque) {
                // Pause any video/audio playing underneath the maximized Flexible Window
                // even when Wireless Debugging / ADB force-stop is unavailable.
                grabAudioFocus(app)
                // Prefer AppAutomationService's TYPE_ACCESSIBILITY_OVERLAY whenever
                // Accessibility is live: needs no SYSTEM_ALERT_WINDOW permission and
                // renders reliably above ColorOS mWindowingMode=100 Flexible Windows.
                val a11yCover = onBlindCoverChanged
                if (a11yCover != null) {
                    a11yCover.invoke(true)
                    return
                }
            }
            if (!Settings.canDrawOverlays(app)) return
            val ui = ensureUiHandler()
            ui.post {
                try {
                    if (overlayView != null && overlayOpaque != opaque) {
                        removeOverlayOnUi()
                    }
                    if (overlayView == null) {
                        val wm = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                        val params = WindowManager.LayoutParams(
                            WindowManager.LayoutParams.MATCH_PARENT,
                            WindowManager.LayoutParams.MATCH_PARENT,
                            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                            if (opaque) PixelFormat.OPAQUE else PixelFormat.TRANSLUCENT
                        )
                        val view: View = if (opaque) {
                            TextView(app).apply {
                                text = "Blocked by Checkmate\n\nTap to open Recents and close"
                                setTextColor(Color.WHITE)
                                setBackgroundColor(0xFF111111.toInt())
                                gravity = Gravity.CENTER
                                textSize = 17f
                                setOnClickListener {
                                    // Brief pause so the student can swipe away a stuck maximized
                                    // ColorOS Flexible Window from Recents when ADB is off; if not
                                    // dismissed, the loop puts the cover right back up.
                                    overlayPausedUntilMs = SystemClock.elapsedRealtime() + RECENTS_PAUSE_MS
                                    removeOverlayOnUi()
                                    val opened = try { onOpenRecents?.invoke() == true } catch (_: Exception) { false }
                                    if (!opened) goHome(app)
                                }
                            }
                        } else {
                            View(app)
                        }
                        wm.addView(view, params)
                        overlayView = view
                        overlayWindowManager = wm
                        overlayOpaque = opaque
                    }
                    ui.removeCallbacks(removeOverlayRunnable)
                    ui.postDelayed(removeOverlayRunnable, OVERLAY_BLOCK_MS)
                } catch (e: Exception) {
                    Log.w(TAG, "pin-gate overlay failed", e)
                    UninstallGuard.logDebugTrail("PIN_GATE_OVERLAY_FAILED ${e.javaClass.simpleName}")
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "pin-gate overlay post failed", e)
        }
    }

    /**
     * Best-effort force-kill for a blocked package that survived Home (e.g. a ColorOS
     * Flexible Window / mWindowingMode=100). Calls killBackgroundProcesses() locally and
     * notifies the local Termux killer daemon (127.0.0.1:18923) so it can run
     * `adb shell am force-stop <pkg>` immediately. Safe and non-blocking.
     */
    fun requestForceKill(app: Context, pkg: String) {
        if (pkg.isBlank() || pkg == app.packageName) return
        val now = SystemClock.elapsedRealtime()
        val last = lastKillRequestAt[pkg] ?: 0L
        if (now - last < KILL_DEBOUNCE_MS) return
        lastKillRequestAt[pkg] = now

        Log.w(TAG, "FORCE_KILL_REQUEST pkg=$pkg")
        UninstallGuard.logDebugTrail("FORCE_KILL_REQUEST pkg=$pkg")
        try {
            val am = app.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            am?.killBackgroundProcesses(pkg)
        } catch (_: Exception) { }

        Thread({
            var conn: HttpURLConnection? = null
            try {
                val encoded = URLEncoder.encode(pkg, "UTF-8")
                conn = (URL("http", LOCAL_KILLER_HOST, LOCAL_KILLER_PORT, "/kill?pkg=$encoded").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 400
                    readTimeout = 600
                    doOutput = false
                }
                val code = conn.responseCode
                if (code in 200..299) {
                    recentlyForceKilled[pkg] = SystemClock.elapsedRealtime()
                    UninstallGuard.logDebugTrail("FORCE_KILL_OK pkg=$pkg")
                }
            } catch (_: Exception) {
                // Local Termux killer daemon not running; on-device overlay still blocks the app.
            } finally {
                try { conn?.disconnect() } catch (_: Exception) { }
            }
        }, "CheckmateForceKill").apply { isDaemon = true }.start()
    }

    private fun removeOverlay() {
        try { onBlindCoverChanged?.invoke(false) } catch (_: Exception) { }
        releaseAudioFocus()
        val ui = uiHandler
        if (ui != null && Looper.myLooper() != ui.looper) {
            ui.post { removeOverlayOnUi() }
        } else {
            removeOverlayOnUi()
        }
    }

    private fun removeOverlayOnUi() {
        uiHandler?.removeCallbacks(removeOverlayRunnable)
        releaseAudioFocus()
        val view = overlayView ?: return
        val wm = overlayWindowManager
        overlayView = null
        overlayWindowManager = null
        try {
            wm?.removeView(view)
        } catch (e: Exception) {
            Log.w(TAG, "pin-gate overlay failed to remove", e)
        }
    }

    /** Idempotent. Safe to call from Application.onCreate / BootReceiver / services. */
    fun start(context: Context) {
        if (!running.compareAndSet(false, true)) return
        val app = context.applicationContext
        Thread({ loop(app) }, "ForegroundPinGate").apply { isDaemon = true }.start()
    }

    private fun isGated(pkg: String): Boolean =
        pkg in ALWAYS_GATED ||
            (!BootGapGuard.isAccessibilityLive() &&
                (pkg in UninstallGuard.WATCHED_PACKAGES || pkg in UNINSTALL_SURFACES))

    private fun essential(app: Context): Set<String> {
        val now = SystemClock.elapsedRealtime()
        if (now - essentialCacheAt > ESSENTIAL_CACHE_MS || essentialCache.isEmpty()) {
            essentialCache = try { WorkModeManager.essentialPackages(app) } catch (_: Exception) { essentialCache }
            essentialCacheAt = now
        }
        return essentialCache
    }

    /** True if [pkg] is currently a blocked Work Mode app or post-skip watchlist app. */
    private fun isWorkModeBlocked(app: Context, pkg: String): Boolean {
        if (pkg in essential(app)) return false
        if (WorkModeManager.isEnforcing() && pkg in WorkModeManager.getBlockedApps()) return true
        return WorkModeManager.isInPostSkipLockdown() && pkg in WorkModeManager.getEscalationWatchlist()
    }

    /** True if [pkg] is blocked by either Work Mode/lockdown OR the daily ScreenTimeLock. */
    private fun isBlockedApp(app: Context, pkg: String): Boolean =
        isWorkModeBlocked(app, pkg) || ScreenTimeLock.shouldBlock(app, pkg)

    /** Accessibility-free app lock: a Work Mode blocked app (or post-skip watchlist app) is in
     *  front while the accessibility watchdog that would normally bounce it is not live. */
    private fun isBlockedAppGated(app: Context, pkg: String): Boolean {
        if (BootGapGuard.isAccessibilityLive()) return false
        return isBlockedApp(app, pkg)
    }

    private fun loop(app: Context) {
        val usm = app.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        var cursor = System.currentTimeMillis() - LOOKBACK_MS
        // LOOPHOLE FIX (floating windows): ONE "foreground package" is not enough. A blocked app
        // opened as a floating/freeform window emits no MOVE_TO_BACKGROUND, and the moment the
        // student touches the app underneath, that app's MOVE_TO_FOREGROUND overwrote the single
        // value, so the gate never saw the (still visible, still usable) blocked window again.
        // Track every currently-resumed activity (key = package/class -> package) instead.
        val resumed = LinkedHashMap<String, String>()
        // Track when each resumed package was first observed (elapsedRealtime) so we can detect
        // maximized ColorOS Flexible Windows (mWindowingMode=100) that stay ACTIVITY_RESUMED
        // even while Accessibility is live (ColorOS hides them from Accessibility windows).
        val resumedSince = LinkedHashMap<String, Long>()
        var lastFiredAt = 0L
        var lastRepairAt = 0L
        var fireStreak = 0
        UninstallGuard.logDebugTrail("PIN_GATE_START")
        try {
            while (true) {
                try {
                    val t = SystemClock.elapsedRealtime()
                    if (t - lastRepairAt >= REPAIR_EVERY_MS) {
                        lastRepairAt = t
                        AccessibilityRepair.ensureEnabled(app)
                    }
                    if (!BootGapGuard.hasUsageAccess(app)) {
                        Thread.sleep(NO_ACCESS_RETRY_MS)
                        continue
                    }
                    val now = System.currentTimeMillis()
                    advanceForeground(usm, cursor, now, resumed)
                    cursor = now - 1_000L

                    // If the local killer daemon just confirmed `am force-stop` on a package,
                    // drop its stale resumed entry (force-stop does not always emit PAUSED).
                    val killedIt = recentlyForceKilled.entries.iterator()
                    while (killedIt.hasNext()) {
                        val entry = killedIt.next()
                        if (t - entry.value <= 2_500L) {
                            resumed.entries.removeAll { it.value == entry.key }
                            resumedSince.remove(entry.key)
                        }
                        killedIt.remove()
                    }

                    val activePkgs = resumed.values.toSet()
                    for (p in activePkgs) {
                        if (p !in resumedSince) resumedSince[p] = t
                    }
                    resumedSince.keys.retainAll(activePkgs)

                    // Any resumed package that is gated, or a locked blocked app, triggers the
                    // gate (not just the most recent one) — see the `resumed` note above.
                    val a11yLive = BootGapGuard.isAccessibilityLive()
                    var pkg: String? = null
                    var blockedApp = false
                    var a11yBlindFlex = false
                    for (p in activePkgs) {
                        if (isGated(p)) { pkg = p; blockedApp = false; a11yBlindFlex = false; break }
                        if (pkg == null && !a11yLive && isBlockedApp(app, p)) {
                            pkg = p; blockedApp = true; a11yBlindFlex = false
                        } else if (pkg == null && a11yLive && isBlockedApp(app, p)) {
                            val persisted = t - (resumedSince[p] ?: t)
                            if (persisted >= A11Y_BLIND_PERSIST_MS) {
                                pkg = p; blockedApp = true; a11yBlindFlex = true
                            }
                        }
                    }
                    if (pkg != null && (isGated(pkg) || blockedApp) && !UninstallGuard.isUnlocked() && !UninstallGuard.hasRemoteOverride()) {
                        if (a11yBlindFlex) {
                            // Accessibility is live yet this blocked app stayed ACTIVITY_RESUMED
                            // past A11Y_BLIND_PERSIST_MS -> maximized ColorOS mWindowingMode=100
                            // Flexible Window hidden from Accessibility. Cover it with an opaque
                            // TYPE_APPLICATION_OVERLAY (plus audio-focus pause), request force-stop,
                            // and bounce Home — unless briefly paused for Recents dismissal.
                            if (t >= overlayPausedUntilMs) {
                                showOverlay(app, opaque = true)
                                requestForceKill(app, pkg)
                                if (t - lastFiredAt >= REFIRE_MS) {
                                    lastFiredAt = t
                                    if (isWorkModeBlocked(app, pkg)) DistractionGuard.recordAppAttempt(app, pkg)
                                    goHome(app)
                                }
                            }
                        } else if (t - lastFiredAt >= REFIRE_MS) {
                            fireStreak = if (t - lastFiredAt <= ESCALATE_WITHIN_MS) fireStreak + 1 else 1
                            lastFiredAt = t
                            if (blockedApp) {
                                if (isWorkModeBlocked(app, pkg)) DistractionGuard.recordAppAttempt(app, pkg)
                                requestForceKill(app, pkg)
                            }
                            fire(app, pkg, escalate = fireStreak >= 2, blockedApp = blockedApp)
                        }
                    } else {
                        fireStreak = 0
                        removeOverlay()
                    }
                    Thread.sleep(POLL_MS)
                } catch (ie: InterruptedException) {
                    throw ie
                } catch (e: Exception) {
                    Log.w(TAG, "gate loop error", e)
                    Thread.sleep(1_000L)
                }
            }
        } catch (_: InterruptedException) {
            // fall through
        } finally {
            running.set(false)
            uiHandler?.post { removeOverlay() }
            UninstallGuard.logDebugTrail("PIN_GATE_END")
        }
    }

    @Suppress("DEPRECATION")
    private fun advanceForeground(usm: UsageStatsManager, from: Long, to: Long, resumed: MutableMap<String, String>) {
        try {
            val events = usm.queryEvents(from, to)
            val e = UsageEvents.Event()
            while (events.hasNextEvent()) {
                events.getNextEvent(e)
                val pkg = e.packageName ?: continue
                val key = pkg + "/" + (e.className ?: "")
                when (e.eventType) {
                    UsageEvents.Event.MOVE_TO_FOREGROUND -> resumed[key] = pkg
                    // BACKGROUND (=ACTIVITY_PAUSED), plus ACTIVITY_STOPPED (23) / ACTIVITY_DESTROYED (24)
                    // where the OS emits them (API 29+; raw values keep this compiling at minSdk 26).
                    UsageEvents.Event.MOVE_TO_BACKGROUND, 23, 24 -> resumed.remove(key)
                    // SCREEN_NON_INTERACTIVE (16), DEVICE_SHUTDOWN (26), DEVICE_STARTUP (27): nothing
                    // is on screen any more / the process view is stale — never leave a stuck entry.
                    16, 26, 27 -> resumed.clear()
                }
            }
        } catch (se: SecurityException) {
            Log.w(TAG, "usage events unavailable", se)
        }
    }

    private fun fire(app: Context, pkg: String, escalate: Boolean, blockedApp: Boolean = false) {
        val hasPin = UninstallGuard.hasPinConfigured()
        UninstallGuard.logDebugTrail("PIN_GATE_FIRED pkg=$pkg hasPin=$hasPin escalate=$escalate blockedApp=$blockedApp")

        // Cover the floating window itself before anything else: a floating/freeform
        // window can render above PinGateActivity on affected OEMs, so starting the gate
        // activity alone isn't enough. Re-raised (and its auto-remove timer extended) on
        // every refire while still gated; removeOverlay() runs once the loop sees pkg no
        // longer gated.
        if (blockedApp) showOverlay(app)

        if (!hasPin) {
            // Nothing to type: bounce the battery screen and blocked apps, leave blanket-gated
            // Settings / installer alone (no self-lockout).
            if (pkg in ALWAYS_GATED || blockedApp) goHome(app)
            return
        }
        try {
            app.startActivity(
                Intent()
                    .setClassName(app.packageName, GATE_ACTIVITY)
                    .addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_NO_ANIMATION or
                            Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                    )
                    .putExtra("gated_pkg", pkg)
                    .putExtra("reason", if (blockedApp) REASON_BLOCKED_APP else REASON_GUARD)
            )
        } catch (e: Exception) {
            Log.w(TAG, "gate activity start failed", e)
            UninstallGuard.logDebugTrail("PIN_GATE_START_FAILED ${e.javaClass.simpleName}")
            goHome(app)
        }
        // The gated screen was still in front shortly after the last attempt, i.e. the gate
        // activity never made it on screen: don't leave the screen exposed.
        if (escalate) goHome(app)

        if (!blockedApp && UninstallGuard.shouldAlert()) {
            UninstallGuard.listener?.onGuardedScreenBlocked(app, "pin_gate_opened")
        }
    }

    private fun goHome(app: Context) {
        try {
            app.startActivity(
                Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_HOME)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            Log.w(TAG, "home bounce failed", e)
        }
    }
}
