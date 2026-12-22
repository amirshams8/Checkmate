package com.checkmate.ui.call

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.checkmate.core.stt.CheckmateSTT
import com.checkmate.core.tts.CheckmateTTS
import com.checkmate.planner.model.StudyTask
import com.checkmate.psyche.intervention.InterventionContext
import com.checkmate.service.CallChatMessage
import com.checkmate.service.CallTurnResult
import com.checkmate.service.InterventionActionReceiver
import com.checkmate.service.InterventionNotifier
import com.checkmate.service.VoiceCallEnforcer
import com.checkmate.service.VoiceCallRedialReceiver
import com.checkmate.service.VoicePersona
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File

/**
 * Full-screen two-way incoming call UI for AI Voice Enforcement (Marin Kitagawa / Hinata Hyuga).
 * Built with plain Android views so it launches instantly over the lock screen without Compose
 * cold-start latency.
 *
 * - Ringing: Answer / Decline (2m redial) / Mute 1h.
 * - Answered: Plays pre-rendered opening .wav over USAGE_MEDIA (loudspeaker) and unlocks a
 *   two-way negotiation chat reusing the exact late-task enforcement backend from
 *   [com.checkmate.ui.negotiation.NegotiationViewModel] (typed replies, quick-reply chips,
 *   optional CheckmateSTT mic input, Starting Now / Snooze 5m / End Call).
 */
class IncomingCallActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private val activityScope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    private var ringtone: Ringtone? = null
    private var vibrator: Vibrator? = null
    private var mediaPlayer: MediaPlayer? = null
    private var stt: CheckmateSTT? = null

    private var transactionId: String = ""
    private var taskId: String = ""
    private var subject: String = "Study Task"
    private var topic: String = "Overdue session"
    private var lateMinutes: Int = 0
    private var tier: Int = 1
    private var persona: VoicePersona = VoicePersona.MARIN
    private var spokenText: String = ""
    private var openingEmotion: String = "warm"
    private var audioPath: String? = null
    private var isTest: Boolean = false
    private var isDirectChat: Boolean = false

    private var task: StudyTask? = null
    private var interventionCtx: InterventionContext? = null
    private val messages = mutableListOf<CallChatMessage>()
    private val tempAudioFiles = mutableListOf<File>()
    private var turnCounter = 0

    private var answered = false
    private var resolved = false
    private var isSending = false
    private var isListening = false

    private lateinit var avatarView: TextView
    private lateinit var headerBlock: LinearLayout
    private lateinit var statusLabel: TextView
    private lateinit var contextChipsRow: LinearLayout
    private lateinit var chatScroll: ScrollView
    private lateinit var chatContainer: LinearLayout
    private lateinit var sttErrorLabel: TextView
    private lateinit var ringSpacer: View
    private lateinit var ringingControls: LinearLayout
    private lateinit var activeControls: LinearLayout
    private lateinit var replyInput: EditText
    private lateinit var sendBtn: Button
    private var micBtn: Button? = null
    private val quickChipButtons = mutableListOf<Button>()

    private val autoTimeoutRunnable = Runnable {
        if (!answered && !resolved) {
            Log.d(TAG, "Call unanswered after 30s — scheduling 2-min redial")
            scheduleRedialAndFinish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setFinishOnTouchOutside(false)

        transactionId = intent.getStringExtra(VoiceCallEnforcer.EXTRA_TRANSACTION_ID).orEmpty()
        taskId = intent.getStringExtra(VoiceCallEnforcer.EXTRA_TASK_ID).orEmpty()
        subject = intent.getStringExtra(VoiceCallEnforcer.EXTRA_SUBJECT) ?: "Study Task"
        topic = intent.getStringExtra(VoiceCallEnforcer.EXTRA_TOPIC) ?: "Overdue session"
        lateMinutes = intent.getIntExtra(VoiceCallEnforcer.EXTRA_LATE_MINUTES, 0)
        tier = intent.getIntExtra(VoiceCallEnforcer.EXTRA_TIER, 1)
        persona = VoicePersona.fromId(intent.getStringExtra(VoiceCallEnforcer.EXTRA_PERSONA_ID))
        spokenText = intent.getStringExtra(VoiceCallEnforcer.EXTRA_SPOKEN_TEXT).orEmpty()
        openingEmotion = intent.getStringExtra(VoiceCallEnforcer.EXTRA_EMOTION)
            ?.takeIf { it.isNotBlank() }
            ?: VoiceCallEnforcer.defaultEmotionFor(persona, tier)
        audioPath = intent.getStringExtra(VoiceCallEnforcer.EXTRA_AUDIO_PATH)
        audioPath?.let { File(it) }?.let { if (it.exists()) tempAudioFiles.add(it) }
        isTest = intent.getBooleanExtra(VoiceCallEnforcer.EXTRA_IS_TEST, false)
        isDirectChat = intent.getBooleanExtra(VoiceCallEnforcer.EXTRA_IS_DIRECT_CHAT, false)

        stt = CheckmateSTT(applicationContext)
        buildUi()
        observeStt()
        if (isDirectChat) {
            onAnswer(ringSpacer)
        } else {
            loadContextAsync()
            startRinging()
            handler.postDelayed(autoTimeoutRunnable, RING_TIMEOUT_MILLIS)
        }
    }

    private fun observeStt() {
        val instance = stt ?: return
        activityScope.launch {
            instance.state.collect { s ->
                isListening = s.isListening
                micBtn?.let { btn ->
                    btn.text = if (s.isListening) "Stop" else "Mic"
                    btn.background = pillDrawable(if (s.isListening) "#FFDC2626" else "#FF1E2330")
                }
                if (!s.error.isNullOrBlank() && answered) {
                    sttErrorLabel.text = s.error
                    sttErrorLabel.visibility = View.VISIBLE
                } else {
                    sttErrorLabel.visibility = View.GONE
                }
                val finalText = s.finalText
                if (!finalText.isNullOrBlank() && answered && !resolved) {
                    instance.consumeFinalText()
                    sendMessage(finalText)
                }
            }
        }
    }

    private fun loadContextAsync() {
        activityScope.launch {
            val (loadedTask, ctx) = VoiceCallEnforcer.loadCallContext(taskId, lateMinutes)
            task = loadedTask
            interventionCtx = ctx
            if (ctx != null) {
                populateContextChips(ctx)
            }
        }
    }

    private fun populateContextChips(ctx: InterventionContext) {
        contextChipsRow.removeAllViews()
        var added = false
        if (ctx.recentSkipRatePercent > 0) {
            contextChipsRow.addView(chipBadge("Skip rate ${ctx.recentSkipRatePercent}%", "#FFF59E0B", "#26F59E0B"))
            added = true
        }
        if (ctx.streakDays > 0) {
            contextChipsRow.addView(chipBadge("Streak ${ctx.streakDays}d", "#FF4ADE80", "#264ADE80"))
            added = true
        }
        if (answered && added) {
            contextChipsRow.visibility = View.VISIBLE
        }
    }

    private fun buildUi() {
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val accentHex = if (persona == VoicePersona.MARIN) "#FFFF6B9D" else "#FF7C9CFF"
        val avatarBgHex = if (persona == VoicePersona.MARIN) "#FF2A1F3D" else "#FF1C2742"

        val basePadH = dp(18)
        val basePadTop = dp(20)
        val basePadBottom = dp(16)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.parseColor("#FF0B0D12"))
            setPadding(basePadH, basePadTop, basePadH, basePadBottom)
        }

        // Handle status bar, nav bar, and soft keyboard (IME) insets cleanly on Android 15 / ColorOS.
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(
                basePadH + bars.left,
                basePadTop + bars.top,
                basePadH + bars.right,
                basePadBottom + bars.bottom
            )
            if (answered) {
                chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
            }
            insets
        }

        // ── Header (expansive when ringing, compact when answered) ──
        headerBlock = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(24)
            }
        }

        val tierBadge = TextView(this).apply {
            text = when {
                isDirectChat -> "VOICE CALL • LIVE"
                isTest -> "TEST CALL • TIER $tier"
                else -> "INCOMING CHECKMATE CALL • TIER $tier"
            }
            textSize = 11f
            setTextColor(Color.parseColor("#FF8E95A5"))
            letterSpacing = 0.14f
            gravity = Gravity.CENTER
        }
        headerBlock.addView(tierBadge)

        avatarView = TextView(this).apply {
            text = persona.avatarInitial
            textSize = 42f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor(avatarBgHex))
                setStroke(dp(3), Color.parseColor(accentHex))
            }
            layoutParams = LinearLayout.LayoutParams(dp(104), dp(104)).apply {
                topMargin = dp(24)
                bottomMargin = dp(16)
            }
        }
        headerBlock.addView(avatarView)

        headerBlock.addView(TextView(this).apply {
            text = persona.displayName
            textSize = 26f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        })

        headerBlock.addView(TextView(this).apply {
            text = if (isDirectChat) "Just talking" else "$subject — $topic"
            textSize = 14f
            setTextColor(Color.parseColor("#FFD0D5E0"))
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, dp(2))
        })

        statusLabel = TextView(this).apply {
            text = if (isDirectChat) "Connected • Speaking…" else "$lateMinutes min overdue • Ringing…"
            textSize = 13f
            setTextColor(Color.parseColor("#FF4ADE80"))
            gravity = Gravity.CENTER
            setPadding(0, dp(2), 0, dp(8))
        }
        headerBlock.addView(statusLabel)

        contextChipsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(8)
            }
        }
        headerBlock.addView(contextChipsRow)
        root.addView(headerBlock)

        // ── Two-Way Scrollable Chat Transcript (visible once answered) ──
        chatScroll = ScrollView(this).apply {
            visibility = View.GONE
            isFillViewport = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            ).apply {
                topMargin = dp(6)
                bottomMargin = dp(8)
            }
        }
        chatContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(8))
        }
        chatScroll.addView(chatContainer)
        root.addView(chatScroll)

        // Spacer pushed into layout while ringing so controls stay anchored at bottom.
        ringSpacer = View(this).apply {
            tag = "ring_spacer"
            layoutParams = LinearLayout.LayoutParams(0, 0, 1f)
        }
        root.addView(ringSpacer)

        // ── Ringing Controls (Answer / Decline / Mute 1h) ──
        ringingControls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val answerDeclineRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val declineBtn = pillButton("Decline", "#FFDC2626", Color.WHITE, dp(56)).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(56), 1f).apply { rightMargin = dp(10) }
            setOnClickListener { scheduleRedialAndFinish() }
        }
        val answerBtn = pillButton("Answer", "#FF16A34A", Color.WHITE, dp(56)).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(56), 1f).apply { leftMargin = dp(10) }
            setOnClickListener { onAnswer(ringSpacer) }
        }
        answerDeclineRow.addView(declineBtn)
        answerDeclineRow.addView(answerBtn)
        ringingControls.addView(answerDeclineRow)

        val muteBtn = pillButton("Mute Calls for 1 Hour", "#FF1E2330", Color.parseColor("#FFB0B6C4"), dp(46)).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(46)
            ).apply { topMargin = dp(14) }
            setOnClickListener { onMuteOneHour() }
        }
        ringingControls.addView(muteBtn)
        root.addView(ringingControls)

        // ── Active Two-Way Call Controls ──
        activeControls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        sttErrorLabel = TextView(this).apply {
            textSize = 11f
            setTextColor(Color.parseColor("#FFF87171"))
            visibility = View.GONE
            setPadding(dp(4), 0, dp(4), dp(4))
        }
        activeControls.addView(sttErrorLabel)

        // Action row (mirrors NegotiationScreen: Start / Snooze 5m / End Call)
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        if (isDirectChat) {
            val endCallBtn = pillButton("End Call", "#FF2A2F3D", Color.parseColor("#FFFCA5A5"), dp(40), textSp = 13f).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(40))
                setOnClickListener { onEndCall() }
            }
            actionRow.addView(endCallBtn)
        } else {
            val startNowBtn = pillButton("Starting Now", "#FF16A34A", Color.WHITE, dp(40), textSp = 13f).apply {
                layoutParams = LinearLayout.LayoutParams(0, dp(40), 1.3f).apply { rightMargin = dp(6) }
                setOnClickListener { onStartingNow() }
            }
            val snoozeBtn = pillButton("Snooze 5m", "#FF1E2330", Color.parseColor("#FFE5E7EB"), dp(40), textSp = 13f).apply {
                layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f).apply {
                    leftMargin = dp(3)
                    rightMargin = dp(3)
                }
                setOnClickListener { onSnooze5m() }
            }
            val endCallBtn = pillButton("End Call", "#FF2A2F3D", Color.parseColor("#FFFCA5A5"), dp(40), textSp = 13f).apply {
                layoutParams = LinearLayout.LayoutParams(0, dp(40), 0.9f).apply { leftMargin = dp(6) }
                setOnClickListener { onEndCall() }
            }
            actionRow.addView(startNowBtn)
            actionRow.addView(snoozeBtn)
            actionRow.addView(endCallBtn)
        }
        activeControls.addView(actionRow)

        // Quick-reply chips for instant one-tap negotiation
        val quickScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        val quickRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val quickReplies = if (isDirectChat) {
            listOf(
                "Just want to talk",
                "Feeling tired",
                "Need a pep talk",
                "Cheer me up"
            )
        } else {
            listOf(
                "Opening it now",
                "Give me 5 min",
                "Reduce to 30 min",
                "I'm stuck on a concept"
            )
        }
        quickReplies.forEach { chipText ->
            val chip = Button(this).apply {
                text = chipText
                textSize = 12f
                isAllCaps = false
                setTextColor(Color.parseColor("#FFD0D5E0"))
                setPadding(dp(12), dp(6), dp(12), dp(6))
                background = GradientDrawable().apply {
                    cornerRadius = dp(16).toFloat()
                    setColor(Color.parseColor("#FF161A24"))
                    setStroke(dp(1), Color.parseColor("#FF2A3142"))
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    dp(34)
                ).apply { rightMargin = dp(8) }
                setOnClickListener {
                    if (!isSending && !resolved) {
                        sendMessage(chipText)
                    }
                }
            }
            quickChipButtons.add(chip)
            quickRow.addView(chip)
        }
        quickScroll.addView(quickRow)
        activeControls.addView(quickScroll)

        // Reply composer row (EditText + optional Mic + Send)
        val composerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        replyInput = EditText(this).apply {
            hint = "Type or say your reply…"
            setHintTextColor(Color.parseColor("#FF6B7280"))
            setTextColor(Color.WHITE)
            textSize = 14f
            maxLines = 3
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_SEND
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(20).toFloat()
                setColor(Color.parseColor("#FF161A24"))
                setStroke(dp(1), Color.parseColor("#FF334155"))
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(8)
            }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    triggerSendFromInput()
                    true
                } else {
                    false
                }
            }
        }
        composerRow.addView(replyInput)

        if (stt?.isAvailable() == true) {
            val btn = pillButton("Mic", "#FF1E2330", Color.parseColor("#FF4ADE80"), dp(44), textSp = 12f).apply {
                layoutParams = LinearLayout.LayoutParams(dp(58), dp(44)).apply { rightMargin = dp(6) }
                setOnClickListener {
                    if (resolved || isSending) return@setOnClickListener
                    if (isListening) stt?.stopListening() else stt?.startListening()
                }
            }
            micBtn = btn
            composerRow.addView(btn)
        }

        sendBtn = pillButton("Send", "#FF16A34A", Color.WHITE, dp(44), textSp = 13f).apply {
            layoutParams = LinearLayout.LayoutParams(dp(66), dp(44))
            setOnClickListener { triggerSendFromInput() }
        }
        composerRow.addView(sendBtn)
        activeControls.addView(composerRow)
        root.addView(activeControls)

        setContentView(root)
    }

    private fun triggerSendFromInput() {
        val text = replyInput.text?.toString()?.trim().orEmpty()
        if (text.isBlank() || isSending || resolved) return
        replyInput.setText("")
        hideKeyboard()
        sendMessage(text)
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(replyInput.windowToken, 0)
    }

    private fun onAnswer(ringSpacer: View) {
        if (answered) return
        answered = true
        stopRinging()
        VoiceCallEnforcer.cancelNotification(this, transactionId)

        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()

        // Compact header so two-way chat + soft keyboard have comfortable space.
        (headerBlock.layoutParams as? LinearLayout.LayoutParams)?.apply {
            topMargin = dp(4)
            headerBlock.layoutParams = this
        }
        (avatarView.layoutParams as? LinearLayout.LayoutParams)?.apply {
            width = dp(52)
            height = dp(52)
            topMargin = dp(8)
            bottomMargin = dp(6)
            avatarView.layoutParams = this
        }
        avatarView.textSize = 22f
        if (contextChipsRow.childCount > 0) {
            contextChipsRow.visibility = View.VISIBLE
        }

        ringSpacer.visibility = View.GONE
        ringingControls.visibility = View.GONE
        chatScroll.visibility = View.VISIBLE
        activeControls.visibility = View.VISIBLE

        // Seed opening persona turn into history & transcript.
        if (spokenText.isNotBlank()) {
            messages.add(CallChatMessage(role = "assistant", content = spokenText, emotion = openingEmotion))
            addChatBubble(role = "assistant", text = spokenText, emotion = openingEmotion, audioFilePath = audioPath)
        }

        statusLabel.text = "Connected • Speaking…"
        playAudioOrFallback(audioPath, spokenText, onDone = {
            if (!resolved && !isSending) {
                statusLabel.text = "Connected • Reply below"
            }
        })
    }

    private fun sendMessage(userText: String) {
        if (isSending || resolved) return
        stt?.stopListening()
        stopAudio()

        messages.add(CallChatMessage(role = "user", content = userText))
        addChatBubble(role = "user", text = userText, emotion = null, audioFilePath = null)
        setSendingUi(true)
        statusLabel.text = "Thinking & rendering voice…"

        val turnIndex = ++turnCounter
        val historySnapshot = messages.toList()

        activityScope.launch {
            val result = VoiceCallEnforcer.processCallTurn(
                context = applicationContext,
                transactionId = transactionId,
                task = task,
                subject = subject,
                topic = topic,
                lateMinutes = lateMinutes,
                tier = tier,
                persona = persona,
                ctx = interventionCtx,
                history = historySnapshot,
                turnIndex = turnIndex,
                isTest = isTest,
                isDirectChat = isDirectChat
            )

            setSendingUi(false)
            when (result) {
                is CallTurnResult.Reply -> {
                    messages.add(CallChatMessage(role = "assistant", content = result.speech, emotion = result.emotion))
                    result.audioPath?.let { File(it) }?.let { if (it.exists()) tempAudioFiles.add(it) }
                    addChatBubble("assistant", result.speech, result.emotion, result.audioPath)
                    statusLabel.text = "Connected • Speaking…"
                    playAudioOrFallback(result.audioPath, result.speech) {
                        if (!resolved && !isSending) {
                            statusLabel.text = "Connected • Reply below"
                        }
                    }
                }

                is CallTurnResult.ErrorFallback -> {
                    messages.add(CallChatMessage(role = "assistant", content = result.speech, emotion = result.emotion))
                    result.audioPath?.let { File(it) }?.let { if (it.exists()) tempAudioFiles.add(it) }
                    addChatBubble("assistant", result.speech, result.emotion, result.audioPath)
                    statusLabel.text = "Connected • Fallback reply"
                    playAudioOrFallback(result.audioPath, result.speech) {
                        if (!resolved && !isSending) {
                            statusLabel.text = "Connected • Reply below"
                        }
                    }
                }

                is CallTurnResult.Decided -> {
                    resolved = true
                    messages.add(CallChatMessage(role = "assistant", content = result.speech, emotion = result.emotion))
                    result.audioPath?.let { File(it) }?.let { if (it.exists()) tempAudioFiles.add(it) }
                    addChatBubble("assistant", result.speech, result.emotion, result.audioPath)
                    statusLabel.text = result.resolutionLabel
                    setComposerEnabled(false)

                    val safetyFinish = Runnable { if (!isFinishing) finish() }
                    handler.postDelayed(safetyFinish, 12_000L)
                    playAudioOrFallback(result.audioPath, result.speech) {
                        handler.removeCallbacks(safetyFinish)
                        handler.postDelayed({ if (!isFinishing) finish() }, 1200L)
                    }
                }
            }
        }
    }

    private fun setSendingUi(sending: Boolean) {
        isSending = sending
        sendBtn.isEnabled = !sending && !resolved
        sendBtn.alpha = if (sendBtn.isEnabled) 1f else 0.5f
        micBtn?.isEnabled = !sending && !resolved
        micBtn?.alpha = if (!sending && !resolved) 1f else 0.5f
        quickChipButtons.forEach {
            it.isEnabled = !sending && !resolved
            it.alpha = if (it.isEnabled) 1f else 0.5f
        }
    }

    private fun setComposerEnabled(enabled: Boolean) {
        replyInput.isEnabled = enabled
        sendBtn.isEnabled = enabled
        sendBtn.alpha = if (enabled) 1f else 0.5f
        micBtn?.isEnabled = enabled
        micBtn?.alpha = if (enabled) 1f else 0.5f
        quickChipButtons.forEach {
            it.isEnabled = enabled
            it.alpha = if (enabled) 1f else 0.5f
        }
    }

    private fun addChatBubble(role: String, text: String, emotion: String?, audioFilePath: String?) {
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val isUser = role == "user"
        val personaAccent = if (persona == VoicePersona.MARIN) "#FFFF6B9D" else "#FF7C9CFF"

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = if (isUser) Gravity.END else Gravity.START
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(8)
            }
        }

        val bubble = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                cornerRadii = if (isUser) {
                    floatArrayOf(dp(14).toFloat(), dp(14).toFloat(), dp(4).toFloat(), dp(4).toFloat(),
                        dp(14).toFloat(), dp(14).toFloat(), dp(14).toFloat(), dp(14).toFloat())
                } else {
                    floatArrayOf(dp(4).toFloat(), dp(4).toFloat(), dp(14).toFloat(), dp(14).toFloat(),
                        dp(14).toFloat(), dp(14).toFloat(), dp(14).toFloat(), dp(14).toFloat())
                }
                setColor(Color.parseColor(if (isUser) "#FF142A20" else "#FF161A24"))
                setStroke(dp(1), Color.parseColor(if (isUser) "#664ADE80" else "#FF2A3142"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                if (isUser) leftMargin = dp(48) else rightMargin = dp(32)
            }
        }

        if (!isUser && !emotion.isNullOrBlank()) {
            val metaRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 0, 0, dp(3))
            }
            metaRow.addView(TextView(this).apply {
                this.text = "${persona.displayName.substringBefore(' ')} • $emotion"
                textSize = 10.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor(personaAccent))
            })
            if (!audioFilePath.isNullOrBlank() && File(audioFilePath).exists()) {
                metaRow.addView(TextView(this).apply {
                    this.text = "  • Tap to replay"
                    textSize = 10f
                    setTextColor(Color.parseColor("#FF8E95A5"))
                })
                bubble.setOnClickListener {
                    playAudioOrFallback(audioFilePath, text) {}
                }
            }
            bubble.addView(metaRow)
        }

        bubble.addView(TextView(this).apply {
            this.text = text
            textSize = 14f
            setTextColor(Color.parseColor("#FFE5E7EB"))
            setLineSpacing(dp(2).toFloat(), 1.0f)
        })

        row.addView(bubble)
        chatContainer.addView(row)
        chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun chipBadge(label: String, fgHex: String, bgHex: String): TextView {
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        return TextView(this).apply {
            text = label
            textSize = 11f
            setTextColor(Color.parseColor(fgHex))
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor(bgHex))
                setStroke(dp(1), Color.parseColor(fgHex))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                leftMargin = dp(4)
                rightMargin = dp(4)
            }
        }
    }

    private fun pillDrawable(bgHex: String): GradientDrawable {
        val d = resources.displayMetrics.density
        return GradientDrawable().apply {
            cornerRadius = 24 * d
            setColor(Color.parseColor(bgHex))
        }
    }

    private fun pillButton(
        label: String,
        bgHex: String,
        textColor: Int,
        heightPx: Int,
        textSp: Float = 15f
    ): Button = Button(this).apply {
        text = label
        textSize = textSp
        isAllCaps = false
        minHeight = heightPx
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(textColor)
        setPadding(0, 0, 0, 0)
        background = pillDrawable(bgHex)
    }

    private fun startRinging() {
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ringtone = RingtoneManager.getRingtone(this, uri)?.apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    isLooping = true
                }
                audioAttributes = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                play()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Ringtone play failed: ${e.message}")
        }

        try {
            vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            val pattern = longArrayOf(0, 600, 900)
            vibrator?.vibrate(VibrationEffect.createWaveform(pattern, 0))
        } catch (e: Exception) {
            Log.w(TAG, "Vibration failed: ${e.message}")
        }
    }

    private fun stopRinging() {
        handler.removeCallbacks(autoTimeoutRunnable)
        runCatching { ringtone?.stop() }
        ringtone = null
        runCatching { vibrator?.cancel() }
        vibrator = null
    }

    private fun playAudioOrFallback(path: String?, fallbackText: String, onDone: () -> Unit) {
        stopAudio()
        val file = path?.let { File(it) }
        if (file != null && file.exists() && file.length() > 0L) {
            try {
                mediaPlayer = MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    setDataSource(file.absolutePath)
                    setOnCompletionListener {
                        stopAudio()
                        onDone()
                    }
                    setOnErrorListener { _, what, extra ->
                        Log.w(TAG, "MediaPlayer error ($what, $extra) — falling back to CheckmateTTS")
                        stopAudio()
                        val clean = VoiceCallEnforcer.stripEmojisForTts(fallbackText); if (clean.isNotBlank()) CheckmateTTS.speak(this@IncomingCallActivity, clean)
                        onDone()
                        true
                    }
                    prepare()
                    start()
                }
                return
            } catch (e: Exception) {
                Log.w(TAG, "MediaPlayer failed on cached wav, falling back to TTS: ${e.message}")
                stopAudio()
            }
        }
        // Fallback if local Termux voice bridge was offline or timed out
        val cleanFallback = VoiceCallEnforcer.stripEmojisForTts(fallbackText)
        if (cleanFallback.isNotBlank()) {
            CheckmateTTS.speak(this, cleanFallback)
        }
        onDone()
    }

    private fun onStartingNow() {
        resolved = true
        stt?.stopListening()
        stopRinging()
        stopAudio()
        VoiceCallEnforcer.cancelNotification(this, transactionId)
        VoiceCallRedialReceiver.cancelRedial(this, transactionId)

        if (!isTest && transactionId.isNotBlank() && taskId.isNotBlank()) {
            val startIntent = Intent(this, InterventionActionReceiver::class.java).apply {
                action = InterventionNotifier.ACTION_START
                putExtra(InterventionNotifier.EXTRA_TRANSACTION_ID, transactionId)
                putExtra(InterventionNotifier.EXTRA_TASK_ID, taskId)
                putExtra(InterventionNotifier.EXTRA_LATE_MINUTES, lateMinutes)
            }
            sendBroadcast(startIntent)
        }
        finish()
    }

    private fun onSnooze5m() {
        if (resolved) return
        resolved = true
        stt?.stopListening()
        stopRinging()
        stopAudio()
        statusLabel.text = "Snoozed 5 minutes — closing…"
        setComposerEnabled(false)

        if (isTest || transactionId.isBlank() || taskId.isBlank()) {
            handler.postDelayed({ if (!isFinishing) finish() }, 600L)
            return
        }
        activityScope.launch {
            runCatching {
                VoiceCallEnforcer.snoozeFromCall(applicationContext, transactionId, taskId, lateMinutes)
            }.onFailure {
                Log.e(TAG, "Snooze failed for $transactionId", it)
            }
            finish()
        }
    }

    private fun onEndCall() {
        if (isTest) {
            resolved = true
            finish()
        } else {
            scheduleRedialAndFinish()
        }
    }

    private fun onMuteOneHour() {
        resolved = true
        stt?.stopListening()
        stopRinging()
        stopAudio()
        VoiceCallEnforcer.cancelNotification(this, transactionId)
        VoiceCallEnforcer.muteFor(this, 60 * 60_000L)
        finish()
    }

    private fun scheduleRedialAndFinish() {
        resolved = true
        stt?.stopListening()
        stopRinging()
        stopAudio()
        VoiceCallEnforcer.cancelNotification(this, transactionId)

        if (!isTest && transactionId.isNotBlank() && taskId.isNotBlank()) {
            val nextTier = (tier + 1).coerceAtMost(3)
            VoiceCallRedialReceiver.scheduleRedial(
                context = this,
                transactionId = transactionId,
                taskId = taskId,
                lateMinutes = lateMinutes,
                nextTier = nextTier
            )
        }
        finish()
    }

    private fun stopAudio() {
        runCatching {
            mediaPlayer?.stop()
        }
        runCatching {
            mediaPlayer?.release()
        }
        mediaPlayer = null
    }

    @Deprecated("Back acts as Decline during ringing or End Call during active call")
    override fun onBackPressed() {
        onEndCall()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        stt?.stopListening()
        activityScope.cancel()
        stopRinging()
        stopAudio()
        tempAudioFiles.forEach { runCatching { it.delete() } }
        tempAudioFiles.clear()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "IncomingCallActivity"
        private const val RING_TIMEOUT_MILLIS = 30_000L
    }
}
