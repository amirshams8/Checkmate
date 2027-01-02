package com.checkmate.service

import android.util.Log
import com.checkmate.core.CheckmatePrefs
import com.checkmate.planner.PlanStore
import com.checkmate.planner.model.StudyTask
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * TaskSyncManager — syncs ONLY today's task list (PlanStore.todayTasks) between two
 * devices that share the same sync code. Nothing else (settings, stats, streaks,
 * profile, checklist) is touched — every other screen keeps reading/writing its own
 * device-local CheckmatePrefs exactly as before.
 *
 * Reuses the same Cloudflare Worker StatusReporter/TelegramAlertBot already POST to
 * (steep-band-1bd0.amirshamse8.workers.dev) with a new /tasks route backed by KV,
 * same shape as the existing /status and /usage routes. See the /tasks worker.js
 * snippet shipped alongside this file — it needs to be added to the worker project
 * directly (that source isn't part of this Android repo).
 *
 * Sync model: last-write-wins, whole-list replace, keyed by "sync_code" (set
 * identically on both devices in Settings → TASK SYNC — deliberately separate from
 * the guardian's Telegram chat id, so this works even on a setup with no guardian
 * configured). Every push carries updatedAt (epoch ms) and dayKey (PlanStore's own
 * "yyyy_dayOfYear" key, via PlanStore.currentDayKey()) so a pull can never splice a
 * stale day's tasks onto today, and a push never clobbers a newer edit made on the
 * other device in the last few seconds.
 */
object TaskSyncManager {

    private const val TAG = "TaskSyncManager"
    private const val TASKS_URL = "https://steep-band-1bd0.amirshamse8.workers.dev/tasks"

    private val json = Json { ignoreUnknownKeys = true }
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    private fun syncCode(): String? =
        CheckmatePrefs.getString("sync_code", null)?.trim()?.takeIf { it.isNotBlank() }

    /** True when a sync code is configured — callers can use this to show/hide sync UI state. */
    fun isEnabled(): Boolean = syncCode() != null

    /**
     * Pushes a task list up to the worker under the configured sync code, tagged with
     * [dayKey]/[updatedAt]. Defaults to today's ([PlanStore.currentDayKey]/
     * [PlanStore.getLastUpdatedAt]) so every existing call site — which only ever pushes
     * today's list — is unaffected. The two params exist so PlanStore.cleanupCompletedIfDue's
     * 9 PM tomorrow-carry-forward can push under the FUTURE day's key/timestamp instead of
     * silently tagging it as today's, which would make pullTasksIfNewer's dayKey check
     * reject it everywhere until midnight and then still tag it wrong. No-op if no sync code
     * is set (sync is opt-in — an unconfigured device never phones home). Must be called from
     * a background thread; failures are logged and swallowed so a flaky connection never
     * blocks a local task action.
     */
    fun pushTasks(
        tasks: List<StudyTask>,
        dayKey: String = PlanStore.currentDayKey(),
        updatedAt: Long = PlanStore.getLastUpdatedAt()
    ) {
        val code = syncCode() ?: return
        try {
            val tasksJson = json.encodeToString(tasks)
            val payload = JSONObject().apply {
                put("code", code)
                put("dayKey", dayKey)
                put("updatedAt", updatedAt)
                put("tasks", JSONArray(tasksJson))
            }
            val body = payload.toString().toRequestBody("application/json".toMediaType())
            val response = client.newCall(Request.Builder().url(TASKS_URL).post(body).build()).execute()
            Log.d(TAG, "pushTasks: ${response.code}")
            response.close()
            if (response.isSuccessful) com.checkmate.core.SyncTelemetry.ok("SYNC_TASKS_PUSH")
            else com.checkmate.core.SyncTelemetry.failed("SYNC_TASKS_PUSH", detail = "http_${response.code}")
        } catch (e: Exception) {
            Log.w(TAG, "pushTasks exception: ${e.message}")
            com.checkmate.core.SyncTelemetry.failed("SYNC_TASKS_PUSH", e)
        }
    }

    /**
     * Fetches the other device's synced plan metadata + tasks.
     */
    data class RemotePlan(val dayKey: String, val updatedAt: Long, val tasks: List<StudyTask>)

    fun fetchRemotePlan(): RemotePlan? {
        val code = syncCode() ?: return null
        return try {
            val request = Request.Builder().url("$TASKS_URL?code=$code").get().build()
            val response = client.newCall(request).execute()
            val bodyStr = response.body?.string()
            response.close()
            if (!response.isSuccessful || bodyStr.isNullOrBlank()) return null

            val obj = JSONObject(bodyStr)
            val remoteDayKey    = obj.optString("dayKey", "")
            val remoteUpdatedAt = obj.optLong("updatedAt", 0L)
            if (remoteDayKey.isBlank() || remoteUpdatedAt <= 0L) return null

            val tasksArr = obj.optJSONArray("tasks") ?: return null
            val tasks = json.decodeFromString<List<StudyTask>>(tasksArr.toString())
            RemotePlan(remoteDayKey, remoteUpdatedAt, tasks)
        } catch (e: Exception) {
            Log.w(TAG, "fetchRemotePlan exception: ${e.message}")
            null
        }
    }

    /** Returns the latest remote sync timestamp across devices, or null if unavailable. */
    fun peekRemoteUpdatedAt(): Long? = fetchRemotePlan()?.updatedAt

    /**
     * Fetches the other device's synced tasks.
     * - Same active day & strictly newer: returns the remote list so caller saves it.
     * - Different day rolled over MORE RECENTLY than local active day started: adopts the
     *   remote study day directly in [PlanStore] (hybrid sleep-day sync across OnePlus + Tab)
     *   and returns null so caller doesn't overwrite the remote timestamp.
     */
    fun pullTasksIfNewer(localUpdatedAt: Long): List<StudyTask>? {
        val remote = fetchRemotePlan() ?: return null
        val localDayKey = PlanStore.currentDayKey()
        if (remote.dayKey != localDayKey) {
            if (remote.updatedAt > PlanStore.getActiveDayStartedAt() && remote.updatedAt > localUpdatedAt) {
                Log.d(TAG, "pullTasksIfNewer: adopting remote rolled-over day ${remote.dayKey} (local=$localDayKey)")
                PlanStore.adoptRemoteDay(remote.dayKey, remote.tasks, remote.updatedAt)
            }
            return null
        }
        if (remote.updatedAt <= localUpdatedAt) return null
        return remote.tasks
    }
}
