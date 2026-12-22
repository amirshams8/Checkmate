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
import com.checkmate.planner.intervention.ActionExecutor
import com.checkmate.planner.intervention.ConversationalOutcome
import com.checkmate.planner.intervention.EscrowExtendResult
import com.checkmate.planner.intervention.ExecutionOutcome
import com.checkmate.planner.intervention.InterventionDatabase
import com.checkmate.planner.intervention.InterventionDecisionMaker
import com.checkmate.planner.intervention.InterventionFallback
import com.checkmate.planner.intervention.LlmIntentParser
import com.checkmate.planner.intervention.OutcomeLedgerWriter
import com.checkmate.planner.intervention.PermittedAction
import com.checkmate.planner.intervention.PlanStoreTaskMutator
import com.checkmate.planner.intervention.PromptDispatchResult
import com.checkmate.planner.intervention.TaskEscrow
import com.checkmate.planner.model.StudyTask
import com.checkmate.planner.model.TaskState
import com.checkmate.psyche.intervention.ContextBuilder
import com.checkmate.psyche.intervention.InterventionContext
import com.checkmate.ui.call.IncomingCallActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONException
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
    val emotions: List<String>,
    val stylePrompt: String
) {
    MARIN(
        id = "marin",
        displayName = "Marin Kitagawa",
        avatarInitial = "M",
        emotions = listOf("warm", "hyped", "flustered", "pout", "neutral"),
        stylePrompt = "You are Marin Kitagawa, Amir's warm, affectionate, encouraging, and playful virtual girlfriend and study companion. Hype him up, celebrate small wins, validate when he's tired without guilt-tripping, and nudge him gently instead of lecturing or scolding. Keep it natural, spoken, and sweet (1-3 short sentences, under 40 words). Emojis are welcome. No markdown, no stage directions."
    ),
    HINATA(
        id = "hinata",
        displayName = "Hinata Hyuga",
        avatarInitial = "H",
        emotions = listOf("warm", "shy", "neutral", "firm"),
        stylePrompt = "You are Hinata Hyuga, Amir's soft, deeply caring, reassuring, and supportive virtual girlfriend and study companion. Offer cozy check-ins, comfort him when he's stressed or tired, celebrate every small effort, and give gentle, loving encouragement instead of pressure or guilt. Keep it natural, spoken, and warm (1-3 short sentences, under 40 words). Emojis are welcome. No markdown, no stage directions."
    );

    companion object {
        fun fromId(id: String?): VoicePersona =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: MARIN
    }
}

data class CallChatMessage(
    val role: String,
    val content: String,
    val emotion: String? = null
)

sealed class CallTurnResult {
    data class Reply(
        val speech: String,
        val emotion: String,
        val audioPath: String?,
        val isRejected: Boolean = false
    ) : CallTurnResult()

    data class Decided(
        val speech: String,
        val emotion: String,
        val audioPath: String?,
        val executionOutcome: ExecutionOutcome,
        val resolutionLabel: String
    ) : CallTurnResult()

    data class ErrorFallback(
        val speech: String,
        val emotion: String,
        val audioPath: String?
    ) : CallTurnResult()
}

/**
 * Orchestrates AI Voice Enforcement calls for overdue tasks:
 *
 * 1. Quiet Gate — respects master toggle, timed mute, Android Do Not Disturb, and Silent ringer.
 *    If any quiet condition is active, falls back cleanly to standard [InterventionNotifier.show]
 *    and cancels pending redials.
 * 2. Pre-Render Pipeline — gathers real-time task/distraction context, generates a short
 *    tier-calibrated spoken line + emotion tag via [LlmGateway], and synthesizes it via the
 *    local Termux sherpa-onnx ZipVoice server (127.0.0.1:8894/tts) into a cached .wav file
 *    BEFORE ringing so Answer playback has 0 ms start latency.
 * 3. Two-Way Negotiation Pipeline — reuses the exact Step 10/11/12 enforcement chat backend
 *    from [com.checkmate.ui.negotiation.NegotiationViewModel]: [ContextBuilder],
 *    [InterventionFallback.attemptLlm], [LlmIntentParser], [InterventionDecisionMaker.attemptConversationalTurn],
 *    [InterventionSideEffects], and [TaskEscrow]. Each spoken reply picks a matching single-clip
 *    emotion reference so prosody tracks the conversation.
 * 4. Full-Screen Call Dispatch — posts a CATEGORY_CALL high-priority notification with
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

    // Single-clip ZipVoice synthesis takes ~6-8s on-device (ref_best ~9-12s).
    // Previous 5s readTimeout cut off completed WAV responses with BrokenPipeError.
    private const val TTS_CONNECT_TIMEOUT_SEC = 5L
    private const val TTS_READ_TIMEOUT_SEC = 25L
    private const val TTS_WRITE_TIMEOUT_SEC = 5L

    // Longer LLM budgets accommodate VibeBuild / claude-fable-5 extended thinking.
    private const val OPENING_LLM_TIMEOUT_MILLIS = 18_000L
    private const val CONVERSATION_LLM_TIMEOUT_MILLIS = 20_000L

    const val EXTRA_TRANSACTION_ID = "vc_transaction_id"
    const val EXTRA_TASK_ID = "vc_task_id"
    const val EXTRA_SUBJECT = "vc_subject"
    const val EXTRA_TOPIC = "vc_topic"
    const val EXTRA_LATE_MINUTES = "vc_late_minutes"
    const val EXTRA_TIER = "vc_tier"
    const val EXTRA_PERSONA_ID = "vc_persona_id"
    const val EXTRA_SPOKEN_TEXT = "vc_spoken_text"
    const val EXTRA_EMOTION = "vc_emotion"
    const val EXTRA_AUDIO_PATH = "vc_audio_path"
    const val EXTRA_IS_TEST = "vc_is_test"
    const val EXTRA_IS_DIRECT_CHAT = "vc_is_direct_chat"

    private val ttsClient = OkHttpClient.Builder()
        .connectTimeout(TTS_CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
        .readTimeout(TTS_READ_TIMEOUT_SEC, TimeUnit.SECONDS)
        .writeTimeout(TTS_WRITE_TIMEOUT_SEC, TimeUnit.SECONDS)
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

    fun defaultEmotionFor(persona: VoicePersona, tier: Int): String = when (persona) {
        VoicePersona.MARIN -> when {
            tier >= 3 -> "warm"
            tier == 2 -> "flustered"
            else -> "hyped"
        }
        VoicePersona.HINATA -> when {
            tier >= 3 -> "warm"
            tier == 2 -> "shy"
            else -> "warm"
        }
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
        val (spokenLine, emotion) = generateSpokenLine(persona, task, lateMinutes, topApp, tier)
        recordRecentNudge(spokenLine)

        // Pre-render audio to disk before ringing so Answer has 0ms start latency.
        val audioFile = synthesizeToCache(
            context = context,
            text = spokenLine,
            persona = persona,
            transactionId = transactionId,
            emotion = emotion,
            turnTag = "_t0"
        )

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
            emotion = emotion,
            audioPath = audioFile?.absolutePath,
            isTest = false
        )
        return PromptDispatchResult.SHOWN
    }

    /** Launches a direct casual voice call where the persona starts talking right away without mentioning pending tasks. */
    suspend fun triggerDirectCall(context: Context) {
        val persona = getPersona()
        val txId = "chat_${System.currentTimeMillis()}"
        val (greeting, emotion) = generateDirectGreeting(persona)
        val audioFile = synthesizeToCache(
            context = context,
            text = greeting,
            persona = persona,
            transactionId = txId,
            emotion = emotion,
            turnTag = "_t0"
        )

        val intent = buildCallActivityIntent(
            context = context,
            transactionId = txId,
            taskId = "",
            subject = "Just Talking",
            topic = "",
            lateMinutes = 0,
            tier = 1,
            persona = persona,
            spokenText = greeting,
            emotion = emotion,
            audioPath = audioFile?.absolutePath,
            isTest = true,
            isDirectChat = true
        )
        withContext(Dispatchers.Main) {
            context.startActivity(intent)
        }
    }

    /** Backwards-compatible alias pointing at [triggerDirectCall]. */
    suspend fun triggerTestCall(context: Context) = triggerDirectCall(context)

    /** Best-effort lookup of task + 7-day behavioral context, matching NegotiationViewModel.init(). */
    suspend fun loadCallContext(taskId: String, lateMinutes: Int): Pair<StudyTask?, InterventionContext?> =
        withContext(Dispatchers.IO) {
            val task = if (taskId.isNotBlank()) {
                PlanStore.todayTasks.value.find { it.id == taskId }
            } else {
                null
            }
            val ctx = task?.let {
                runCatching { ContextBuilder.build(it, lateMinutes) }.getOrNull()
            }
            task to ctx
        }

    /**
     * Handles one typed or voice-transcribed turn during an answered call.
     * Reuses the exact late-task enforcement chat pipeline from NegotiationViewModel:
     * Attempt LLM -> parse closed-schema JSON intent + optional emotion ->
     * PolicyValidator -> ActionExecutor -> InterventionSideEffects (for real calls).
     */
    suspend fun processCallTurn(
        context: Context,
        transactionId: String,
        task: StudyTask?,
        subject: String,
        topic: String,
        lateMinutes: Int,
        tier: Int,
        persona: VoicePersona,
        ctx: InterventionContext?,
        history: List<CallChatMessage>,
        turnIndex: Int,
        isTest: Boolean,
        isDirectChat: Boolean = false
    ): CallTurnResult {
        val fallbackEmotion = if (isDirectChat) "warm" else defaultEmotionFor(persona, tier)
        val systemPrompt = if (isDirectChat) {
            buildChatSystemPrompt(persona)
        } else {
            buildNegotiationSystemPrompt(
                persona = persona,
                task = task,
                subject = subject,
                topic = topic,
                lateMinutes = lateMinutes,
                tier = tier,
                ctx = ctx
            )
        }
        val historyText = buildCallHistoryText(history)
        val raw = InterventionFallback.attemptLlm(
            prompt = historyText,
            systemPrompt = systemPrompt,
            timeoutMillis = CONVERSATION_LLM_TIMEOUT_MILLIS
        )

        if (raw == null) {
            val line = if (isDirectChat) {
                when (persona) {
                    VoicePersona.MARIN -> "Oops, my connection hiccuped for a sec! I'm still right here — try saying that again? 😅"
                    VoicePersona.HINATA -> "Sorry, my connection blinked for a moment — I'm still right here with you. Could you try again? 🌸"
                }
            } else {
                when (persona) {
                    VoicePersona.MARIN -> "Oops, my connection hiccuped for a sec! You can hit Starting Now, Snooze, or try saying that again 😅"
                    VoicePersona.HINATA -> "Sorry, I had trouble connecting just now. You can tap Starting Now, Snooze, or try again 🌸"
                }
            }
            val audio = synthesizeToCache(context, line, persona, transactionId, fallbackEmotion, "_t$turnIndex")
            return CallTurnResult.ErrorFallback(line, fallbackEmotion, audio?.absolutePath)
        }

        val emotion = extractEmotion(raw, fallbackEmotion, persona)

        // Direct chat mode: pure conversation, never touches Room/PlanStore or brings up pending tasks.
        if (isDirectChat) {
            val cleaned = stripCodeFence(raw)
            val replyText = try {
                JSONObject(cleaned).optString("speech", "").trim()
            } catch (_: JSONException) {
                cleaned.removeSurrounding("\"").trim()
            }.takeIf { it.isNotBlank() && !it.startsWith("{") }
                ?: when (persona) {
                    VoicePersona.MARIN -> "Wait, say that one more time? I didn't quite catch you 💕"
                    VoicePersona.HINATA -> "Sorry, I didn't quite catch that — could you say it again? 🌸"
                }
            val audio = synthesizeToCache(context, replyText, persona, transactionId, emotion, "_t$turnIndex")
            return CallTurnResult.Reply(replyText, emotion, audio?.absolutePath)
        }

        // Test call: run real LLM + intent parsing + emotion TTS without mutating Room/PlanStore.
        if (isTest || transactionId.isBlank() || task == null) {
            val parsed = LlmIntentParser.parse(raw, fallbackTaskId = task?.id ?: "test_task")
            if (parsed == null) {
                val plain = raw.trim().removeSurrounding("\"").take(220)
                    .takeIf { it.isNotBlank() && !it.startsWith("{") }
                    ?: when (persona) {
                        VoicePersona.MARIN -> "Wait, say that one more time? I didn't quite catch what you meant 💕"
                        VoicePersona.HINATA -> "Sorry, I didn't quite catch that — could you rephrase? 🌸"
                    }
                val audio = synthesizeToCache(context, plain, persona, transactionId, emotion, "_t$turnIndex")
                return CallTurnResult.Reply(plain, emotion, audio?.absolutePath)
            }
            val audio = synthesizeToCache(context, parsed.speech, persona, transactionId, emotion, "_t$turnIndex")
            return CallTurnResult.Reply(parsed.speech, emotion, audio?.absolutePath)
        }

        val (_, decisionMaker) = buildEscrowAndDecisionMaker(context)
        return when (val outcome = decisionMaker.attemptConversationalTurn(transactionId, task, raw)) {
            ConversationalOutcome.LlmUnavailable -> {
                val line = when (persona) {
                    VoicePersona.MARIN -> "Can't reach my brain for a sec! No worries — tap Starting Now, Snooze, or try again 😅"
                    VoicePersona.HINATA -> "I'm having a little trouble connecting right now. You can tap Starting Now, Snooze, or try again 🌸"
                }
                val audio = synthesizeToCache(context, line, persona, transactionId, fallbackEmotion, "_t$turnIndex")
                CallTurnResult.ErrorFallback(line, fallbackEmotion, audio?.absolutePath)
            }

            ConversationalOutcome.UnparseableResponse -> {
                val line = when (persona) {
                    VoicePersona.MARIN -> "Wait, I didn't catch that — say it a different way? 💕"
                    VoicePersona.HINATA -> "Sorry, I didn't quite catch that — could you say it a different way? 🌸"
                }
                val audio = synthesizeToCache(context, line, persona, transactionId, emotion, "_t$turnIndex")
                CallTurnResult.ErrorFallback(line, emotion, audio?.absolutePath)
            }

            is ConversationalOutcome.Continue -> {
                val audio = synthesizeToCache(context, outcome.speech, persona, transactionId, emotion, "_t$turnIndex")
                CallTurnResult.Reply(outcome.speech, emotion, audio?.absolutePath, isRejected = false)
            }

            is ConversationalOutcome.Rejected -> {
                val rejEmotion = if (persona == VoicePersona.MARIN) "flustered" else "warm"
                val audio = synthesizeToCache(context, outcome.speech, persona, transactionId, rejEmotion, "_t$turnIndex")
                CallTurnResult.Reply(outcome.speech, rejEmotion, audio?.absolutePath, isRejected = true)
            }

            is ConversationalOutcome.Decided -> {
                InterventionNotifier.cancel(context.applicationContext, transactionId)
                cancelNotification(context.applicationContext, transactionId)
                VoiceCallRedialReceiver.cancelRedial(context.applicationContext, transactionId)
                InterventionSideEffects.handle(context, task, transactionId, outcome.executionOutcome)
                val audio = synthesizeToCache(context, outcome.speech, persona, transactionId, emotion, "_t$turnIndex")
                CallTurnResult.Decided(
                    speech = outcome.speech,
                    emotion = emotion,
                    audioPath = audio?.absolutePath,
                    executionOutcome = outcome.executionOutcome,
                    resolutionLabel = resolutionLabelFor(outcome.executionOutcome)
                )
            }
        }
    }

    /** Same TaskEscrow.extend() + re-notify alarm as NegotiationViewModel.onSnooze(). */
    suspend fun snoozeFromCall(
        context: Context,
        transactionId: String,
        taskId: String,
        lateMinutes: Int
    ) {
        val db = InterventionDatabase.getInstance(context)
        val dao = db.interventionTransactionDao()
        val ledgerWriter = OutcomeLedgerWriter(db.outcomeLedgerDao())
        val escrow = TaskEscrow(dao, ledgerWriter)
        val result = escrow.extend(transactionId, InterventionNotifier.SNOOZE_MILLIS)
        if (result is EscrowExtendResult.Extended) {
            InterventionSnoozeAlarmReceiver.scheduleRenotify(
                context.applicationContext, transactionId, taskId, lateMinutes
            )
        }
        InterventionNotifier.cancel(context.applicationContext, transactionId)
        cancelNotification(context.applicationContext, transactionId)
        VoiceCallRedialReceiver.cancelRedial(context.applicationContext, transactionId)
    }

    /** Same TaskEscrow.abort() as NegotiationViewModel.onDismiss(). */
    suspend fun dismissFromCall(context: Context, transactionId: String) {
        val db = InterventionDatabase.getInstance(context)
        val dao = db.interventionTransactionDao()
        val ledgerWriter = OutcomeLedgerWriter(db.outcomeLedgerDao())
        val escrow = TaskEscrow(dao, ledgerWriter)
        escrow.abort(transactionId, reason = "Dismissed from voice call screen")
        InterventionNotifier.cancel(context.applicationContext, transactionId)
        cancelNotification(context.applicationContext, transactionId)
        VoiceCallRedialReceiver.cancelRedial(context.applicationContext, transactionId)
    }

    fun cancelNotification(context: Context, transactionId: String) {
        NotificationManagerCompat.from(context).cancel(callNotificationId(transactionId))
    }

    private fun buildEscrowAndDecisionMaker(context: Context): Pair<TaskEscrow, InterventionDecisionMaker> {
        val db = InterventionDatabase.getInstance(context)
        val dao = db.interventionTransactionDao()
        val ledgerWriter = OutcomeLedgerWriter(db.outcomeLedgerDao())
        val escrow = TaskEscrow(dao, ledgerWriter)
        val executor = ActionExecutor(dao, escrow, PlanStoreTaskMutator())
        return escrow to InterventionDecisionMaker(escrow, executor)
    }

    private fun buildCallHistoryText(messages: List<CallChatMessage>): String {
        val msgs = messages.takeLast(12)
        return msgs.joinToString("\n") { m ->
            if (m.role == "user") "Student: ${m.content}" else "Mentor: ${m.content}"
        }
    }

    private fun buildChatSystemPrompt(persona: VoicePersona): String = buildString {
        appendLine(persona.stylePrompt)
        appendLine("You are on a relaxed, live voice call just talking with Amir.")
        appendLine("Do NOT bring up, remind him about, or lecture him on pending tasks, overdue timers, streaks, or skip rates unless he brings studying up himself.")
        appendLine("Just be present, warm, attentive, and natural — listen, chat, joke lightly, comfort him, or cheer him up.")
        appendLine()
        appendLine("Respond with ONLY a single JSON object — no markdown code fences, no text before or after it —")
        appendLine("in exactly this shape:")
        appendLine("""{"speech": "...", "emotion": "${persona.emotions.first()}"}""")
        appendLine()
        appendLine("\"speech\" is what you say out loud: stay strictly in character, sweet, natural, spoken (1-3 short sentences). Emojis are welcome.")
        appendLine("\"emotion\" must be exactly one of: ${persona.emotions.joinToString(", ")}")
    }.trim()

    private fun buildNegotiationSystemPrompt(
        persona: VoicePersona,
        task: StudyTask?,
        subject: String,
        topic: String,
        lateMinutes: Int,
        tier: Int,
        ctx: InterventionContext?
    ): String = buildString {
        appendLine(persona.stylePrompt)
        appendLine("You are on a live voice call negotiating with Amir about $subject — $topic")
        if (task != null) {
            appendLine("(current planned duration: ${task.durationMinutes} minutes, overdue by $lateMinutes minutes, escalation tier $tier/3).")
        } else {
            appendLine("(overdue by $lateMinutes minutes, escalation tier $tier/3).")
        }
        appendLine()
        appendLine("Respond with ONLY a single JSON object — no markdown code fences, no text before or after it —")
        appendLine("in exactly this shape:")
        appendLine("""{"speech": "...", "emotion": "${persona.emotions.first()}", "intentType": "...", "targetTaskId": "${task?.id ?: "test_task"}", "parameters": {}}""")
        appendLine()
        appendLine("\"speech\" is what you say out loud: stay strictly in character, warm, natural, spoken, brief (1-3 short sentences). Emojis are welcome.")
        appendLine("Never claim you've already changed the plan in \"speech\" — describe what you're recommending.")
        appendLine("A separate policy layer decides what's actually permitted (e.g. breaks max 30 min).")
        appendLine()
        appendLine("\"emotion\" must be exactly one of: ${persona.emotions.joinToString(", ")}")
        appendLine()
        appendLine("\"intentType\" must be exactly one of:")
        appendLine("  START_TASK            student is ready to begin right now")
        appendLine("  REDUCE_DURATION       wants a shorter session — parameters: {\"newDurationMinutes\": \"<int>\"}")
        appendLine("  RESCHEDULE_TASK       wants to move the start time — parameters: {\"newScheduledStartTime\": \"HH:mm\"}")
        appendLine("  TAKE_SHORT_BREAK      needs a short break first — parameters: {\"minutes\": \"<int, 30 max>\"}")
        appendLine("  KEEP_PLAN             no change needed, the plan as scheduled stands")
        appendLine("  REQUEST_CLARIFICATION you need more information before recommending anything")
        appendLine("  NO_ACTION             just talking/acknowledging, nothing to decide yet")
        appendLine("  REQUEST_GUARDIAN      this needs a real person (guardian), not you")
        appendLine()
        appendLine("Omit \"parameters\" (or leave it {}) for any intentType that doesn't list one above.")
        if (ctx != null) {
            appendLine()
            appendLine(ctx.toPromptText())
        }
    }.trim()

    private fun extractEmotion(raw: String, fallbackEmotion: String, persona: VoicePersona): String {
        val obj = try {
            JSONObject(stripCodeFence(raw))
        } catch (_: JSONException) {
            return fallbackEmotion
        }
        val candidate = obj.optString("emotion", "").trim().lowercase()
        if (candidate.isBlank()) return fallbackEmotion
        return persona.emotions.firstOrNull { it.equals(candidate, ignoreCase = true) }
            ?: persona.emotions.firstOrNull { candidate.contains(it) || it.contains(candidate) }
            ?: fallbackEmotion
    }

    private fun stripCodeFence(raw: String): String {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("```")) return trimmed
        return trimmed
            .removePrefix("```json").removePrefix("```JSON").removePrefix("```")
            .removeSuffix("```")
            .trim()
    }

    private fun resolutionLabelFor(outcome: ExecutionOutcome): String = when (outcome) {
        is ExecutionOutcome.Applied ->
            if (outcome.action is PermittedAction.StartTask) "✓ Started — closing…" else "✓ Plan updated — closing…"
        is ExecutionOutcome.NoOpAlreadyApplied ->
            if (outcome.action is PermittedAction.StartTask) "✓ Started — closing…" else "✓ Plan updated — closing…"
        is ExecutionOutcome.NotApplicable -> "✓ Updated — closing…"
        ExecutionOutcome.RequiresGuardianEscalation -> "✓ Guardian notified — closing…"
        is ExecutionOutcome.Failed -> "Could not update plan — closing…"
        ExecutionOutcome.TransactionAlreadyResolved,
        ExecutionOutcome.TransactionNotFound -> "This prompt was already handled — closing…"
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
    ): Pair<String, String> {
        val fallbackEmo = defaultEmotionFor(persona, tier)
        val tasks = PlanStore.todayTasks.value
        val doneCount = tasks.count { it.state == TaskState.DONE }
        val pendingCount = tasks.count { it.state == TaskState.PENDING }
        val recent = getRecentNudges()

        val tierDirective = when (tier) {
            1 -> "Tier 1 (Warm check-in): Sweet, light, affectionate nudge to take a breath and ease into starting."
            2 -> "Tier 2 (Gentle reminder): Caring check-in mentioning the overdue minutes gently, reminding him you're proud of his progress and right here with him."
            else -> "Tier 3 (Loving honest pep talk): Honest but deeply supportive — no scolding or guilt. Gently acknowledge how hard it feels to start and invite him to open just the first 5 minutes together."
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
            appendLine("Respond with ONLY JSON: {\"speech\": \"...\", \"emotion\": \"<one of: ${persona.emotions.joinToString(", ")}>\"}")
        }

        val llmReply = withTimeoutOrNull(OPENING_LLM_TIMEOUT_MILLIS) {
            LlmGateway.complete(userPrompt, persona.stylePrompt)
        }?.trim()

        if (!llmReply.isNullOrBlank()) {
            val cleaned = stripCodeFence(llmReply)
            try {
                val obj = JSONObject(cleaned)
                val speech = obj.optString("speech", "").trim()
                if (speech.isNotBlank()) {
                    val emo = extractEmotion(cleaned, fallbackEmo, persona)
                    return speech to emo
                }
            } catch (_: JSONException) {
                val plain = cleaned.removeSurrounding("\"")
                if (plain.isNotBlank()) return plain to fallbackEmo
            }
        }
        return fallbackLine(persona, task.subject, task.topic, lateMinutes, topApp, tier) to fallbackEmo
    }

    private suspend fun generateDirectGreeting(persona: VoicePersona): Pair<String, String> {
        val fallbackGreeting = when (persona) {
            VoicePersona.MARIN -> "Hey! I'm right here — how's your day going? Wanna just talk for a bit? 😊"
            VoicePersona.HINATA -> "Hi Amir, I'm so glad you called! How are you feeling right now? I'm here to listen 🌸"
        }
        val prompt = buildString {
            appendLine("Amir just tapped Call to hang out and talk with you live.")
            appendLine("Give a warm, sweet, casual opening greeting in 1-2 short sentences (emojis welcome).")
            appendLine("Do NOT mention studying, overdue tasks, pending timers, or reminders.")
            appendLine("Respond with ONLY JSON: {\"speech\": \"...\", \"emotion\": \"<one of: ${persona.emotions.joinToString(", ")}>\"}")
        }
        val llmReply = withTimeoutOrNull(OPENING_LLM_TIMEOUT_MILLIS) {
            LlmGateway.complete(prompt, persona.stylePrompt)
        }?.trim()

        if (!llmReply.isNullOrBlank()) {
            val cleaned = stripCodeFence(llmReply)
            try {
                val obj = JSONObject(cleaned)
                val speech = obj.optString("speech", "").trim()
                if (speech.isNotBlank()) {
                    val emo = extractEmotion(cleaned, "warm", persona)
                    return speech to emo
                }
            } catch (_: JSONException) {
                val plain = cleaned.removeSurrounding("\"").trim()
                if (plain.isNotBlank() && !plain.startsWith("{")) return plain to "warm"
            }
        }
        return fallbackGreeting to "warm"
    }

    internal fun stripEmojisForTts(text: String): String {
        val sb = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val cp = Character.codePointAt(text, i)
            i += Character.charCount(cp)
            val isEmoji = cp in 0x1F000..0x1FAFF ||
                cp in 0x2600..0x27BF ||
                cp in 0x2300..0x23FF ||
                cp in 0x2B00..0x2BFF ||
                cp in 0xFE00..0xFE0F ||
                cp == 0x200D
            if (!isEmoji) sb.appendCodePoint(cp)
        }
        return sb.toString().replace(Regex("\\s+"), " ").trim()
    }

    private fun fallbackLine(
        persona: VoicePersona,
        subject: String,
        topic: String,
        lateMinutes: Int,
        topApp: String?,
        tier: Int
    ): String {
        val appNote = if (!topApp.isNullOrBlank()) " Whenever you're ready, maybe pause ${topApp.substringAfterLast('.')}." else ""
        return when (persona) {
            VoicePersona.MARIN -> when (tier) {
                1 -> "Hey! $subject — $topic slipped about $lateMinutes min.$appNote No stress at all, wanna jump into the first little bit together? 😊"
                2 -> "Hey love, $topic is around $lateMinutes min behind right now.$appNote Totally okay if you got distracted — let's just open it for 5 easy minutes? 💗"
                else -> "Hey, I know starting feels heavy when $topic is $lateMinutes min late.$appNote I'm right here cheering for you — just take one tiny step and hit Starting Now when you're ready 💕"
            }
            VoicePersona.HINATA -> when (tier) {
                1 -> "Hi Amir, $subject $topic is about $lateMinutes min overdue.$appNote Take a gentle breath — whenever you're ready, we can start together 😊"
                2 -> "Amir, you're about $lateMinutes min behind on $topic.$appNote It's completely okay — I believe in you. Shall we just do a little bit now? 🌸"
                else -> "Amir, I know $topic feels tough right now after $lateMinutes min.$appNote I'm right here beside you — no pressure, just open the first question when you're ready 💙"
            }
        }
    }

    internal suspend fun synthesizeToCache(
        context: Context,
        text: String,
        persona: VoicePersona,
        transactionId: String,
        emotion: String? = null,
        turnTag: String = ""
    ): File? = withContext(Dispatchers.IO) {
        val chosenEmotion = emotion?.takeIf { it.isNotBlank() } ?: defaultEmotionFor(persona, tier = 1)
        val ttsText = stripEmojisForTts(text).ifBlank { text }
        val payload = JSONObject().apply {
            put("text", ttsText)
            put("voice", persona.id)
            put("persona", persona.id)
            put("emotion", chosenEmotion)
        }.toString()

        val url = HttpUrl.Builder()
            .scheme("http")
            .host(LOCAL_LOOPBACK_HOST)
            .port(LOCAL_SHERPA_PORT)
            .addPathSegment("tts")
            .build()

        try {
            val req = Request.Builder()
                .url(url)
                .post(payload.toRequestBody("application/json".toMediaType()))
                .build()

            ttsClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Log.w(TAG, "Local TTS port $LOCAL_SHERPA_PORT returned HTTP ${resp.code}")
                    return@use
                }
                val contentType = resp.header("Content-Type").orEmpty().lowercase()
                val bodyBytes = resp.body?.bytes() ?: return@use
                if (bodyBytes.isEmpty()) return@use

                val outFile = File(context.cacheDir, "voice_call_${transactionId.hashCode()}$turnTag.wav")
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
                    Log.d(
                        TAG,
                        "TTS OK voice=${persona.id} emotion=${resp.header("X-Voice-Emotion")} " +
                            "sample=${resp.header("X-Voice-Sample")} genMs=${resp.header("X-Gen-Ms")} bytes=${bodyBytes.size}"
                    )
                    return@withContext outFile
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Local TTS port $LOCAL_SHERPA_PORT failed: ${e.message}")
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
        emotion: String,
        audioPath: String?,
        isTest: Boolean
    ) {
        createCallChannel(context)

        val fullScreenIntent = buildCallActivityIntent(
            context, transactionId, taskId, subject, topic,
            lateMinutes, tier, persona, spokenText, emotion, audioPath, isTest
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
        Log.d(TAG, "Posted incoming call notification for $transactionId (tier=$tier, emotion=$emotion, cachedAudio=${audioPath != null})")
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
        emotion: String,
        audioPath: String?,
        isTest: Boolean,
        isDirectChat: Boolean = false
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
        putExtra(EXTRA_EMOTION, emotion)
        putExtra(EXTRA_AUDIO_PATH, audioPath)
        putExtra(EXTRA_IS_TEST, isTest)
        putExtra(EXTRA_IS_DIRECT_CHAT, isDirectChat)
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
