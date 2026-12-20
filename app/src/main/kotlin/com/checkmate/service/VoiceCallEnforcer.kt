package com.checkmate.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Build
import android.util.Base64
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.checkmate.core.AppUsageTracker
import com.checkmate.core.CheckmatePrefs
import com.checkmate.core.llm.LlmGateway
import com.checkmate.core.stopwatch.NotificationPermissionHelper
import com.checkmate.planner.PlanStore
import com.checkmate.planner.intervention.PromptDispatchResult
import com.checkmate.planner.model.StudyTask
import com.checkmate.planner.model.TaskState
import com.checkmate.ui.call.IncomingCallActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.concurrent.TimeUnit

enum class VoicePersona(
    val id: String,
    val displayName: String,
    val avatarInitial: String,
    val stylePrompt: String
) {
    MARIN(
        id = "marin",
        displayName = "Marin Kitagawa",
        avatarInitial = "M",
        stylePrompt = "You are Marin Kitagawa acting as Amir's energetic, teasing, hyper-observant NEET study accountability partner. Keep it natural, spoken, punchy (2-3 short sentences max, under 35 words). No markdown, no emojis, no stage directions."
    ),
    HINATA(
        id = "hinata",
        displayName = "Hinata Hyuga",
        avatarInitial = "H",
        stylePrompt = "You are Hinata Hyuga acting as Amir's gentle, caring, quietly firm NEET study accountability partner. Keep it natural, spoken, concise (2-3 short sentences max, under 35 words). No markdown, no emojis, no stage directions."
    );

    companion object {
        fun fromId(id: String?): VoicePersona =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: MARIN
    }
}

/**
 * Orchestrates AI Voice Enforcement calls for overdue tasks:
 *
 * 1. Quiet Gate — respects master toggle, timed mute, Android Do Not Disturb, and Silent ringer.
 *    If any quiet condition is active, falls back cleanly to standard [InterventionNotifier.show]
 *    and cancels pending redials.
 * 2. Pre-Render Pipeline — gathers real-time task/distraction context, generates a short
 *    tier-calibrated spoken line via [LlmGateway], and synthesizes it via the local Termux
 *    voice-clone bridge (ports 8894 / 8892) into a cached .wav file BEFORE ringing
 *    so Answer playback has 0 ms start latency.
 * 3. Full-Screen Call Dispatch — posts a CATEGORY_CALL high-priority notification with
 *    [NotificationCompat.Builder.setFullScreenIntent] targeting [IncomingCallActivity].
 */
object VoiceCallEnforcer {

    private const val TAG = "VoiceCallEnforcer"
    private const val CALL_CHANNEL_ID = "voice_call_enforcer_channel"
    private const val CALL_CHANNEL_NAME = "Checkmate Voice Calls"
    private const val CALL_NOTIF_BASE = 82_000

    const val PREF_VOICE_CALLS_ENABLED = "voice_calls_enabled"
    const val PREF_VOICE_CALLS_MUTED_UNTIL = "voice_calls_muted_until_ms"
    const val PREF_VOICE_CALL_PERSONA = "voice_call_persona"
    private const val PREF_RECENT_NUDGES = "voice_call_recent_nudges"

    private const val LOCAL_LOOPBACK_HOST = "127.0.0.1"
    private const val LOCAL_SHERPA_PORT = 8894
    private const val LOCAL_ELEVEN_PORT = 8892

    const val EXTRA_TRANSACTION_ID = "vc_transaction_id"
    const val EXTRA_TASK_ID = "vc_task_id"
    const val EXTRA_SUBJECT = "vc_subject"
    const val EXTRA_TOPIC = "vc_topic"
    const val EXTRA_LATE_MINUTES = "vc_late_minutes"
    const val EXTRA_TIER = "vc_tier"
    const val EXTRA_PERSONA_ID = "vc_persona_id"
    const val EXTRA_SPOKEN_TEXT = "vc_spoken_text"
    const val EXTRA_AUDIO_PATH = "vc_audio_path"
    const val EXTRA_IS_TEST = "vc_is_test"

    private val ttsClient = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .writeTimeout(3, TimeUnit.SECONDS)
        .build()

    fun isEnabled(): Boolean = CheckmatePrefs.getBoolean(PREF_VOICE_CALLS_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        CheckmatePrefs.putBoolean(PREF_VOICE_CALLS_ENABLED, enabled)
        if (!enabled) {
            VoiceCallRedialReceiver.cancelAll(context)
        }
    }

    fun getPersona(): VoicePersona =
        VoicePersona.fromId(CheckmatePrefs.getString(PREF_VOICE_CALL_PERSONA, VoicePersona.MARIN.id))

    fun setPersona(persona: VoicePersona) {
        CheckmatePrefs.putString(PREF_VOICE_CALL_PERSONA, persona.id)
    }

    fun isMuted(now: Long = System.currentTimeMillis()): Boolean =
        CheckmatePrefs.getLong(PREF_VOICE_CALLS_MUTED_UNTIL, 0L) > now

    fun remainingMuteMinutes(now: Long = System.currentTimeMillis()): Long {
        val until = CheckmatePrefs.getLong(PREF_VOICE_CALLS_MUTED_UNTIL, 0L)
        if (until <= now) return 0L
        return ((until - now) + 59_999L) / 60_000L
    }

    fun muteFor(context: Context, durationMillis: Long) {
        CheckmatePrefs.putLong(PREF_VOICE_CALLS_MUTED_UNTIL, System.currentTimeMillis() + durationMillis)
        VoiceCallRedialReceiver.cancelAll(context)
    }

    fun clearMute() {
        CheckmatePrefs.remove(PREF_VOICE_CALLS_MUTED_UNTIL)
    }

    fun canUseFullScreenIntent(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return true
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        return nm.canUseFullScreenIntent()
    }

    fun isQuietEnvironment(context: Context): Boolean {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val filter = nm.currentInterruptionFilter
        if (filter == NotificationManager.INTERRUPTION_FILTER_NONE ||
            filter == NotificationManager.INTERRUPTION_FILTER_PRIORITY ||
            filter == NotificationManager.INTERRUPTION_FILTER_ALARMS
        ) {
            return true
        }
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (am.ringerMode == AudioManager.RINGER_MODE_SILENT) {
            return true
        }
        return false
    }

    fun canPlaceCall(context: Context): Boolean {
        if (!isEnabled()) return false
        if (isMuted()) return false
        if (isQuietEnvironment(context)) return false
        return true
    }

    suspend fun dispatchOrFallback(
        context: Context,
        transactionId: String,
        task: StudyTask,
        lateMinutes: Int,
        now: Long,
        tierOverride: Int? = null
    ): PromptDispatchResult {
        if (!canPlaceCall(context)) {
            VoiceCallRedialReceiver.cancelRedial(context, transactionId)
            return InterventionNotifier.show(context, transactionId, task, lateMinutes, now)
        }
        if (!NotificationPermissionHelper.isPermissionGranted(context)) {
            Log.w(TAG, "POST_NOTIFICATIONS not granted — cannot place call for $transactionId")
            return PromptDispatchResult.UNAVAILABLE
        }

        val persona = getPersona()
        val tier = (tierOverride ?: defaultTierFor(lateMinutes)).coerceIn(1, 3)
        val topApp = detectTopAppSinceScheduledStart(context, task)
        val spokenLine = generateSpokenLine(persona, task, lateMinutes, topApp, tier)
        recordRecentNudge(spokenLine)

        // Pre-render audio to disk before ringing so Answer has 0ms start latency.
        val audioFile = synthesizeToCache(context, spokenLine, persona, transactionId)

        postIncomingCallNotification(
            context = context,
            transactionId = transactionId,
            taskId = task.id,
            subject = task.subject,
            topic = task.topic,
            lateMinutes = lateMinutes,
            tier = tier,
            persona = persona,
            spokenText = spokenLine,
            audioPath = audioFile?.absolutePath,
            isTest = false
        )
        return PromptDispatchResult.SHOWN
    }

    /** Fires a one-shot simulated incoming call from Settings to verify UI + pre-rendered audio. */
    suspend fun triggerTestCall(context: Context) {
        val persona = getPersona()
        val txId = "test_${System.currentTimeMillis()}"
        val sampleText = fallbackLine(persona, "Physics", "Gravitation PYQs", 15, null, tier = 1)
        val audioFile = synthesizeToCache(context, sampleText, persona, txId)

        val intent = buildCallActivityIntent(
            context = context,
            transactionId = txId,
            taskId = "",
            subject = "Physics",
            topic = "Gravitation PYQs (Test Call)",
            lateMinutes = 15,
            tier = 1,
            persona = persona,
            spokenText = sampleText,
            audioPath = audioFile?.absolutePath,
            isTest = true
        )
        withContext(Dispatchers.Main) {
            context.startActivity(intent)
        }
    }

    fun cancelNotification(context: Context, transactionId: String) {
        NotificationManagerCompat.from(context).cancel(callNotificationId(transactionId))
    }

    private fun defaultTierFor(lateMinutes: Int): Int = when {
        lateMinutes >= 45 -> 3
        lateMinutes >= 20 -> 2
        else -> 1
    }

    private suspend fun generateSpokenLine(
        persona: VoicePersona,
        task: StudyTask,
        lateMinutes: Int,
        topApp: String?,
        tier: Int
    ): String {
        val tasks = PlanStore.todayTasks.value
        val doneCount = tasks.count { it.state == TaskState.DONE }
        val pendingCount = tasks.count { it.state == TaskState.PENDING }
        val recent = getRecentNudges()

        val tierDirective = when (tier) {
            1 -> "Tier 1 (Playful/Warm): Light teasing nudge to put the phone down and start."
            2 -> "Tier 2 (Direct/Data-driven): Firm reminder citing exact overdue minutes and pending tasks."
            else -> "Tier 3 (Blunt reality check): Zero sugarcoating. Call out the delay directly and demand an immediate start."
        }

        val userPrompt = buildString {
            appendLine("Context:")
            appendLine("- Task: ${task.subject} — ${task.topic}")
            appendLine("- Overdue minutes: $lateMinutes")
            if (!topApp.isNullOrBlank()) appendLine("- Top distracting app right now: $topApp")
            appendLine("- Today's progress: $doneCount done, $pendingCount pending")
            appendLine("- Escalation: $tierDirective")
            if (recent.isNotEmpty()) {
                appendLine("- Do NOT repeat these recent lines: ${recent.joinToString(" | ")}")
            }
            appendLine("Respond with ONLY the spoken dialogue line.")
        }

        val llmReply = withTimeoutOrNull(8_000L) {
            LlmGateway.complete(userPrompt, persona.stylePrompt)
        }?.trim()?.removeSurrounding("\"")

        return if (!llmReply.isNullOrBlank()) {
            llmReply
        } else {
            fallbackLine(persona, task.subject, task.topic, lateMinutes, topApp, tier)
        }
    }

    private fun fallbackLine(
        persona: VoicePersona,
        subject: String,
        topic: String,
        lateMinutes: Int,
        topApp: String?,
        tier: Int
    ): String {
        val appNote = if (!topApp.isNullOrBlank()) " Close ${topApp.substringAfterLast('.')}." else ""
        return when (persona) {
            VoicePersona.MARIN -> when (tier) {
                1 -> "Hey! $subject, $topic is $lateMinutes minutes overdue.$appNote Tap Starting Now and let's go!"
                2 -> "Seriously, $lateMinutes minutes late on $topic?$appNote Drop everything and hit Starting Now."
                else -> "Enough stalling. $topic is $lateMinutes minutes behind and AIATS won't wait.$appNote Start right now."
            }
            VoicePersona.HINATA -> when (tier) {
                1 -> "Amir, $subject $topic is $lateMinutes minutes overdue.$appNote Please tap Starting Now when you're ready."
                2 -> "You're $lateMinutes minutes behind on $topic.$appNote I know you can do this — please start now."
                else -> "Amir, $lateMinutes minutes have already slipped away on $topic.$appNote Please don't delay any further, start now."
            }
        }
    }

    private suspend fun synthesizeToCache(
        context: Context,
        text: String,
        persona: VoicePersona,
        transactionId: String
    ): File? = withContext(Dispatchers.IO) {
        val ports = listOf(LOCAL_SHERPA_PORT, LOCAL_ELEVEN_PORT)
        val payload = JSONObject().apply {
            put("text", text)
            put("voice", persona.id)
            put("persona", persona.id)
        }.toString()

        for (port in ports) {
            val url = HttpUrl.Builder()
                .scheme("http")
                .host(LOCAL_LOOPBACK_HOST)
                .port(port)
                .addPathSegment("tts")
                .build()
            try {
                val req = Request.Builder()
                    .url(url)
                    .post(payload.toRequestBody("application/json".toMediaType()))
                    .build()

                ttsClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        Log.w(TAG, "Local TTS port $port returned HTTP ${resp.code}")
                        return@use
                    }
                    val contentType = resp.header("Content-Type").orEmpty().lowercase()
                    val bodyBytes = resp.body?.bytes() ?: return@use
                    if (bodyBytes.isEmpty()) return@use

                    val outFile = File(context.cacheDir, "voice_call_${transactionId.hashCode()}.wav")
                    if (contentType.contains("application/json")) {
                        val json = JSONObject(String(bodyBytes))
                        val b64 = json.optString("audio_base64", "")
                        val path = json.optString("path", "")
                        when {
                            b64.isNotBlank() -> {
                                outFile.writeBytes(Base64.decode(b64, Base64.DEFAULT))
                                return@withContext outFile
                            }
                            path.isNotBlank() && File(path).exists() -> {
                                return@withContext File(path)
                            }
                            else -> Unit
                        }
                    } else {
                        outFile.writeBytes(bodyBytes)
                        return@withContext outFile
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Local TTS port $port unreachable: ${e.message}")
            }
        }
        null
    }

    private fun postIncomingCallNotification(
        context: Context,
        transactionId: String,
        taskId: String,
        subject: String,
        topic: String,
        lateMinutes: Int,
        tier: Int,
        persona: VoicePersona,
        spokenText: String,
        audioPath: String?,
        isTest: Boolean
    ) {
        createCallChannel(context)

        val fullScreenIntent = buildCallActivityIntent(
            context, transactionId, taskId, subject, topic,
            lateMinutes, tier, persona, spokenText, audioPath, isTest
        )
        val fullScreenPi = PendingIntent.getActivity(
            context,
            callNotificationId(transactionId),
            fullScreenIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val startIntent = Intent(context, InterventionActionReceiver::class.java).apply {
            action = InterventionNotifier.ACTION_START
            putExtra(InterventionNotifier.EXTRA_TRANSACTION_ID, transactionId)
            putExtra(InterventionNotifier.EXTRA_TASK_ID, taskId)
            putExtra(InterventionNotifier.EXTRA_LATE_MINUTES, lateMinutes)
        }
        val startPi = PendingIntent.getBroadcast(
            context,
            callNotificationId(transactionId) + 1,
            startIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, CALL_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.sym_call_incoming)
            .setContentTitle("${persona.displayName} is calling…")
            .setContentText("$subject — $topic ($lateMinutes min overdue)")
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(true)
            .setFullScreenIntent(fullScreenPi, true)
            .setContentIntent(fullScreenPi)
            .addAction(0, "Answer", fullScreenPi)
            .addAction(0, "Starting Now", startPi)
            .build()

        NotificationManagerCompat.from(context).notify(callNotificationId(transactionId), notification)
        Log.d(TAG, "Posted incoming call notification for $transactionId (tier=$tier, cachedAudio=${audioPath != null})")
    }

    private fun buildCallActivityIntent(
        context: Context,
        transactionId: String,
        taskId: String,
        subject: String,
        topic: String,
        lateMinutes: Int,
        tier: Int,
        persona: VoicePersona,
        spokenText: String,
        audioPath: String?,
        isTest: Boolean
    ): Intent = Intent(context, IncomingCallActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_SINGLE_TOP or
            Intent.FLAG_ACTIVITY_CLEAR_TOP
        putExtra(EXTRA_TRANSACTION_ID, transactionId)
        putExtra(EXTRA_TASK_ID, taskId)
        putExtra(EXTRA_SUBJECT, subject)
        putExtra(EXTRA_TOPIC, topic)
        putExtra(EXTRA_LATE_MINUTES, lateMinutes)
        putExtra(EXTRA_TIER, tier)
        putExtra(EXTRA_PERSONA_ID, persona.id)
        putExtra(EXTRA_SPOKEN_TEXT, spokenText)
        putExtra(EXTRA_AUDIO_PATH, audioPath)
        putExtra(EXTRA_IS_TEST, isTest)
    }

    private fun detectTopAppSinceScheduledStart(context: Context, task: StudyTask): String? {
        val scheduled = task.scheduledStartTime?.let {
            try { LocalTime.parse(it) } catch (_: Exception) { null }
        } ?: return null

        val startMillis = scheduled.atDate(LocalDate.now())
            .atZone(ZoneId.systemDefault())
            .toInstant()
            .toEpochMilli()
        return runCatching {
            AppUsageTracker.getTopAppInRange(context, startMillis, System.currentTimeMillis())?.packageName
        }.getOrNull()
    }

    private fun getRecentNudges(): List<String> =
        CheckmatePrefs.getString(PREF_RECENT_NUDGES, "")
            ?.split("|||")
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?: emptyList()

    private fun recordRecentNudge(line: String) {
        val updated = (getRecentNudges() + line.trim()).takeLast(3)
        CheckmatePrefs.putString(PREF_RECENT_NUDGES, updated.joinToString("|||"))
    }

    private fun callNotificationId(transactionId: String): Int =
        CALL_NOTIF_BASE + (transactionId.hashCode() and 0x0FFF)

    private fun createCallChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CALL_CHANNEL_ID,
                CALL_CHANNEL_NAME,
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Full-screen AI accountability calls for overdue study tasks"
                lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
                setSound(null, null) // IncomingCallActivity manages ringtone + vibration directly
                enableVibration(false)
            }
            (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(channel)
        }
    }
}
