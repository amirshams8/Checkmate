package com.checkmate.service

import android.app.*
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import com.checkmate.core.DebugTrail
import androidx.core.app.NotificationCompat
import com.checkmate.core.tts.CheckmateTTS
import com.checkmate.planner.PlanStore
import com.checkmate.planner.model.TaskState
import com.checkmate.workmode.FreeWindowLocation
import com.checkmate.workmode.UninstallGuard
import com.checkmate.workmode.WorkModeManager
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class ReminderService : Service() {
    companion object {
        private const val TAG = "ReminderService"
        private const val CHANNEL_ID = "reminder_channel"
        private const val NOTIF_ID   = 55
        // Mentor v2 (spec 3.5): same Cloudflare Worker StatusReporter already pushes to.
        // NOTE: the worker-side route that lets a guardian issue an "unlock"/"override"
        // command via Telegram and have it show up here isn't part of this Android repo —
        // this only polls a /override-status endpoint and expects {"override": true|false}
        // back. Add the matching route to worker.js to make this live end-to-end; until then
        // this poll just always sees false and grantRemoteOverride() is never called, so it's
        // a safe no-op rather than a broken dependency.
        private const val OVERRIDE_URL = "https://steep-band-1bd0.amirshamse8.workers.dev/override-status"

        fun start(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                context.startForegroundService(Intent(context, ReminderService::class.java))
            else
                context.startService(Intent(context, ReminderService::class.java))
        }
    }

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val httpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForeground(NOTIF_ID, buildNotification("Monitoring tasks…"))
        scope.launch {
            while (isActive) {
                DebugTrail.d(TAG, "cycle START")
                // Bugfix ("old tasks not clearing at end of day"): PlanStore.todayTasks is
                // only ever populated at process start or by a local write, so a DONE/SKIPPED
                // task just sat there until the app restarted. Runs first each cycle so every
                // check below it (checkPendingTasks, ProactiveMentor, GapTaskManager) sees the
                // cleaned-up list. See PlanStore.cleanupCompletedIfDue's own doc for the 9 PM
                // guard and the tomorrow-carry-forward for still-unresolved tasks. When it
                // returns non-null, tasks were carried onto tomorrow's plan — push that day's
                // list to TaskSyncManager right away instead of leaving it stranded locally
                // until some unrelated future edit happens to touch tomorrow's plan and
                // trigger a push (PlanStore itself stays sync-unaware; this is the one place
                // that bridges the two, same as HomeViewModel already does for today's list).
                try {
                    val carried = PlanStore.cleanupCompletedIfDue()
                    if (carried != null) {
                        withContext(Dispatchers.IO) {
                            TaskSyncManager.pushTasks(carried.tasks, carried.dayKey, carried.updatedAt)
                        }
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    DebugTrail.e(TAG, "step 'cleanupCompletedIfDue' failed: ${e.message}", e)
                }
                step("SleepRolloverManager.wakeupCheck") { SleepRolloverManager.checkWakeupRolloverIfNeeded(applicationContext) }
                step("checkPendingTasks") { checkPendingTasks() }
                // Mentor v2 (spec 3.2): idle check-in — appends to Mentor chat + notifies if
                // nothing's been started by the configured hour. No-ops after the first fire
                // each day (see ProactiveMentor.idleCheckIfNeeded's day-key guard).
                step("idleCheck") { ProactiveMentor.idleCheckIfNeeded(applicationContext) }
                // "No tasks in plan == no study": once-daily check for a multi-day gap with
                // no plan/completion, nudges the student and alerts the guardian. Same
                // no-op-after-first-fire-per-day guard as idleCheckIfNeeded above.
                step("consistencyCheck") { ProactiveMentor.consistencyCheckIfNeeded(applicationContext) }
                // Weekly (Wednesdays only) reminder to review/mark upcoming holidays — see
                // ProactiveMentor.holidayPromptIfNeeded's week-key guard.
                step("holidayPrompt") { ProactiveMentor.holidayPromptIfNeeded(applicationContext) }
                // Gap-task daily cadence: the ongoing trigger LearningInterventionOrchestrator's
                // own class doc always said was still missing — runs the analysis pipeline once
                // a day and lets the orchestrator pick up wherever GapTaskLedger left off. Also
                // requests the P0b Testmate targeted test for whatever concept ends up active.
                // See GapTaskManager.generateIfNeeded's own doc for the once-per-day guard.
                step("GapTaskManager.generateIfNeeded") { GapTaskManager.generateIfNeeded(applicationContext) }
                // Gap-task escalation: warns the student, with escalating persuasion, when the
                // currently-active gap concept has gone unaddressed for more than a day — see
                // GapTaskManager.escalationCheckIfNeeded's own doc for the depth tiers.
                step("GapTaskManager.escalationCheck") { GapTaskManager.escalationCheckIfNeeded(applicationContext) }
                // P0b: the actual evidence-loop return arrow — polls the active concept's
                // Testmate targeted-test session and, once it's submitted, imports real
                // QuestionAttempt/LearningEvent evidence instead of leaving mastery to move
                // only off the task's DONE flag. Deliberately every cycle, not once/day — see
                // GapTaskManager.evidencePollIfNeeded's own doc.
                step("GapTaskManager.evidencePoll") { GapTaskManager.evidencePollIfNeeded(applicationContext) }
                // Q-bank daily-target bridge (FT-schedule-boosted, see chat history "Daily
                // Target of qs as per ft schedule... scheduled on checkmate task continue
                // practice qbank via api for all 4 subjects"): turns Testmate's per-subject
                // GET /api/qbank/daily-target coverage target into an actual POST
                // /api/qbank/practice session per subject, once/day — see
                // QbankDailyTaskManager's own class doc. Independent of the GapTaskManager
                // P0b gap-REPAIR pipeline above; the two never touch the same session.
                step("QbankDailyTaskManager.generateIfNeeded") { QbankDailyTaskManager.generateIfNeeded(applicationContext) }
                // Phase 3 (adaptive tutor state machine) execution bridge: drives whatever
                // DIAGNOSE/EXPLAIN/PRACTICE/VERIFY session is currently active — DIAGNOSE and
                // EXPLAIN auto-advance immediately (no external evidence needed), PRACTICE and
                // VERIFY consume GapTaskLedger's own already-imported P0b evidence (just
                // polled/imported by the call directly above, same tick) rather than firing a
                // second competing Testmate request. See TutorCycleManager's own class doc.
                step("TutorCycleManager.driveActiveSession") { TutorCycleManager.driveActiveSession(applicationContext) }
                // Retention-check evidence loop (next-session-retention-loop.txt): requests a
                // Testmate session for any RETENTION CHECK task that doesn't have one yet —
                // see RetentionCheckManager's own doc for why this is a separate ledger/
                // manager from the gap-repair pair above rather than folded into it.
                step("RetentionCheckManager.createRetentionTests") { RetentionCheckManager.createRetentionTestsIfNeeded(applicationContext) }
                // Retention-check evidence loop, return arrow: polls any outstanding retention
                // session and, once submitted, imports real QuestionAttempt/LearningEvent
                // evidence — same every-cycle (not once/day) cadence as the gap-repair poll
                // above, for the same reason (the student can submit at any time).
                step("RetentionCheckManager.evidencePoll") { RetentionCheckManager.evidencePollIfNeeded(applicationContext) }
                // Verified-QP PlanCompletionGate sync: fetches Testmate server truth and
                // reconciles WorkMode/ScreenTimeLock for the 16:30-18:00 free-window gate.
                step("PlanEnforcerEvaluator.evaluate") { PlanEnforcerEvaluator.evaluate(applicationContext) }
                // Mentor v2 (spec 3.5): best-effort remote-override poll — see OVERRIDE_URL note.
                step("pollRemoteOverride") { pollRemoteOverride() }
                // Watchdog health: self-repair, else alert the guardian (throttled to once per 6h).
                step("watchdogCheck") { WatchdogMonitor.check(applicationContext) }
                DebugTrail.d(TAG, "cycle END — sleeping 15 min")
                delay(15 * 60 * 1000L) // check every 15 min
            }
        }
        // Live return-home geofence loop: polls FreeWindowLocation every 5 min (no-op outside
        // 15:00-18:00 or once returned home) so arriving home re-engages PlanCompletionGate
        // promptly even while the screen is idle and accessibility events aren't firing.
        scope.launch {
            while (isActive) {
                try {
                    FreeWindowLocation.refreshIfDue(applicationContext)
                    WorkModeManager.evaluateSchedule(applicationContext)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    DebugTrail.e(TAG, "geofence tick failed: ${e.message}", e)
                }
                delay(5 * 60 * 1000L)
            }
        }
    }

    /** Runs one loop step, logging duration on success and the full exception on failure —
     *  every step used to be `try { ... } catch (_: Exception) {}`, which made a failing
     *  step (e.g. the gap-task generator) completely invisible. Cancellation still propagates. */
    private suspend fun step(name: String, block: suspend () -> Unit) {
        val t0 = System.currentTimeMillis()
        try {
            block()
            DebugTrail.d(TAG, "step '$name' ok in ${System.currentTimeMillis() - t0}ms")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            DebugTrail.e(TAG, "step '$name' FAILED after ${System.currentTimeMillis() - t0}ms: ${e.message}", e)
        }
    }

    private suspend fun checkPendingTasks() {
        // Avoid talking over AI Voice Enforcement calls or speaking aloud in DND/Silent mode.
        if (VoiceCallEnforcer.isEnabled() || VoiceCallEnforcer.isQuietEnvironment(this)) return
        val tasks = PlanStore.getTodayTasksSnapshot()
        val pending = tasks.filter { it.state == TaskState.PENDING }
        if (pending.isNotEmpty()) {
            val next = pending.first()
            CheckmateTTS.speak(this, "Reminder: ${next.subject} — ${next.topic} is pending.")
        }
    }

    /** See OVERRIDE_URL note above — safe no-op until the worker-side route exists. */
    private suspend fun pollRemoteOverride() = withContext(Dispatchers.IO) {
        val chatId = TelegramAlertBot.getChatId() ?: return@withContext
        val request = Request.Builder()
            .url("$OVERRIDE_URL?chatId=$chatId")
            .get()
            .build()
        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@withContext
            val body = response.body?.string() ?: return@withContext
            // The worker route doesn't exist yet (see OVERRIDE_URL note) and answers with plain
            // text, which used to throw JSONException every cycle — treat non-JSON as "no override".
            if (!body.trimStart().startsWith("{")) return@withContext
            val overridden = JSONObject(body).optBoolean("override", false)
            if (overridden) UninstallGuard.grantRemoteOverride()
        }
    }

    private fun buildNotification(text: String) = NotificationCompat.Builder(this, CHANNEL_ID)
        .setContentTitle("Checkmate")
        .setContentText(text)
        .setSmallIcon(android.R.drawable.ic_dialog_info)
        .setOngoing(true)
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .build()

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "Reminders", NotificationManager.IMPORTANCE_LOW)
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
        }
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }
    override fun onBind(intent: Intent?): IBinder? = null
}
