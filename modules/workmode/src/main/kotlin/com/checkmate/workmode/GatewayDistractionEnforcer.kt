package com.checkmate.workmode

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.checkmate.core.AppUsageTracker
import com.checkmate.core.CheckmatePrefs
import com.checkmate.core.TelemetryClient
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * GatewayDistractionEnforcer — distraction enforcement for the Checkmate learning gateway.
 *
 * Whenever the gateway is actually used (`app`'s GatewayRequestSync calls [onGatewayUsed] when
 * it pulls a request), this sweeps the student's distraction apps:
 *
 *  1. CHECK via Usage Access ([AppUsageTracker.hasUsageAccess]): which of
 *     [WorkModeManager.getDistractionCandidates] are installed, and which of those Usage Access
 *     saw in the foreground recently or with foreground time today. No Usage Access -> the sweep
 *     does nothing (logged), exactly like BootGapGuard / ForegroundPinGate.
 *  2. BLOCK: opens the existing post-skip lockdown window and asks AppAutomationService for an
 *     immediate window sweep, so a candidate that is already in front (or floating) is bounced
 *     now and every candidate stays bounced for the window. Reuses the machinery
 *     OverdueEnforcementCoordinator already drives; nothing new in the blocking path.
 *  3. UNINSTALL: queues the installed, non-system, non-essential candidates and launches the
 *     system uninstall dialog for them one at a time. Android does not let a normal app remove
 *     another app silently (that needs device-owner), so AppAutomationService confirms OUR
 *     dialog: it asks [pendingUninstallLabel] what is expected and only clicks the system's
 *     confirm button when the dialog names that exact app (see [GatewayEnforcementPolicy]).
 *     Needs the accessibility watchdog live; otherwise this step is skipped and 1-2 still run.
 *
 * Kill switch for the uninstall step only: CheckmatePrefs boolean [PREF_UNINSTALL_ENABLED]
 * (default true).
 *
 * Never throws to its caller and never blocks on the network.
 */
object GatewayDistractionEnforcer {

    private const val TAG = "GatewayEnforcer"

    /** Set false to keep blocking but stop uninstalling. Default true. */
    const val PREF_UNINSTALL_ENABLED = "gateway_distraction_uninstall"

    /** "In use" = seen moving to the foreground within this window. */
    private const val FOREGROUND_LOOKBACK_MS = 10 * 60_000L

    /** Pause after a confirmed uninstall before launching the next one. */
    private const val NEXT_DELAY_MS = 1_500L

    private data class Pending(val packageName: String, val label: String, val expiresAtMs: Long)

    private val lastSweepAt = AtomicLong(0L)
    private val lastAttemptAt = ConcurrentHashMap<String, Long>()
    private val lock = Any()
    private val queue = ArrayDeque<GatewayEnforcementPolicy.InstalledApp>()
    private var current: Pending? = null
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    /**
     * Call when the learning gateway is used. Throttled to one sweep per
     * [GatewayEnforcementPolicy.MIN_SWEEP_GAP_MS]; safe to call on any thread.
     */
    fun onGatewayUsed(context: Context, source: String) {
        try {
            sweep(context.applicationContext, source)
        } catch (e: Exception) {
            Log.w(TAG, "gateway distraction sweep failed", e)
            UninstallGuard.logDebugTrail("GATEWAY_ENFORCE_ERROR ${e.javaClass.simpleName}")
        }
    }

    private fun sweep(app: Context, source: String) {
        val now = System.currentTimeMillis()
        val previous = lastSweepAt.get()
        if (!GatewayEnforcementPolicy.shouldSweep(previous, now)) return
        if (!lastSweepAt.compareAndSet(previous, now)) return // another thread took this slot

        // 1. CHECK — Usage Access.
        if (!AppUsageTracker.hasUsageAccess(app)) {
            UninstallGuard.logDebugTrail("GATEWAY_ENFORCE_SKIP reason=no_usage_access source=$source")
            return
        }
        val protectedPackages = WorkModeManager.essentialPackages(app)
        val candidates = WorkModeManager.getDistractionCandidates() - protectedPackages
        if (candidates.isEmpty()) return

        val inUse = recentForegroundPackages(app) +
            AppUsageTracker.getTodayUsage(app, limit = Int.MAX_VALUE).map { it.packageName }
        val pm = app.packageManager
        val installed = candidates.mapNotNull { resolveInstalled(pm, it, inUse) }
        if (installed.isEmpty()) return

        // 2. BLOCK — existing lockdown window + immediate window sweep.
        WorkModeManager.startPostSkipLockdown(app)
        LockdownSweepRequest.request(SystemClock.elapsedRealtime())

        // 3. UNINSTALL — queued, one system dialog at a time.
        val targets = if (CheckmatePrefs.getBoolean(PREF_UNINSTALL_ENABLED, true)) {
            if (BootGapGuard.isAccessibilityLive()) {
                GatewayEnforcementPolicy.uninstallTargets(
                    installed, protectedPackages, lastAttemptAt.toMap(), now
                )
            } else {
                UninstallGuard.logDebugTrail("GATEWAY_ENFORCE_NO_UNINSTALL reason=accessibility_not_live")
                emptyList()
            }
        } else {
            emptyList()
        }

        UninstallGuard.logDebugTrail(
            "GATEWAY_ENFORCE source=$source installed=${installed.size} " +
                "inUse=${installed.count { it.inUse }} uninstallQueued=${targets.size}"
        )
        TelemetryClient.emit(
            "GATEWAY_DISTRACTION_SWEEP", null,
            payload = JSONObject().put("source", source)
                .put("installed", installed.size)
                .put("in_use", installed.count { it.inUse })
                .put("uninstall_queued", targets.size)
        )

        if (targets.isNotEmpty()) {
            synchronized(lock) {
                for (t in targets) {
                    if (current?.packageName != t.packageName && queue.none { it.packageName == t.packageName }) {
                        queue.addLast(t)
                    }
                }
            }
            mainHandler.post { advance(app) }
        }
    }

    // ── uninstall queue ───────────────────────────────────────────────────────────────────

    /**
     * Label of the app whose uninstall dialog we launched and are still waiting on, or null.
     * AppAutomationService only auto-confirms a system uninstall dialog while this is non-null,
     * and only when the dialog names this exact app.
     */
    fun pendingUninstallLabel(): String? = synchronized(lock) {
        current?.takeIf { System.currentTimeMillis() < it.expiresAtMs }?.label
    }

    /** AppAutomationService calls this right after it clicked the confirm button. */
    fun onUninstallDialogConfirmed(context: Context) {
        val app = context.applicationContext
        synchronized(lock) { current = null }
        mainHandler.postDelayed({ advance(app) }, NEXT_DELAY_MS)
    }

    private fun advance(app: Context) {
        val now = System.currentTimeMillis()
        val next: GatewayEnforcementPolicy.InstalledApp = synchronized(lock) {
            val c = current
            if (c != null && now < c.expiresAtMs) return // one dialog at a time
            current = null
            // Skip anything already gone (uninstalled meanwhile, or by hand).
            var candidate = queue.removeFirstOrNull()
            while (candidate != null && resolveInstalled(app.packageManager, candidate.packageName, emptySet()) == null) {
                candidate = queue.removeFirstOrNull()
            }
            if (candidate == null) return
            current = Pending(candidate.packageName, candidate.label, now + GatewayEnforcementPolicy.PENDING_TTL_MS)
            lastAttemptAt[candidate.packageName] = now
            candidate
        }

        try {
            app.startActivity(
                Intent(Intent.ACTION_DELETE, Uri.parse("package:${next.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            UninstallGuard.logDebugTrail("GATEWAY_UNINSTALL_LAUNCHED pkg=${next.packageName}")
            // If the dialog never shows or is never confirmed, the pending request expires; wake
            // up just after that so the rest of the queue is not stranded until the next sweep.
            mainHandler.postDelayed(
                { advance(app) },
                GatewayEnforcementPolicy.PENDING_TTL_MS + 1_000L
            )
        } catch (e: Exception) {
            Log.w(TAG, "uninstall dialog failed to start for ${next.packageName}", e)
            UninstallGuard.logDebugTrail("GATEWAY_UNINSTALL_START_FAILED pkg=${next.packageName} ${e.javaClass.simpleName}")
            synchronized(lock) { current = null }
            mainHandler.post { advance(app) } // finite: the queue only shrinks
        }
    }

    // ── Usage Access / package helpers ────────────────────────────────────────────────────

    /** Packages that moved to the foreground in the last [FOREGROUND_LOOKBACK_MS]. */
    @Suppress("DEPRECATION") // MOVE_TO_FOREGROUND: pre-API-29 name, same value; keeps minSdk 26
    private fun recentForegroundPackages(app: Context): Set<String> {
        val usm = app.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        val now = System.currentTimeMillis()
        val result = HashSet<String>()
        try {
            val events = usm.queryEvents(now - FOREGROUND_LOOKBACK_MS, now)
            val e = UsageEvents.Event()
            while (events.hasNextEvent()) {
                events.getNextEvent(e)
                if (e.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND) {
                    val pkg = e.packageName
                    if (pkg != null) result.add(pkg)
                }
            }
        } catch (se: SecurityException) {
            Log.w(TAG, "usage events unavailable", se)
        }
        return result
    }

    private fun resolveInstalled(
        pm: PackageManager,
        pkg: String,
        inUse: Set<String>
    ): GatewayEnforcementPolicy.InstalledApp? = try {
        val info = pm.getApplicationInfo(pkg, 0)
        val isSystem = (info.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
        GatewayEnforcementPolicy.InstalledApp(
            packageName = pkg,
            label = pm.getApplicationLabel(info).toString(),
            isSystem = isSystem,
            inUse = pkg in inUse
        )
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }
}
