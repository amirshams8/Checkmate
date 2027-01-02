package com.checkmate.service

import android.content.Context
import android.os.PowerManager
import com.checkmate.core.CheckmatePrefs
import com.checkmate.core.DebugTrail
import com.checkmate.planner.PlanStore
import com.checkmate.testmate.TestmateApi
import com.checkmate.testmate.TestmateDailyTargetOutcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * SleepRolloverManager — Checkmate-only Hybrid Sleep-Day Rollover.
 *
 * Primary trigger:
 *   - Explicit MCP request ("I'm sleeping" -> [performManualRollover]) or 1-tap UI button
 *     in HomeHeader. Closes the current study day intact, carries unfinished custom/repair/
 *     retention tasks forward, flips [PlanStore] to a fresh day key, and syncs to the other
 *     device via [TaskSyncManager] + [GatewaySync].
 *
 * Fallback trigger (wake-up AFK check):
 *   - Runs ONLY when the screen is interactive (wake-up / app open / active 15-min tick),
 *     never while asleep. Auto-rolls over only if ALL 4 guards pass:
 *       1. Local device was idle >= 4.5 hours since last recorded interactive heartbeat.
 *       2. At least 12 hours have elapsed since the current study day started (no nap resets).
 *       3. Synced peer device has no task updates within the last 4.5 hours (and did not
 *          already roll over to a newer day — if it did, [TaskSyncManager.pullTasksIfNewer]
 *          adopts that day instead).
 *       4. Zero new Testmate question completions occurred during the idle window (protects
 *          against offline/other-device studying).
 */
object SleepRolloverManager {

    private const val TAG = "SleepRolloverManager"
    private const val KEY_LAST_ACTIVE_AT = "sleep_rollover_last_active_at"
    private const val KEY_LAST_TESTMATE_COMPLETED = "sleep_rollover_last_tm_completed"

    private const val MIN_AFK_MS = 270L * 60L * 1000L          // 4.5 hours
    private const val MIN_DAY_AGE_MS = 12L * 3600L * 1000L     // 12 hours cooldown

    private fun isScreenInteractive(context: Context): Boolean = try {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        pm?.isInteractive ?: true
    } catch (_: Exception) {
        true
    }

    /**
     * Performs an explicit day rollover (MCP "I'm sleeping" or HomeHeader Moon button),
     * pushes the fresh day to [TaskSyncManager] so OnePlus + Tab flip together, and pushes
     * fresh snapshots to the MCP gateway.
     */
    suspend fun performManualRollover(context: Context, reason: String = "manual"): PlanStore.RolloverResult {
        val res = PlanStore.rolloverDay(reason = reason, carryUnfinished = true)
        val now = System.currentTimeMillis()
        CheckmatePrefs.putLong(KEY_LAST_ACTIVE_AT, now)
        DebugTrail.d(
            TAG,
            "performManualRollover($reason): ${res.oldDayKey} -> ${res.newDayKey} " +
                "(archivedDone=${res.archivedDoneCount}, carried=${res.carriedPendingCount})"
        )
        withContext(Dispatchers.IO) {
            runCatching { TaskSyncManager.pushTasks(res.tasks, res.newDayKey, res.updatedAt) }
            runCatching {
                val target = (TestmateApi.fetchDailyTarget() as? TestmateDailyTargetOutcome.Success)?.target
                if (target != null) {
                    CheckmatePrefs.putInt(KEY_LAST_TESTMATE_COMPLETED, target.completedQuestions)
                }
            }
            runCatching { GatewaySync.pushAll(context) }
        }
        return res
    }

    /**
     * Wake-up AFK fallback check. Safe to call from ReminderService (every 15 min) and
     * HomeViewModel (on app open). No-ops while screen is off so it never resets mid-sleep.
     */
    suspend fun checkWakeupRolloverIfNeeded(context: Context) {
        PlanStore.ensureCurrentDayLoaded()
        if (!isScreenInteractive(context)) return

        val now = System.currentTimeMillis()
        val prevActiveAt = CheckmatePrefs.getLong(KEY_LAST_ACTIVE_AT, 0L)
        CheckmatePrefs.putLong(KEY_LAST_ACTIVE_AT, now)

        if (prevActiveAt <= 0L) {
            // First run on this install — seed Testmate baseline and exit.
            seedTestmateBaseline()
            return
        }

        val localIdleMs = now - prevActiveAt
        if (localIdleMs < MIN_AFK_MS) return

        val dayAgeMs = now - PlanStore.getActiveDayStartedAt()
        if (dayAgeMs < MIN_DAY_AGE_MS) {
            DebugTrail.d(TAG, "wakeup check: localIdle=${localIdleMs / 60000}m but dayAge=${dayAgeMs / 60000}m < 12h — skip")
            return
        }

        // First pull from TaskSyncManager: if the peer device already rolled over, adopt it.
        val beforeKey = PlanStore.currentDayKey()
        val remoteUpdatedAt = withContext(Dispatchers.IO) {
            if (TaskSyncManager.isEnabled()) {
                val pulled = TaskSyncManager.pullTasksIfNewer(PlanStore.getLastUpdatedAt())
                if (pulled != null) PlanStore.saveTodayTasks(pulled)
                TaskSyncManager.peekRemoteUpdatedAt()
            } else null
        }
        if (PlanStore.currentDayKey() != beforeKey) {
            DebugTrail.d(TAG, "wakeup check: adopted peer rollover $beforeKey -> ${PlanStore.currentDayKey()}")
            seedTestmateBaseline()
            return
        }

        if (remoteUpdatedAt != null && (now - remoteUpdatedAt) < MIN_AFK_MS) {
            DebugTrail.d(TAG, "wakeup check: peer device active ${(now - remoteUpdatedAt) / 60000}m ago — skip")
            return
        }

        // Guard 4: verify zero new Testmate completions happened during the idle window.
        val lastKnownCompleted = CheckmatePrefs.getInt(KEY_LAST_TESTMATE_COMPLETED, -1)
        val liveCompleted = withContext(Dispatchers.IO) {
            (TestmateApi.fetchDailyTarget() as? TestmateDailyTargetOutcome.Success)?.target?.completedQuestions
        }
        if (liveCompleted != null) {
            CheckmatePrefs.putInt(KEY_LAST_TESTMATE_COMPLETED, liveCompleted)
            if (lastKnownCompleted >= 0 && liveCompleted > lastKnownCompleted) {
                DebugTrail.d(
                    TAG,
                    "wakeup check: Testmate completed grew $lastKnownCompleted -> $liveCompleted during idle — skip"
                )
                return
            }
        }

        DebugTrail.d(TAG, "wakeup check: ALL guards passed (idle=${localIdleMs / 60000}m, dayAge=${dayAgeMs / 60000}m) -> auto-rollover")
        performManualRollover(context, reason = "afk_wakeup")
    }

    private suspend fun seedTestmateBaseline() {
        withContext(Dispatchers.IO) {
            runCatching {
                val target = (TestmateApi.fetchDailyTarget() as? TestmateDailyTargetOutcome.Success)?.target
                if (target != null) {
                    CheckmatePrefs.putInt(KEY_LAST_TESTMATE_COMPLETED, target.completedQuestions)
                }
            }
        }
    }
}
