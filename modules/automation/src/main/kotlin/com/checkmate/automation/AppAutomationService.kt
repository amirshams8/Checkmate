package com.checkmate.automation

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Intent
import android.database.ContentObserver
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import com.checkmate.workmode.BootGapGuard
import com.checkmate.workmode.DistractionGuard
import com.checkmate.workmode.DomainPolicy
import com.checkmate.workmode.ForegroundPinGate
import com.checkmate.workmode.FreeWindowLocation
import com.checkmate.workmode.GatewayDistractionEnforcer
import com.checkmate.workmode.GatewayEnforcementPolicy
import com.checkmate.workmode.JarvisLease
import com.checkmate.workmode.KillGapGuard
import com.checkmate.workmode.LockdownSweepRequest
import com.checkmate.workmode.NightCurfew
import com.checkmate.workmode.ScreenTimeLock
import com.checkmate.workmode.ScrollGuard
import com.checkmate.workmode.SweepPolicy
import com.checkmate.workmode.TrustedTime
import com.checkmate.workmode.UninstallGuard
import com.checkmate.workmode.WorkModeManager
import java.util.ArrayDeque

class AppAutomationService : AccessibilityService() {

    private val TAG      = "WA_SEND"
    private val GUARD_TAG = "UninstallGuard"
    private val WHATSAPP = "com.whatsapp"

    // How long to freeze touch the instant a *new* watched-package screen
    // appears, before checkGuardedScreen() has even read+classified it. This
    // has to cover the rootInActiveWindow() binder call + collectAllText()'s
    // node walk, which is the real source of the exploitable gap — a fast or
    // auto-tap can beat detection itself, not just the Home transition.
    private val PRE_CHECK_BLOCK_MS = 350L
    // How long to hold the block once a screen IS confirmed guarded, giving
    // GLOBAL_ACTION_HOME time to actually take effect.
    private val POST_DETECT_BLOCK_MS = 700L
    private val SELF_PKG get() = packageName // "com.checkmate"

    // ── Browser packages whose URL bar we scan for blocked domains ────────────
    // All major browsers expose their address bar as an accessible text node.
    private val BROWSER_PACKAGES = setOf(
        "com.android.chrome",           // Chrome (system on most devices)
        "com.chrome.beta",
        "com.chrome.dev",
        "com.chrome.canary",
        "org.mozilla.firefox",
        "org.mozilla.firefox_beta",
        "org.mozilla.focus",
        "com.microsoft.emmx",           // Edge
        "com.brave.browser",
        "com.opera.browser",
        "com.opera.mini.native",
        "com.sec.android.app.sbrowser", // Samsung Internet
        "com.UCMobile.intl",            // UC Browser
        "com.duckduckgo.mobile.android",
        "mark.via.gp",                  // Via Browser
        "com.kiwibrowser.browser"
    )

    // Address bar view IDs per browser package.
    // Tried in order; first non-null text match wins.
    private val URL_BAR_IDS = mapOf(
        "com.android.chrome"            to listOf("com.android.chrome:id/url_bar"),
        "com.chrome.beta"               to listOf("com.chrome.beta:id/url_bar"),
        "com.chrome.dev"                to listOf("com.chrome.dev:id/url_bar"),
        "com.chrome.canary"             to listOf("com.chrome.canary:id/url_bar"),
        "org.mozilla.firefox"           to listOf("org.mozilla.firefox:id/mozac_browser_toolbar_url_view",
                                                   "org.mozilla.firefox:id/url_bar_title"),
        "org.mozilla.firefox_beta"      to listOf("org.mozilla.firefox_beta:id/mozac_browser_toolbar_url_view"),
        "org.mozilla.focus"             to listOf("org.mozilla.focus:id/display_url"),
        "com.microsoft.emmx"            to listOf("com.microsoft.emmx:id/url_bar"),
        "com.brave.browser"             to listOf("com.brave.browser:id/url_bar"),
        "com.opera.browser"             to listOf("com.opera.browser:id/url_field"),
        "com.sec.android.app.sbrowser" to listOf("com.sec.android.app.sbrowser:id/location_bar_edit_text"),
        "com.duckduckgo.mobile.android" to listOf("com.duckduckgo.mobile.android:id/omnibarTextInput")
    )
    // Generic fallback content-descriptions used across unknown browsers
    private val URL_BAR_DESCRIPTIONS = listOf("Address bar", "Search or type URL", "URL", "address")

    // Track last seen URL per browser package to avoid firing on every tiny content change
    private val lastSeenUrl = mutableMapOf<String, String>()

    // WhatsApp automation state
    private var typingAttempted = false
    private var lastWindowClass = ""

    // Throttle for reconciling WorkModeManager against the hardcoded daily
    // schedule (WorkModeSchedule) — cheap timestamp check, real work only
    // happens at most once per 30s even though accessibility events can
    // fire dozens of times a second.
    private var lastScheduleCheckAt = 0L
    private var lastScreenTimeCheckAt = 0L

    // Last foreground package, used only to detect when a ScrollGuard-watched
    // app leaves the foreground so its scroll session resets cleanly.
    private var lastForegroundPkg = ""

    // ── Guarded-screen touch blocker ────────────────────────────────────────
    // checkGuardedScreen() only fires on an accessibility event (window
    // state/content changed), and performGlobalAction(GLOBAL_ACTION_HOME)
    // itself takes a beat to actually navigate away. In that gap the guarded
    // screen (e.g. the accessibility service's own "Installed apps" toggle,
    // or the uninstall confirmation) is still fully tappable — fast/repeated
    // tapping ("brute forcing") can hit the real Disable/Uninstall button
    // before Home takes effect. TYPE_ACCESSIBILITY_OVERLAY lets an
    // AccessibilityService add a system-level window without the
    // SYSTEM_ALERT_WINDOW permission; a full-screen, transparent, non-focusable
    // instance of it still swallows every touch that lands on it, which is
    // exactly what's needed to close that window without changing anything
    // about how the guard screen is detected.
    private val windowManager by lazy { getSystemService(WINDOW_SERVICE) as WindowManager }
    private var touchBlockerView: View? = null
    private val touchBlockerHandler = Handler(Looper.getMainLooper())
    private val removeTouchBlockerRunnable = Runnable { removeTouchBlocker() }

    // Absolute timestamp (epoch ms) the current block is scheduled to release at.
    // FIX: blockTouchesBriefly() used to unconditionally cancel+reschedule the
    // removal for whatever duration it was called with — including PRE_CHECK_BLOCK_MS
    // (350ms), which fires on *every* qualifying accessibility event. When
    // GLOBAL_ACTION_HOME was triggered from checkGuardedScreen() (after arming a
    // longer POST_DETECT_BLOCK_MS block, or the 5-minute HARD_LOCK), the guarded
    // Settings window would keep emitting trailing CONTENT_CHANGED events while it
    // tore down, each re-entering onAccessibilityEvent and re-calling
    // blockTouchesBriefly(PRE_CHECK_BLOCK_MS) — silently cutting the longer block
    // (even the 5-minute hard lock) down to 350ms. touchBlockUntil tracks the
    // furthest-out release time requested so far; a later call can only extend it,
    // never shorten it.
    private var touchBlockUntil = 0L

    /**
     * Adds a full-screen, invisible, touch-swallowing overlay so nothing under it
     * can be tapped, then auto-removes itself after [durationMs]. Safe to call
     * repeatedly while a guarded screen keeps re-triggering the watchdog — it just
     * extends the existing overlay's lifetime instead of stacking a second window,
     * and (see [touchBlockUntil]) a shorter subsequent call can never cut short a
     * longer block already in flight.
     */
    private fun blockTouchesBriefly(durationMs: Long = 700L) {
        val requestedUntil = System.currentTimeMillis() + durationMs
        if (requestedUntil <= touchBlockUntil) {
            // A longer block (POST_DETECT_BLOCK_MS or the hard lock) is already
            // scheduled to release later than this request would — ignore, don't
            // shorten it.
            return
        }
        touchBlockUntil = requestedUntil

        touchBlockerHandler.removeCallbacks(removeTouchBlockerRunnable)
        if (touchBlockerView == null) {
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT
            )
            val view = View(this)
            try {
                windowManager.addView(view, params)
                touchBlockerView = view
            } catch (e: Exception) {
                Log.w(GUARD_TAG, "touch blocker overlay failed to add", e)
                touchBlockUntil = 0L
                return
            }
        }
        touchBlockerHandler.postDelayed(removeTouchBlockerRunnable, durationMs)
    }

    private fun removeTouchBlocker() {
        touchBlockerHandler.removeCallbacks(removeTouchBlockerRunnable)
        touchBlockUntil = 0L
        val view = touchBlockerView ?: return
        touchBlockerView = null
        try {
            windowManager.removeView(view)
        } catch (e: Exception) {
            Log.w(GUARD_TAG, "touch blocker overlay failed to remove", e)
        }
    }

    // FIX (race that survived the WATCHED_PACKAGES/isLikelySystemSurface widening —
    // v2, corrected): checkGuardedScreen() used to call removeTouchBlocker()
    // unconditionally on its "not guarded" / "no root" early-exit paths. That's safe
    // in isolation, but once isWatchedForUninstall started matching broad
    // system-surface prefixes (com.android.systemui, com.samsung., com.miui.,
    // etc.), a *later, unrelated* event — a status-bar update, swiping down the
    // notification drawer, a transient system dialog — could run
    // checkGuardedScreen(), decide it isn't guarded, and tear down an overlay a
    // *different, still-valid* classification had armed moments earlier for the
    // real guarded screen.
    //
    // A first attempt at this fix snapshotted touchBlockUntil right after arming
    // this event's own pre-check block and only released if nothing had moved
    // *past* that snapshot since. That's broken: if the confirmed-guarded block
    // (POST_DETECT_BLOCK_MS or the hard lock) was already armed *before* this
    // event's pre-check ran, the pre-check doesn't extend it (it's already
    // further out), so the snapshot ends up numerically equal to touchBlockUntil
    // — indistinguishable from "this is my own block" — and the notification-
    // drawer swipe (or any other unrelated systemui event landing inside that
    // window) would cancel the confirmed block anyway.
    //
    // Correct fix: track *confirmation*, not just the timestamp. guardConfirmedUntil
    // is set only when checkGuardedScreen() itself classifies a screen as guarded
    // (right before arming POST_DETECT_BLOCK_MS or the hard lock). The "not
    // guarded" early-exit paths may only release the touch blocker while no
    // confirmed-guarded block's window is currently running — regardless of which
    // event happened to arm it or what the numbers coincidentally line up to.
    private var guardConfirmedUntil = 0L

    // PHONE BOOSTER LOOPHOLE FIX: debounce for the name-agnostic always-guarded surfaces
    // (UninstallGuard.ALWAYS_GUARDED_PACKAGES). Phone Manager keeps emitting content-change
    // events while it animates away after the Home bounce; without this each one would count
    // as a fresh attempt and walk the consecutive-attempt counter into a false hard lock.
    private val ALWAYS_GUARDED_DEBOUNCE_MS = 1500L
    private var lastAlwaysGuardedAt = 0L

    private fun releaseIfNotConfirmedGuarded() {
        // Night curfew freeze is also off-limits to the "not guarded" early exits (curfewFrozen is
        // cleared before this is called from enforceNightCurfew's own release path).
        if (System.currentTimeMillis() >= guardConfirmedUntil && !curfewFrozen) {
            removeTouchBlocker()
        }
    }

    // ── Blocked-app bounce + floating-window cover ──────────────────────────────
    // LOOPHOLE (OnePlus/ColorOS floating windows): a blocked app opened — or pulled
    // back up — as a floating window survived the single GLOBAL_ACTION_HOME this
    // service used to send (Home does not close a floating window), and from then
    // on it only emitted CONTENT_CHANGED, which the blocked-app check ignored. With
    // a bit of effort the app was fully usable. Three layers now close it:
    //   1. bounceBlockedApp(): Home twice, a beat apart (the first press can just
    //      minimize/shrink the floating window; the second sends it away).
    //   2. sweepBlockedWindows(): walks every visible accessibility window, not just
    //      the active one, and finds blocked packages wherever they are drawn.
    //   3. A touch-swallowing cover (TYPE_ACCESSIBILITY_OVERLAY) fitted exactly to the
    //      surviving window's bounds, so it cannot be used even if the OEM refuses to
    //      close it. It follows the window while it is moved/resized and is removed
    //      the moment the window is gone.
    private val BOUNCE_DEBOUNCE_MS = 900L
    private val SWEEP_REPEAT_BOUNCE_MS = 3000L
    private val DOUBLE_HOME_DELAY_MS = 350L
    private val WINDOW_SWEEP_MIN_MS = 250L
    private val WINDOW_SWEEP_RECHECK_MS = 700L

    private val lastBounceAt = mutableMapOf<String, Long>()
    private var lastWindowSweepAt = 0L
    // uptime of the first sweep in the current run that saw a blocked window; 0 = none.
    // Lets a window that reports full-screen bounds but survives the bounce (ColorOS Flexible
    // Window, mWindowingMode=100) be told apart from a normal full-screen app. See SweepPolicy.
    private var offenderPkg: String? = null
    private var offenderSeenSince = 0L
    private var offenderLastSeenAt = 0L
    private var floatCoverView: TextView? = null
    private var floatCoverPkg: String? = null
    private val floatCoverRect = Rect()
    private var coverPausedUntilMs = 0L
    private val sweepAgainRunnable = Runnable { sweepBlockedWindows(force = true) }
    private val declaredActivityCache = mutableMapOf<String, Boolean>()
    private var googleSearchBlockedInForeground = false

    private fun isDeclaredActivity(pkg: String, className: String): Boolean {
        val key = "$pkg/$className"
        declaredActivityCache[key]?.let { return it }
        val declared = try {
            @Suppress("DEPRECATION")
            packageManager.getActivityInfo(ComponentName(pkg, className), 0)
            true
        } catch (_: Exception) {
            false
        }
        declaredActivityCache[key] = declared
        return declared
    }

    /**
     * Sends the user Home twice for a blocked package and records the attempt.
     * Debounced per package so event bursts from one foregrounding count once.
     */
    private fun bounceBlockedApp(pkg: String, minGapMs: Long) {
        val now = SystemClock.uptimeMillis()
        val last = lastBounceAt[pkg] ?: 0L
        if (now - last < minGapMs) return
        lastBounceAt[pkg] = now

        performGlobalAction(GLOBAL_ACTION_HOME)
        touchBlockerHandler.postDelayed({ performGlobalAction(GLOBAL_ACTION_HOME) }, DOUBLE_HOME_DELAY_MS)
        // Record attempt — alert guardian on 3rd
        DistractionGuard.recordAppAttempt(this, pkg)
    }

    /** Double-Home for an app blocked by the daily screen-time lock. Debounced, no attempt record. */
    private fun bounceScreenTimeApp(pkg: String) {
        val now = SystemClock.uptimeMillis()
        val key = "screentime:$pkg"
        if (now - (lastBounceAt[key] ?: 0L) < BOUNCE_DEBOUNCE_MS) return
        lastBounceAt[key] = now
        performGlobalAction(GLOBAL_ACTION_HOME)
        touchBlockerHandler.postDelayed({ performGlobalAction(GLOBAL_ACTION_HOME) }, DOUBLE_HOME_DELAY_MS)
    }

    /**
     * Looks at every visible window (not only the active one) for a blocked
     * package. If found: bounce it, and cover it if it is not a plain full-screen
     * window. Reschedules itself while a cover is up so a window that closes
     * without an event can never leave a stuck cover behind.
     */
    private fun sweepBlockedWindows(force: Boolean = false) {
        try {
            val nowMs = SystemClock.uptimeMillis()
            if (!force && nowMs - lastWindowSweepAt < WINDOW_SWEEP_MIN_MS) return
            lastWindowSweepAt = nowMs
            touchBlockerHandler.removeCallbacks(sweepAgainRunnable)

            // Targets = blocked list while enforcing, plus the escalation watchlist while a
            // post-skip lockdown is active (SweepPolicy) — a lockdown outside the scheduled
            // window used to leave floating copies of watchlist apps unswept.
            val blocked = SweepPolicy.sweepTargets(
                enforcing = WorkModeManager.isEnforcing(),
                inLockdown = WorkModeManager.isInPostSkipLockdown(),
                blocked = WorkModeManager.getBlockedApps(),
                watchlist = WorkModeManager.getEscalationWatchlist()
            )
            val screenTimeEnabled = ScreenTimeLock.isEnabled()
            if (blocked.isEmpty() && !screenTimeEnabled) {
                offenderPkg = null
                offenderSeenSince = 0L
                offenderLastSeenAt = 0L
                removeFloatCover()
                return
            }
            val essential = WorkModeManager.essentialPackages(applicationContext)

            fun isSweepOffender(p: String): Boolean {
                if (p == WorkModeManager.GOOGLE_PKG && googleSearchBlockedInForeground &&
                    (WorkModeManager.isEnforcing() || WorkModeManager.isInPostSkipLockdown())) {
                    return true
                }
                if (p in blocked && p !in essential) return true
                return screenTimeEnabled && ScreenTimeLock.shouldBlock(applicationContext, p)
            }

            var offender: String? = null
            val union = Rect()
            val tmp = Rect()
            for (w in windows) {
                val root = w.root ?: continue
                val p = root.packageName?.toString()
                @Suppress("DEPRECATION")
                root.recycle()
                if (p == null || !isSweepOffender(p)) continue
                w.getBoundsInScreen(tmp)
                if (tmp.isEmpty) continue
                if (offender == null) union.set(tmp) else union.union(tmp)
                offender = p
            }

            if (offender == null) {
                val activeRoot = rootInActiveWindow
                if (activeRoot != null) {
                    val p = activeRoot.packageName?.toString()
                    if (p != null && isSweepOffender(p)) {
                        activeRoot.getBoundsInScreen(tmp)
                        if (!tmp.isEmpty) {
                            union.set(tmp)
                            offender = p
                        }
                    }
                    @Suppress("DEPRECATION")
                    activeRoot.recycle()
                }
            }

            if (offender == null) {
                // Transient-miss grace: ColorOS can drop w.root for a single frame during the
                // Home bounce animation. Don't reset offenderSeenSince or drop an active cover
                // until the window has been absent past TRANSIENT_MISS_GRACE_MS (unless paused
                // for Recents dismissal).
                val coverPaused = nowMs < coverPausedUntilMs
                if (!coverPaused && offenderSeenSince != 0L &&
                    nowMs - offenderLastSeenAt < SweepPolicy.TRANSIENT_MISS_GRACE_MS
                ) {
                    touchBlockerHandler.postDelayed(sweepAgainRunnable, WINDOW_SWEEP_RECHECK_MS)
                    return
                }
                offenderPkg = null
                offenderSeenSince = 0L
                offenderLastSeenAt = 0L
                removeFloatCover()
                return
            }

            if (offenderPkg != offender || offenderSeenSince == 0L) {
                offenderPkg = offender
                offenderSeenSince = nowMs
            }
            offenderLastSeenAt = nowMs

            val coverPaused = nowMs < coverPausedUntilMs
            if (!coverPaused) {
                if (offender in blocked) {
                    bounceBlockedApp(offender, SWEEP_REPEAT_BOUNCE_MS)
                } else {
                    bounceScreenTimeApp(offender)
                }
            }

            val dm = resources.displayMetrics
            val screenArea = dm.widthPixels.toLong() * dm.heightPixels.toLong()
            val isNearFullScreen = union.width().toLong() * union.height().toLong() >= screenArea * 9 / 10
            val alreadyCoveredSamePkg = floatCoverView != null && floatCoverPkg == offender
            if (!coverPaused && SweepPolicy.shouldCover(isNearFullScreen, nowMs - offenderSeenSince, alreadyCoveredSamePkg)) {
                // Not full-screen, already covered before resizing, or full-screen bounds that
                // Home failed to remove (ColorOS Flexible Window, mWindowingMode=100): cover it
                // and request a force-kill via the local killer daemon.
                showFloatCover(union, offender, isNearFullScreen)
                ForegroundPinGate.requestForceKill(applicationContext, offender)
            } else {
                // A normal full-screen app (or paused for Recents): don't flash a cover yet.
                removeFloatCoverViewOnly()
            }
            // Keep watching until the offending window is really gone.
            touchBlockerHandler.postDelayed(sweepAgainRunnable, WINDOW_SWEEP_RECHECK_MS)
        } catch (e: Exception) {
            Log.w(GUARD_TAG, "sweepBlockedWindows failed", e)
        }
    }

    private fun showFloatCover(r: Rect, pkg: String, isNearFullScreen: Boolean) {
        val lp = WindowManager.LayoutParams(
            r.width(),
            r.height(),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.OPAQUE
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = r.left
        lp.y = r.top

        val coverLabel = if (isNearFullScreen) {
            "Blocked by Checkmate\n\nTap to open Recents and close"
        } else {
            "Blocked by Checkmate"
        }

        val existing = floatCoverView
        if (existing == null) {
            val tv = TextView(this).apply {
                text = coverLabel
                setTextColor(Color.WHITE)
                setBackgroundColor(0xFF111111.toInt())
                gravity = Gravity.CENTER
                textSize = 16f
                setOnClickListener {
                    // Brief pause so the student can swipe away a stuck maximized
                    // ColorOS Flexible Window from Recents; if not dismissed, the
                    // sweep puts the cover right back up.
                    coverPausedUntilMs = SystemClock.uptimeMillis() + 1_800L
                    removeFloatCoverViewOnly()
                    performGlobalAction(GLOBAL_ACTION_RECENTS)
                    touchBlockerHandler.removeCallbacks(sweepAgainRunnable)
                    touchBlockerHandler.postDelayed(sweepAgainRunnable, 1_900L)
                }
            }
            try {
                windowManager.addView(tv, lp)
                floatCoverView = tv
                floatCoverPkg = pkg
                floatCoverRect.set(r)
            } catch (e: Exception) {
                Log.w(GUARD_TAG, "float cover failed to add", e)
            }
        } else {
            floatCoverPkg = pkg
            if (existing.text?.toString() != coverLabel) {
                existing.text = coverLabel
            }
            if (r != floatCoverRect) {
                try {
                    windowManager.updateViewLayout(existing, lp)
                    floatCoverRect.set(r)
                } catch (e: Exception) {
                    Log.w(GUARD_TAG, "float cover failed to update", e)
                }
            }
        }
    }

    private fun removeFloatCoverViewOnly() {
        val view = floatCoverView ?: return
        floatCoverView = null
        floatCoverPkg = null
        floatCoverRect.setEmpty()
        try {
            windowManager.removeView(view)
        } catch (e: Exception) {
            Log.w(GUARD_TAG, "float cover failed to remove", e)
        }
    }

    private fun removeFloatCover() {
        touchBlockerHandler.removeCallbacks(sweepAgainRunnable)
        removeFloatCoverViewOnly()
    }

    // ── Full-screen TYPE_ACCESSIBILITY_OVERLAY for a11y-blind mWindowingMode=100 windows ───
    // Driven by ForegroundPinGate (via UsageStatsManager) when ColorOS hides a maximized
    // Flexible Window from Accessibility windows. Uses TYPE_ACCESSIBILITY_OVERLAY so it
    // needs zero SYSTEM_ALERT_WINDOW permission and renders above mWindowingMode=100 even
    // when Wireless Debugging / ADB is turned off.
    private var blindFlexCoverView: TextView? = null

    private fun setBlindFlexCover(show: Boolean) {
        if (show) {
            if (blindFlexCoverView != null) return
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.OPAQUE
            )
            val tv = TextView(this).apply {
                text = "Blocked by Checkmate\n\nTap to open Recents and close"
                setTextColor(Color.WHITE)
                setBackgroundColor(0xFF111111.toInt())
                gravity = Gravity.CENTER
                textSize = 17f
                setOnClickListener {
                    ForegroundPinGate.pauseBlindCoverForRecents()
                    setBlindFlexCover(false)
                    performGlobalAction(GLOBAL_ACTION_RECENTS)
                }
            }
            try {
                windowManager.addView(tv, lp)
                blindFlexCoverView = tv
            } catch (e: Exception) {
                Log.w(GUARD_TAG, "blind flex cover failed to add", e)
            }
        } else {
            val view = blindFlexCoverView ?: return
            blindFlexCoverView = null
            try {
                windowManager.removeView(view)
            } catch (e: Exception) {
                Log.w(GUARD_TAG, "blind flex cover failed to remove", e)
            }
        }
    }

    // ── Night curfew (OnePlus build): fixed 23:00-06:00 touch freeze ───────────────────────
    // Time-based on the trusted clock (NightCurfew), independent of any accessibility event so a
    // static screen can't outlast it: a self-rescheduling tick re-arms the existing touch-blocker
    // overlay in short slices. Short slices (not one 7-hour block) so a guardian remote override or
    // the 06:00 end releases the freeze within one tick. blockTouchesBriefly only ever extends, so
    // this can never shorten an uninstall-guard hard lock already in flight.
    private val CURFEW_TICK_MS = 10_000L
    private val CURFEW_ARM_MS = 25_000L
    private var curfewFrozen = false
    private val curfewTickRunnable = object : Runnable {
        override fun run() {
            enforceNightCurfew()
            touchBlockerHandler.postDelayed(this, CURFEW_TICK_MS)
        }
    }

    private val jarvisLeaseObserver = object : ContentObserver(touchBlockerHandler) {
        override fun onChange(selfChange: Boolean) {
            enforceNightCurfew()
            if (JarvisLease.isActive(applicationContext)) {
                removeFloatCover()
            }
        }
    }

    private fun enforceNightCurfew() {
        try {
            if (NightCurfew.shouldFreeze(applicationContext)) {
                if (!curfewFrozen) {
                    curfewFrozen = true
                    performGlobalAction(GLOBAL_ACTION_HOME) // don't leave an app up under the freeze
                }
                blockTouchesBriefly(CURFEW_ARM_MS)
            } else if (curfewFrozen) {
                curfewFrozen = false
                // Curfew ended, guardian override, or Jarvis automation lease: lift only OUR freeze,
                // never a confirmed uninstall-guard block.
                releaseIfNotConfirmedGuarded()
            }
        } catch (e: Exception) {
            Log.w(GUARD_TAG, "night curfew tick failed", e)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        Log.d(TAG, "=== AutomationService CONNECTED ===")
        runCatching {
            contentResolver.registerContentObserver(JarvisLease.settingUri, false, jarvisLeaseObserver)
        }
        touchBlockerHandler.removeCallbacks(curfewTickRunnable)
        touchBlockerHandler.post(curfewTickRunnable)
        // BUGFIX (post-restart Force Stop loophole): this is the moment the normal
        // UninstallGuard watchdog goes live after a reboot. Tells BootGapGuard (which
        // covers the window before this point via foreground-package polling) that its
        // job is done, and lets it flush the deferred guardian alert now that WhatsApp
        // automation can actually complete.
        BootGapGuard.onAccessibilityConnected(applicationContext)
        ForegroundPinGate.onOpenRecents = { performGlobalAction(GLOBAL_ACTION_RECENTS) }
        ForegroundPinGate.onBlindCoverChanged = { show -> touchBlockerHandler.post { setBlindFlexCover(show) } }
        // T8b: the watchdog is live again; start (or resume) its heartbeat.
        KillGapGuard.heartbeat(applicationContext)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return

        // A post-skip lockdown was just opened by the overdue path (OverdueEnforcementCoordinator)
        // and the student may already be inside a watchlist app that is not emitting window
        // changes. Run one forced sweep now; it bounces whatever watchlist app is in front and
        // is a no-op when nothing offending is on screen or the lockdown is already over.
        if (LockdownSweepRequest.consume(SystemClock.elapsedRealtime()) &&
            WorkModeManager.isInPostSkipLockdown()) {
            sweepBlockedWindows(force = true)
        }

        val jarvisLeaseActive = JarvisLease.isActive(applicationContext)

        // TYPE_WINDOWS_CHANGED carries no package name, so it has to be handled
        // before the packageName guard below. It fires when a window is added,
        // moved, resized or removed — which is exactly what a OnePlus/ColorOS
        // floating window does, and the only signal we get when a blocked app
        // that is already running is dragged back up into a floating window.
        if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            if (jarvisLeaseActive) {
                if (floatCoverView != null) removeFloatCover()
                return
            }
            if (SweepPolicy.sweepActive(WorkModeManager.isEnforcing(), WorkModeManager.isInPostSkipLockdown()) ||
                ScreenTimeLock.isEnabled() ||
                floatCoverView != null) sweepBlockedWindows()
            return
        }

        val pkg = event.packageName?.toString() ?: return

        // ── Learning-gateway distraction enforcement: confirm OUR uninstall dialog ──
        // GatewayDistractionEnforcer launched the system uninstall dialog for a distraction app
        // and is waiting on it. Android won't let a normal app remove another app silently, so
        // the confirm button is clicked here — but only while that request is fresh and only
        // when the dialog names exactly that app (a dialog the student opened for some other
        // app is never touched). Does not return: the guards below still see this event.
        if (pkg in ForegroundPinGate.UNINSTALL_SURFACES &&
            (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)) {
            confirmPendingGatewayUninstall(pkg)
        }

        // ── Hardcoded schedule reconciliation ──────────────────────────────────
        // Keeps Work Mode's forced 18:00-07:00 window (plus the extra daily 01:00-16:30 window) enforced even if the
        // student never starts a task, or if the process restarted mid-window
        // and lost its in-memory isActive flag.
        val now = System.currentTimeMillis()
        if (now - lastScheduleCheckAt > 30_000L) {
            lastScheduleCheckAt = now
            TrustedTime.refreshIfNeeded(applicationContext)
            FreeWindowLocation.refreshIfDue(applicationContext)
            WorkModeManager.evaluateSchedule(applicationContext)
            // T8b: liveness heartbeat for KillGapGuard (throttled inside).
            KillGapGuard.heartbeat(applicationContext)
        }

        // ── Daily screen-time lock ─────────────────────────────────────────────
        // Once today's total screen time reaches the limit (3 h), or one limited app reaches
        // its own cap (2 h), apps outside the allowlist in ScreenTimeLock are bounced. Independent of Work Mode; quiet bounce, no attempt
        // recording, so it never feeds the guardian-alert counter.
        // Also re-checked on throttled content-change events: a movie playing in one player
        // emits no window-state events, so the limits could otherwise never trip mid-playback.
        if (!jarvisLeaseActive) {
        val screenTimeCheck = event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
                now - lastScreenTimeCheckAt > 15_000L)
        if (screenTimeCheck) {
            if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) lastScreenTimeCheckAt = now
            if (ScreenTimeLock.shouldBlock(applicationContext, pkg)) {
                bounceScreenTimeApp(pkg)
                sweepBlockedWindows(force = true)
                return
            }
        }

        // ── Anti-scroll: always-on doomscroll interrupt for Reels/Shorts ───────
        // Deliberately independent of Work Mode / isEnforcing() — this applies
        // at all times, not just during study sessions, per product decision.
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && pkg != lastForegroundPkg) {
            if (lastForegroundPkg in ScrollGuard.WATCHED_PACKAGES) {
                ScrollGuard.onAppBackgrounded(lastForegroundPkg)
            }
            lastForegroundPkg = pkg
        }
        if (pkg in ScrollGuard.WATCHED_PACKAGES && event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED) {
            if (ScrollGuard.recordScroll(this, pkg)) {
                performGlobalAction(GLOBAL_ACTION_HOME)
            }
            return
        }

        // ── Mentor v2 (spec 3.4): post-skip escalation lockdown ────────────────
        // Independent of, and checked before, the normal Work Mode blocklist below:
        // during the timed window opened by WorkModeManager.startPostSkipLockdown()
        // (HomeViewModel.markSkip()), any app on the escalation watchlist is bounced
        // immediately on first foreground — no 3-attempt grace period like the normal
        // DistractionGuard flow. Still records the attempt (so the guardian alert and
        // BehaviorLedger correlation data stay consistent), just doesn't wait for a
        // 3rd try before acting.
        if (WorkModeManager.isInPostSkipLockdown() &&
            event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            pkg in WorkModeManager.getEscalationWatchlist() &&
            pkg !in WorkModeManager.essentialPackages(applicationContext)
        ) {
            // Double Home + attempt record (bounceBlockedApp), then sweep: a single Home
            // does not close a OnePlus/ColorOS floating window.
            bounceBlockedApp(pkg, BOUNCE_DEBOUNCE_MS)
            sweepBlockedWindows(force = true)
            return
        }

        // ── Google Search (non-Robin) activity block ─────────────────────────
        // Google Search and Gemini share com.google.android.googlequicksearchbox,
        // so the package stays in essentialPackages() and we filter at the Activity
        // level: Gemini ("robin") activities pass through, while Search/Discover/
        // Videos-tab activities are bounced whenever Work Mode or lockdown is active.
        // Only declared Activities update state so dialogs/popups inside Gemini are
        // never misclassified as Google Search.
        if (pkg == WorkModeManager.GOOGLE_PKG &&
            event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val cls = event.className?.toString().orEmpty()
            if (cls.isNotEmpty() && isDeclaredActivity(pkg, cls)) {
                googleSearchBlockedInForeground =
                    WorkModeManager.isBlockedGoogleSearchActivity(pkg, cls)
                if (googleSearchBlockedInForeground &&
                    (WorkModeManager.isEnforcing() || WorkModeManager.isInPostSkipLockdown())) {
                    bounceBlockedApp(pkg, BOUNCE_DEBOUNCE_MS)
                    sweepBlockedWindows(force = true)
                    return
                }
            }
        }

        // ── Work Mode: blocked app check ─────────────────────────────────────
        // isEnforcing() (not the raw isActive flag) so the hardcoded window
        // blocks apps even when no manual task session is running.
        if (WorkModeManager.isEnforcing() &&
            event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {

            val blockedApps = WorkModeManager.getBlockedApps()
            // essentialPackages() (launcher, dialer, Settings, Checkmate, ChatGPT, Claude) was
            // defined but never consulted, so those exemptions never took effect.
            if (pkg in blockedApps && pkg !in WorkModeManager.essentialPackages(applicationContext)) {
                // Double Home press (see bounceBlockedApp), then record the attempt —
                // alert guardian on 3rd.
                bounceBlockedApp(pkg, BOUNCE_DEBOUNCE_MS)
                // A single Home does not dismiss a OnePlus/ColorOS floating window, so
                // also cover any blocked window that survives it.
                sweepBlockedWindows(force = true)
                return
            }
        }

        // ── Work Mode: blocked app, floating-window loophole ─────────────────
        // A blocked app opened as a floating window keeps emitting CONTENT_CHANGED
        // (never STATE_CHANGED once it is up), and Home leaves the window alive. Any
        // activity from a blocked package, or any window switch, re-checks the full
        // window list. Throttled inside sweepBlockedWindows().
        val sweepEnforcing = WorkModeManager.isEnforcing()
        val sweepLockdown = WorkModeManager.isInPostSkipLockdown()
        if (SweepPolicy.sweepActive(sweepEnforcing, sweepLockdown) &&
            (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
                    (pkg in SweepPolicy.sweepTargets(
                        sweepEnforcing, sweepLockdown,
                        WorkModeManager.getBlockedApps(), WorkModeManager.getEscalationWatchlist()
                    ) || (pkg == WorkModeManager.GOOGLE_PKG && googleSearchBlockedInForeground))))) {
            sweepBlockedWindows()
        }

        // ── Work Mode: blocked website check ─────────────────────────────────
        if (DomainPolicy.urlCheckActive(WorkModeManager.isEnforcing(), WorkModeManager.isInPostSkipLockdown()) &&
            pkg in BROWSER_PACKAGES) {
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
                event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                checkAndBlockUrl(pkg)
            }
        }
        }

        // ── Uninstall / device-admin-disable / accessibility-disable watchdog ──
        // Runs regardless of Work Mode — uninstall protection is always on.
        //
        // NOTE on why this now blocks on CONTENT_CHANGED too, not just
        // STATE_CHANGED: on most OEM Settings builds, drilling from the
        // "Accessibility" list into a specific service's detail screen (the
        // one with the actual Disable toggle) does NOT open a new Activity —
        // it's a fragment swap inside the same window. That transition only
        // fires TYPE_WINDOW_CONTENT_CHANGED, never TYPE_WINDOW_STATE_CHANGED.
        // The previous version only pre-armed the blocker on STATE_CHANGED,
        // so that specific screen — the one that actually matters — never got
        // the preemptive freeze; it still had to wait for checkGuardedScreen()
        // to walk the node tree before blocking anything, which is exactly
        // the gap a fast/repeated tap was winning.
        //
        // LOOPHOLE FIX (Force Stop via Battery/App-info reachable outside
        // Settings proper — e.g. an OEM "app info" card/bubble hosted by
        // SystemUI or a OnePlus/ColorOS fork that doesn't run under
        // "com.android.settings"): CONTENT_CHANGED stays gated to the known
        // WATCHED_PACKAGES set (that's the specific fragment-swap fix above,
        // and staying gated there avoids scanning every scroll/content tick
        // system-wide). STATE_CHANGED — which only fires on window/activity
        // transitions, not on every content tick — is now ALSO checked for any
        // package matching UninstallGuard.isLikelySystemSurface(), which covers
        // SystemUI and known Settings-fork prefixes without needing to guess
        // this device's exact package name. checkGuardedScreen() itself is
        // unchanged: it still requires BOTH "checkmate" text AND a guard
        // keyword (e.g. "force stop") before it acts, so this widening can't
        // introduce false positives on ordinary system-app screens.
        val isWatchedForUninstall =
            pkg in UninstallGuard.WATCHED_PACKAGES || UninstallGuard.isLikelySystemSurface(pkg)
        if (isWatchedForUninstall && !UninstallGuard.isUnlocked()) {
            val isStateChange = event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            val isKnownContentChange = pkg in UninstallGuard.WATCHED_PACKAGES &&
                event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED

            // BUG FIX: com.android.systemui — matched via isLikelySystemSurface() for
            // the OEM Force-Stop-bubble loophole (see the LOOPHOLE FIX comment above) —
            // also owns the gesture-nav pill, the recents/task-switcher transition, and
            // the nav bar itself. TYPE_WINDOW_STATE_CHANGED fires from it on essentially
            // every ordinary app switch, so pre-arming the full-screen touch-blocking
            // overlay on every one of those (below) turned normal gesture navigation
            // into something that visibly froze on each swipe. This package still gets
            // scanned — so the rare bubble case this widening exists for is still
            // caught and shut down via the POST_DETECT_BLOCK_MS/hard-lock path inside
            // checkGuardedScreen() itself — it just doesn't get the *preemptive* freeze
            // other watched surfaces get, since for this package that preemption does
            // far more harm (constant false triggers during normal use) than good (a
            // narrower window against a fast tap on a screen that's rare to begin with).
            val isSystemUiNoise = pkg == "com.android.systemui" || pkg.startsWith("com.android.systemui")

            // TEMP DEBUG (see UninstallGuard.logDebugTrail doc) — logged ONLY right
            // before an actual checkGuardedScreen() call, not for every event that
            // merely clears the outer gate above. BUGFIX: the first version logged
            // here unconditionally, so ambient com.android.systemui CONTENT_CHANGED
            // noise (status bar clock, ~every 1-4s) flooded the ring buffer and rolled
            // the real gesture's entry off before it could be pulled. Moving the log
            // inside each branch makes it fire exactly when checkGuardedScreen() does.
            if (isStateChange && isSystemUiNoise) {
                UninstallGuard.logDebugTrail("EVENT pkg=$pkg type=${event.eventType} branch=systemUiNoise")
                checkGuardedScreen(pkg)
            } else if (isStateChange || isKnownContentChange) {
                UninstallGuard.logDebugTrail(
                    "EVENT pkg=$pkg type=${event.eventType} branch=preCheck " +
                        "stateChange=$isStateChange contentChange=$isKnownContentChange"
                )
                blockTouchesBriefly(PRE_CHECK_BLOCK_MS)
                checkGuardedScreen(pkg)
            }
        }

        // ── WhatsApp automation ───────────────────────────────────────────────
        if (pkg != WHATSAPP) return
        if (!AutomationEngine.hasPendingMessage()) return

        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return

        val cls = event.className?.toString() ?: ""
        if (cls != lastWindowClass) {
            typingAttempted = false
            lastWindowClass = cls
        }
        if (typingAttempted) return

        val root = rootInActiveWindow ?: run { Log.e(TAG, "root null"); return }
        val found = tryTypeAndSend(root)
        if (!found) {
            Handler(Looper.getMainLooper()).postDelayed({
                if (!AutomationEngine.hasPendingMessage()) return@postDelayed
                rootInActiveWindow?.let { tryTypeAndSend(it) }
            }, 1200)
        }
    }

    // ── Learning-gateway uninstall confirmation ─────────────────────────────────

    /**
     * Clicks the confirm button of the system uninstall dialog if, and only if,
     * [GatewayDistractionEnforcer] has a fresh pending request and this window is that app's
     * uninstall confirmation (see [GatewayEnforcementPolicy.isUninstallDialogFor]).
     */
    private fun confirmPendingGatewayUninstall(pkg: String) {
        val label = GatewayDistractionEnforcer.pendingUninstallLabel() ?: return
        val root = rootInActiveWindow ?: return
        if (root.packageName?.toString() != pkg) return
        if (!GatewayEnforcementPolicy.isUninstallDialogFor(collectAllText(root, pkg), label)) return
        val button = findUninstallConfirmButton(root, pkg) ?: return
        if (button.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            UninstallGuard.logDebugTrail("GATEWAY_UNINSTALL_CONFIRMED label=$label pkg=$pkg")
            GatewayDistractionEnforcer.onUninstallDialogConfirmed(applicationContext)
        }
    }

    /**
     * The clickable OK/Uninstall button of the uninstall dialog. Matches exact button text only
     * (never "Cancel"), and accepts the node itself or its direct parent as the clickable target.
     */
    private fun findUninstallConfirmButton(root: AccessibilityNodeInfo, expectedPkg: String): AccessibilityNodeInfo? {
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        var visited = 0
        while (stack.isNotEmpty() && visited < 400) {
            val node = stack.removeFirst()
            visited++
            if (node.packageName?.toString() == expectedPkg) {
                val t = node.text?.toString() ?: node.contentDescription?.toString()
                if (t != null && GatewayEnforcementPolicy.isConfirmButtonText(t)) {
                    if (node.isClickable) return node
                    val parent = node.parent
                    if (parent != null && parent.isClickable) return parent
                }
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { stack.add(it) }
        }
        return null
    }

    // ── Uninstall / disable watchdog ────────────────────────────────────────────

    /**
     * Scans the current window's visible text for either:
     *  (a) "this is about Checkmate" + "this is an uninstall/force-stop/disable
     *      screen" (looksLikeGuardedScreen — requires BOTH signals so we never
     *      interfere with unrelated Settings browsing), or
     *  (b) a name-agnostic OS/bypass screen that never mentions Checkmate at
     *      all — the device-admin activate/deactivate prompt, or a Developer
     *      Options screen exposing USB/Wireless debugging (the on-device path
     *      to an `adb uninstall`/`adb shell pm disable` that skips this
     *      watchdog entirely).
     * If matched and no guardian PIN unlock is active, bounces to Home and
     * fires a throttled guardian alert.
     *
     * [pkg] is the accessibility event's package — passed through so
     * looksLikeGuardedScreen() can tell a genuine Settings/OEM-Settings window
     * (WATCHED_PACKAGES) apart from a broader isLikelySystemSurface() prefix
     * match (SystemUI also hosts the notification shade, Quick Settings, and
     * recents, none of which should ever count as a "Settings surface" for the
     * generic GUARD_KEYWORDS_SETTINGS_ONLY phrases — see UninstallGuard's doc).
     */
    private fun checkGuardedScreen(pkg: String) {
        if (UninstallGuard.isUnlocked()) { removeTouchBlocker(); return }

        val root = rootInActiveWindow ?: run {
            // Can't classify without a node tree — release the pre-check
            // block rather than leave touch frozen on a screen we never
            // actually inspected. (Never cuts short a confirmed-guarded
            // block — see releaseIfNotConfirmedGuarded().)
            releaseIfNotConfirmedGuarded()
            return
        }
        val text = collectAllText(root, pkg)
        val lower = text.lowercase()

        // Phone Booster / Phone Manager: guarded by package alone — its screens don't name
        // Checkmate. Only counts when that package's window is genuinely the active one
        // (rootInActiveWindow can resolve to Home right after a bounce) and not within the
        // debounce window of the previous fire.
        val nowUp = SystemClock.uptimeMillis()
        val isAlwaysGuardedSurface = UninstallGuard.isAlwaysGuardedPackage(pkg) &&
            root.packageName?.toString() == pkg &&
            nowUp - lastAlwaysGuardedAt >= ALWAYS_GUARDED_DEBOUNCE_MS

        val targetsCheckmate = lower.contains("checkmate") || lower.contains(SELF_PKG.lowercase())
        val isKnownSettingsSurface = pkg in UninstallGuard.WATCHED_PACKAGES
        // BUGFIX (false GUARDED_FIRED from a WhatsApp notification body): isLikelySystemSurface()
        // widens scanning to com.android.systemui so a genuine OEM Force-Stop/App-info bubble
        // hosted there still gets caught (see the LOOPHOLE FIX comment above isWatchedForUninstall).
        // That widening also covers the notification shade / heads-up notification view, whose text
        // is arbitrary third-party message content — a WhatsApp message that happens to mention
        // both "Checkmate" and "uninstall" (e.g. a guardian asking "did you uninstall Checkmate?")
        // matched targetsCheckmate + GUARD_KEYWORDS_STRICT and fired the watchdog on an ordinary
        // chat notification, with no guarded screen ever actually open. A real Force-Stop/
        // Uninstall/Deactivate control is always an actionable button (isClickable); a
        // notification's message body is plain, non-clickable text. So for a window reached ONLY
        // via the isLikelySystemSurface prefix widening (not a literal WATCHED_PACKAGES member,
        // which is the case covering the notification shade), require the STRICT-keyword match to
        // come from a clickable node. Genuine WATCHED_PACKAGES Settings/OEM-Settings screens are
        // unaffected — this only tightens the widened, name-agnostic systemui path the false fire
        // came through.
        val isWidenedSystemSurface = !isKnownSettingsSurface && UninstallGuard.isLikelySystemSurface(pkg)
        val isNamedGuardedScreen = if (isWidenedSystemSurface) {
            targetsCheckmate && hasClickableStrictMatch(root, pkg)
        } else {
            UninstallGuard.looksLikeGuardedScreen(text, targetsCheckmate, isKnownSettingsSurface)
        }
        val isDeviceAdminPrompt  = UninstallGuard.isDeviceAdminPrompt(text)
        // Developer Options is intentionally unguarded — see UninstallGuard's note.
        val isDevOptionsScreen   = false

        // TEMP DEBUG (see UninstallGuard.logDebugTrail doc) — the actual keyword that
        // matched (or null) is the single most useful fact for this investigation: it
        // tells us directly whether a GUARD_KEYWORDS_SETTINGS_ONLY phrase is still
        // leaking through somewhere, vs. a GUARD_KEYWORDS_STRICT phrase genuinely
        // appearing on a non-Settings screen (a different bug entirely). textSnippet
        // is capped and newline-flattened so one trail line stays one line.
        val matchedKeyword = (UninstallGuard.GUARD_KEYWORDS_STRICT + UninstallGuard.GUARD_KEYWORDS_SETTINGS_ONLY)
            .firstOrNull { lower.contains(it) }
        UninstallGuard.logDebugTrail(
            "SCAN pkg=$pkg targetsCheckmate=$targetsCheckmate isKnownSettingsSurface=$isKnownSettingsSurface " +
                "namedGuard=$isNamedGuardedScreen devAdmin=$isDeviceAdminPrompt devOptions=$isDevOptionsScreen " +
                "matchedKeyword=$matchedKeyword textSnippet=${text.take(200).replace("\n", " ")}"
        )

        if (!isNamedGuardedScreen && !isDeviceAdminPrompt && !isDevOptionsScreen && !isAlwaysGuardedSurface) {
            // Confirmed not guarded (e.g. ordinary Wi-Fi/Bluetooth browsing, or
            // swiping down the notification drawer) — drop *our own* pre-check
            // block immediately instead of waiting out its timer, so normal
            // system use doesn't feel laggy. Still never cuts short a
            // confirmed-guarded block armed by a different event.
            releaseIfNotConfirmedGuarded()
            return
        }

        Log.w(GUARD_TAG, "Guarded screen detected — bouncing to Home")

        // Three consecutive attempts (within the burst window — see UninstallGuard's
        // CONSEC_RESET_MS) escalate from the normal brief touch-block to a full-screen,
        // full-duration hard lock — the same touch-swallowing overlay used everywhere else in
        // this class, just held for HARD_LOCK_DURATION_MS instead of POST_DETECT_BLOCK_MS.
        val hardLock = UninstallGuard.recordGuardedAttempt()
        if (hardLock) {
            Log.w(GUARD_TAG, "3rd consecutive disable/uninstall attempt — hard-locking touch for 5 minutes")
            blockTouchesBriefly(UninstallGuard.HARD_LOCK_DURATION_MS)
            UninstallGuard.resetConsecutiveAttempts() // next hard lock needs a fresh burst
        } else {
            // Extend/refresh the block to cover the Home transition itself — the pre-check
            // block above was only sized for classification, not for GLOBAL_ACTION_HOME
            // actually taking effect.
            blockTouchesBriefly(POST_DETECT_BLOCK_MS)
        }
        // This screen is now CONFIRMED guarded — record how long that confirmation
        // covers so no later "not guarded" classification from an unrelated event
        // (e.g. a notification-drawer swipe) can tear this block down early.
        guardConfirmedUntil = touchBlockUntil
        if (isAlwaysGuardedSurface) lastAlwaysGuardedAt = nowUp

        // TEMP DEBUG (see UninstallGuard.logDebugTrail doc) — the actual fire event,
        // paired with matchedKeyword from the SCAN line just above it in the trail.
        UninstallGuard.logDebugTrail("GUARDED_FIRED pkg=$pkg hardLock=$hardLock matchedKeyword=$matchedKeyword alwaysGuarded=$isAlwaysGuardedSurface")

        performGlobalAction(GLOBAL_ACTION_HOME)

        if (UninstallGuard.shouldAlert()) {
            val reason = when {
                hardLock -> "repeated_disable_attempt_hard_lock"
                isAlwaysGuardedSurface && !isNamedGuardedScreen -> "phone_booster_blocked"
                else -> "settings_screen_blocked"
            }
            UninstallGuard.listener?.onGuardedScreenBlocked(applicationContext, reason)
        }
    }

    /**
     * Depth-first collection of all text + content-description on screen, space-joined.
     *
     * BUGFIX (false GUARDED_FIRED from a WhatsApp call screen — confirmed via
     * debug_uninstall_trail: SCAN pkg=com.android.systemui ... matchedKeyword=uninstall
     * textSnippet="Back Video call Voice call ... Adarsh Chaurasiya ...", i.e. a WhatsApp
     * video-call screen, with "uninstall" nowhere in the visible 200-char snippet):
     *
     * checkGuardedScreen() is reached here with pkg=com.android.systemui via the
     * isSystemUiNoise branch, which exists specifically to catch an OEM Force-Stop/App-info
     * bubble that SystemUI itself hosts (see the LOOPHOLE FIX comment above
     * isWatchedForUninstall). But rootInActiveWindow() at that instant doesn't necessarily
     * return that systemui bubble's own tree — on this trail it resolved to whatever was
     * genuinely foregrounded (the WhatsApp call UI), and/or a stale background window
     * (ColorOS Smart Sidebar's floating/split-window support keeping an earlier Settings
     * App-Info screen alive — real "Uninstall" text seen minutes earlier in the same
     * trail) bled its nodes into the walk. Either way, collectAllText() was folding in
     * text that never belonged to the systemui surface we were actually trying to
     * classify, so "uninstall" matched against a screen the user never saw it on.
     *
     * Fix: only fold a node's text/contentDescription into the scan when that node's own
     * packageName matches the package we were asked to classify (expectedPkg — the event's
     * pkg, threaded in from checkGuardedScreen). Nodes from a different window/package are
     * skipped (but their children are still walked, in case of embedded same-package
     * content), so a leaked or stale node can no longer contribute text on behalf of a
     * screen it doesn't belong to. No keyword or surface was removed — a genuine
     * SystemUI-hosted bubble still matches normally, since its own nodes carry
     * packageName=com.android.systemui.
     */
    private fun collectAllText(root: AccessibilityNodeInfo, expectedPkg: String? = null): String {
        val sb = StringBuilder()
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        var visited = 0
        while (stack.isNotEmpty() && visited < 400) { // cap traversal — Settings trees are small
            val node = stack.removeFirst()
            visited++
            if (expectedPkg == null || node.packageName?.toString() == expectedPkg) {
                node.text?.let { sb.append(it).append(' ') }
                node.contentDescription?.let { sb.append(it).append(' ') }
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { stack.add(it) }
        }
        return sb.toString()
    }

    /**
     * Like [collectAllText]'s same-package filter, but only counts a GUARD_KEYWORDS_STRICT
     * match when it comes from a clickable node — an actual "Uninstall"/"Force stop"/
     * "Deactivate" button — not from plain, non-interactive text such as a notification's
     * message body. See the BUGFIX note at this function's call site in checkGuardedScreen()
     * for why this matters specifically on the isLikelySystemSurface() widened-systemui path
     * (notification shade / heads-up notification content).
     */
    private fun hasClickableStrictMatch(root: AccessibilityNodeInfo, expectedPkg: String): Boolean {
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        var visited = 0
        while (stack.isNotEmpty() && visited < 400) {
            val node = stack.removeFirst()
            visited++
            if (node.packageName?.toString() == expectedPkg && node.isClickable) {
                val nodeText = (
                    (node.text?.toString() ?: "") + " " + (node.contentDescription?.toString() ?: "")
                ).lowercase()
                if (UninstallGuard.GUARD_KEYWORDS_STRICT.any { nodeText.contains(it) }) return true
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { stack.add(it) }
        }
        return false
    }

    // ── URL scanning ──────────────────────────────────────────────────────────

    private fun checkAndBlockUrl(browserPkg: String) {
        val root = rootInActiveWindow ?: return
        val url  = extractUrl(root, browserPkg) ?: return

        // Debounce: only act when URL actually changes
        if (lastSeenUrl[browserPkg] == url) return
        lastSeenUrl[browserPkg] = url

        val hostname = parseHostname(url) ?: return
        Log.d(TAG, "Browser $browserPkg → hostname=$hostname")

        val blockedDomains = DomainPolicy.blockedDomains(
            enforcing = WorkModeManager.isEnforcing(),
            inLockdown = WorkModeManager.isInPostSkipLockdown(),
            blocked = WorkModeManager.getBlockedDomains()
        )
        val matched = DomainPolicy.match(hostname, blockedDomains) ?: return

        Log.w(TAG, "Blocked domain matched: $matched — going back")
        performGlobalAction(GLOBAL_ACTION_BACK)
        // Record and potentially alert
        DistractionGuard.recordDomainAttempt(this, matched)
    }

    /**
     * Tries known view IDs for the browser first, then falls back to
     * scanning all text nodes whose content-description suggests a URL bar.
     */
    private fun extractUrl(root: AccessibilityNodeInfo, pkg: String): String? {
        // Try known IDs for this browser
        val ids = URL_BAR_IDS[pkg] ?: emptyList()
        for (id in ids) {
            val node = root.findAccessibilityNodeInfosByViewId(id)?.firstOrNull()
            val text = node?.text?.toString()?.trim()
            if (!text.isNullOrBlank()) return text
        }

        // Generic fallback: find any node whose description sounds like an address bar
        // and whose text looks like a URL
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        while (stack.isNotEmpty()) {
            val node = stack.removeFirst()
            val desc = node.contentDescription?.toString() ?: ""
            val text = node.text?.toString()?.trim() ?: ""
            if (URL_BAR_DESCRIPTIONS.any { desc.contains(it, ignoreCase = true) }
                && looksLikeUrl(text)) {
                return text
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { stack.add(it) }
        }
        return null
    }

    private fun looksLikeUrl(text: String): Boolean {
        if (text.isBlank() || text.length < 4) return false
        return text.contains('.') &&
               !text.contains(' ') &&
               (text.startsWith("http") || text.startsWith("www.") || text.matches(Regex(".*\\.[a-z]{2,}.*")))
    }

    /**
     * Parses the registered hostname from a raw URL string.
     * "https://www.youtube.com/watch?v=..." → "youtube.com"
     *
     * Strips "www." so the stored domain "youtube.com" matches both
     * "youtube.com" and "www.youtube.com".
     */
    private fun parseHostname(raw: String): String? {
        return try {
            val withScheme = if (raw.startsWith("http")) raw else "https://$raw"
            val host = Uri.parse(withScheme).host ?: return null
            host.removePrefix("www.").lowercase().trim()
        } catch (_: Exception) { null }
    }

    // ── WhatsApp typing ───────────────────────────────────────────────────────

    private fun tryTypeAndSend(root: AccessibilityNodeInfo): Boolean {
        val message = AutomationEngine.peekPendingWhatsAppMessage() ?: return false
        Log.d(TAG, "tryTypeAndSend msg='${message.take(40)}'")

        val inputNode =
            findNodeById(root, "com.whatsapp:id/entry")
                ?.also { Log.d(TAG, "input via id/entry") }
            ?: findNodeById(root, "com.whatsapp:id/conversation_entry")
                ?.also { Log.d(TAG, "input via id/conversation_entry") }
            ?: findNodeByClass(root, "android.widget.EditText")
                ?.also { Log.d(TAG, "input via EditText fallback") }

        if (inputNode == null) { Log.e(TAG, "input field not found"); return false }

        typingAttempted = true
        inputNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, message)
        }
        val textSet = inputNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        Log.d(TAG, "ACTION_SET_TEXT=$textSet")

        if (!textSet) { Log.e(TAG, "SET_TEXT failed — message kept in queue"); return true }

        AutomationEngine.consumePendingWhatsAppMessage()

        Handler(Looper.getMainLooper()).postDelayed({
            val freshRoot = rootInActiveWindow ?: run { Log.e(TAG, "send: root null"); return@postDelayed }
            val sendNode =
                findNodeById(freshRoot, "com.whatsapp:id/send")
                    ?.also { Log.d(TAG, "send btn via id/send") }
                ?: findNodeByDesc(freshRoot, "Send")
                    ?.also { Log.d(TAG, "send btn via desc") }
            sendNode?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                .also { Log.d(TAG, "send clicked: $it") }
                ?: Log.e(TAG, "send button not found")
        }, 500)

        return true
    }

    // ── Node finders ──────────────────────────────────────────────────────────

    private fun findNodeById(root: AccessibilityNodeInfo, id: String): AccessibilityNodeInfo? =
        root.findAccessibilityNodeInfosByViewId(id)?.firstOrNull()

    private fun findNodeByClass(root: AccessibilityNodeInfo, className: String): AccessibilityNodeInfo? {
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        while (stack.isNotEmpty()) {
            val node = stack.removeFirst()
            if (node.className?.toString() == className && node.isEditable) return node
            for (i in 0 until node.childCount) node.getChild(i)?.let { stack.add(it) }
        }
        return null
    }

    private fun findNodeByDesc(root: AccessibilityNodeInfo, desc: String): AccessibilityNodeInfo? {
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        while (stack.isNotEmpty()) {
            val node = stack.removeFirst()
            if (node.contentDescription?.toString()?.contains(desc, ignoreCase = true) == true
                && node.isClickable) return node
            for (i in 0 until node.childCount) node.getChild(i)?.let { stack.add(it) }
        }
        return null
    }

    override fun onInterrupt() {
        Log.d(TAG, "Service interrupted")
        removeTouchBlocker()
        removeFloatCover()
        setBlindFlexCover(false)
    }

    override fun onDestroy() {
        runCatching { contentResolver.unregisterContentObserver(jarvisLeaseObserver) }
        touchBlockerHandler.removeCallbacks(curfewTickRunnable)
        removeTouchBlocker()
        removeFloatCover()
        setBlindFlexCover(false)
        ForegroundPinGate.onOpenRecents = null
        ForegroundPinGate.onBlindCoverChanged = null
        BootGapGuard.onAccessibilityDisconnected()
        // T8b: orderly shutdown (e.g. disabled through the guardian-PIN-gated path), not a kill.
        KillGapGuard.onServiceDestroyed()
        super.onDestroy()
    }
}
