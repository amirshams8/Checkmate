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
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.checkmate.core.tts.CheckmateTTS
import com.checkmate.service.InterventionActionReceiver
import com.checkmate.service.InterventionNotifier
import com.checkmate.service.VoiceCallEnforcer
import com.checkmate.service.VoiceCallRedialReceiver
import com.checkmate.service.VoicePersona
import java.io.File

/**
 * Full-screen incoming call UI for AI Voice Enforcement (Marin Kitagawa / Hinata Hyuga).
 * Built with plain Android views (matching PinGateActivity) so it launches instantly over the
 * lock screen without Compose cold-start latency.
 *
 * - Answer: stops ringtone/vibration immediately and plays the pre-rendered .wav (0 ms latency).
 * - Starting Now: commits InterventionActionReceiver.ACTION_START and cancels any redial.
 * - Decline / 30s Timeout: schedules a 2-minute auto-redial at tier + 1.
 * - Mute 1h: activates timed mute and cancels the redial loop immediately.
 */
class IncomingCallActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private var ringtone: Ringtone? = null
    private var vibrator: Vibrator? = null
    private var mediaPlayer: MediaPlayer? = null

    private var transactionId: String = ""
    private var taskId: String = ""
    private var lateMinutes: Int = 0
    private var tier: Int = 1
    private var spokenText: String = ""
    private var audioPath: String? = null
    private var isTest: Boolean = false

    private var answered = false
    private var resolved = false

    private lateinit var statusLabel: TextView
    private lateinit var transcriptBox: TextView
    private lateinit var ringingControls: LinearLayout
    private lateinit var activeControls: LinearLayout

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
        val subject = intent.getStringExtra(VoiceCallEnforcer.EXTRA_SUBJECT) ?: "Study Task"
        val topic = intent.getStringExtra(VoiceCallEnforcer.EXTRA_TOPIC) ?: "Overdue session"
        lateMinutes = intent.getIntExtra(VoiceCallEnforcer.EXTRA_LATE_MINUTES, 0)
        tier = intent.getIntExtra(VoiceCallEnforcer.EXTRA_TIER, 1)
        val persona = VoicePersona.fromId(intent.getStringExtra(VoiceCallEnforcer.EXTRA_PERSONA_ID))
        spokenText = intent.getStringExtra(VoiceCallEnforcer.EXTRA_SPOKEN_TEXT).orEmpty()
        audioPath = intent.getStringExtra(VoiceCallEnforcer.EXTRA_AUDIO_PATH)
        isTest = intent.getBooleanExtra(VoiceCallEnforcer.EXTRA_IS_TEST, false)

        buildUi(persona, subject, topic)
        startRinging()
        handler.postDelayed(autoTimeoutRunnable, RING_TIMEOUT_MILLIS)
    }

    private fun buildUi(persona: VoicePersona, subject: String, topic: String) {
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.parseColor("#FF0B0D12"))
            setPadding(dp(24), dp(64), dp(24), dp(48))
        }

        val tierBadge = TextView(this).apply {
            text = if (isTest) "TEST CALL • TIER $tier" else "INCOMING CHECKMATE CALL • TIER $tier"
            textSize = 11f
            setTextColor(Color.parseColor("#FF8E95A5"))
            letterSpacing = 0.14f
            gravity = Gravity.CENTER
        }
        root.addView(tierBadge)

        val avatarSize = dp(104)
        val avatar = TextView(this).apply {
            text = persona.avatarInitial
            textSize = 42f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(
                    if (persona == VoicePersona.MARIN) Color.parseColor("#FF2A1F3D")
                    else Color.parseColor("#FF1C2742")
                )
                setStroke(
                    dp(3),
                    if (persona == VoicePersona.MARIN) Color.parseColor("#FFFF6B9D")
                    else Color.parseColor("#FF7C9CFF")
                )
            }
            layoutParams = LinearLayout.LayoutParams(avatarSize, avatarSize).apply {
                topMargin = dp(28)
                bottomMargin = dp(20)
            }
        }
        root.addView(avatar)

        root.addView(TextView(this).apply {
            text = persona.displayName
            textSize = 28f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        })

        root.addView(TextView(this).apply {
            text = "$subject — $topic"
            textSize = 15f
            setTextColor(Color.parseColor("#FFD0D5E0"))
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(4))
        })

        statusLabel = TextView(this).apply {
            text = "${lateMinutes} min overdue • Ringing…"
            textSize = 13f
            setTextColor(Color.parseColor("#FF4ADE80"))
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(24))
        }
        root.addView(statusLabel)

        transcriptBox = TextView(this).apply {
            text = spokenText
            textSize = 15f
            setTextColor(Color.parseColor("#FFE5E7EB"))
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(dp(18), dp(16), dp(18), dp(16))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(Color.parseColor("#FF161A24"))
                setStroke(dp(1), Color.parseColor("#FF2A3142"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(8)
                bottomMargin = dp(24)
            }
        }
        root.addView(transcriptBox)

        // Spacer to push call controls toward bottom
        root.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 0, 1f)
        })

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

        val declineBtn = pillButton("Decline", "#FFDC2626", Color.WHITE).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(56), 1f).apply { rightMargin = dp(12) }
            setOnClickListener { scheduleRedialAndFinish() }
        }
        val answerBtn = pillButton("Answer", "#FF16A34A", Color.WHITE).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(56), 1f).apply { leftMargin = dp(12) }
            setOnClickListener { onAnswer() }
        }
        answerDeclineRow.addView(declineBtn)
        answerDeclineRow.addView(answerBtn)
        ringingControls.addView(answerDeclineRow)

        val muteBtn = pillButton("Mute Calls for 1 Hour", "#FF1E2330", Color.parseColor("#FFB0B6C4")).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(46)
            ).apply { topMargin = dp(16) }
            setOnClickListener { onMuteOneHour() }
        }
        ringingControls.addView(muteBtn)
        root.addView(ringingControls)

        // ── Active Call Controls (Starting Now / End Call) ──
        activeControls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val startNowBtn = pillButton("Starting Now", "#FF16A34A", Color.WHITE).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(56)
            )
            setOnClickListener { onStartingNow() }
        }
        val endCallBtn = pillButton("End Call", "#FF2A2F3D", Color.parseColor("#FFE5E7EB")).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(48)
            ).apply { topMargin = dp(12) }
            setOnClickListener {
                if (isTest) {
                    resolved = true
                    finish()
                } else {
                    scheduleRedialAndFinish()
                }
            }
        }
        activeControls.addView(startNowBtn)
        activeControls.addView(endCallBtn)
        root.addView(activeControls)

        setContentView(root)
    }

    private fun pillButton(label: String, bgHex: String, textColor: Int): Button {
        val d = resources.displayMetrics.density
        return Button(this).apply {
            text = label
            textSize = 15f
            isAllCaps = false
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(textColor)
            background = GradientDrawable().apply {
                cornerRadius = 28 * d
                setColor(Color.parseColor(bgHex))
            }
        }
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

    private fun onAnswer() {
        if (answered) return
        answered = true
        stopRinging()
        VoiceCallEnforcer.cancelNotification(this, transactionId)

        ringingControls.visibility = View.GONE
        activeControls.visibility = View.VISIBLE
        transcriptBox.visibility = View.VISIBLE
        statusLabel.text = "Connected • Speaking…"

        playPreRenderedOrFallback()
    }

    private fun playPreRenderedOrFallback() {
        val file = audioPath?.let { File(it) }
        if (file != null && file.exists() && file.length() > 0L) {
            try {
                mediaPlayer = MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    setDataSource(file.absolutePath)
                    setOnCompletionListener {
                        statusLabel.text = "Connected • Ready to start?"
                    }
                    prepare()
                    start()
                }
                return
            } catch (e: Exception) {
                Log.w(TAG, "MediaPlayer failed on cached wav, falling back to TTS: ${e.message}")
            }
        }
        // Fallback if local Termux voice bridge was offline
        if (spokenText.isNotBlank()) {
            CheckmateTTS.speak(this, spokenText)
        }
        statusLabel.text = "Connected • Ready to start?"
    }

    private fun onStartingNow() {
        resolved = true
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

    private fun onMuteOneHour() {
        resolved = true
        stopRinging()
        stopAudio()
        VoiceCallEnforcer.cancelNotification(this, transactionId)
        VoiceCallEnforcer.muteFor(this, 60 * 60_000L)
        finish()
    }

    private fun scheduleRedialAndFinish() {
        resolved = true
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
            mediaPlayer?.release()
        }
        mediaPlayer = null
    }

    @Deprecated("Back acts as Decline during an incoming call")
    override fun onBackPressed() {
        if (isTest) {
            resolved = true
            finish()
        } else {
            scheduleRedialAndFinish()
        }
    }

    override fun onDestroy() {
        stopRinging()
        stopAudio()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "IncomingCallActivity"
        private const val RING_TIMEOUT_MILLIS = 30_000L
    }
}
