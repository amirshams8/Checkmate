package com.checkmate.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.checkmate.core.CheckmatePrefs
import com.checkmate.planner.PlanStore
import com.checkmate.planner.intervention.InterventionDatabase
import com.checkmate.planner.model.TaskState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Fires 2 minutes after an accountability voice call is declined or ignored (30s timeout),
 * bumping the escalation tier (1 -> 2 -> 3) as long as the task is still PENDING and
 * Voice Calls are still enabled & unmuted.
 */
class VoiceCallRedialReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val transactionId = intent.getStringExtra(VoiceCallEnforcer.EXTRA_TRANSACTION_ID) ?: return
        val taskId = intent.getStringExtra(VoiceCallEnforcer.EXTRA_TASK_ID) ?: return
        val lateMinutes = intent.getIntExtra(VoiceCallEnforcer.EXTRA_LATE_MINUTES, 0)
        val tier = intent.getIntExtra(VoiceCallEnforcer.EXTRA_TIER, 2)
        val appContext = context.applicationContext

        val pendingResult = goAsync()
        scope.launch {
            try {
                handleRedial(appContext, transactionId, taskId, lateMinutes, tier)
            } catch (e: Exception) {
                Log.e(TAG, "Redial failed for $transactionId", e)
            } finally {
                pendingResult.finish()
            }
        }
    }

    private suspend fun handleRedial(
        context: Context,
        transactionId: String,
        taskId: String,
        lateMinutes: Int,
        tier: Int
    ) {
        if (!VoiceCallEnforcer.canPlaceCall(context)) {
            Log.d(TAG, "Quiet gate active — skipping redial for $transactionId")
            return
        }
        val dao = InterventionDatabase.getInstance(context).interventionTransactionDao()
        val tx = dao.getById(transactionId)
        if (tx == null || tx.currentState.isTerminal) {
            Log.d(TAG, "Transaction $transactionId already terminal — skipping redial")
            return
        }
        val task = PlanStore.todayTasks.value.find { it.id == taskId }
        if (task == null || task.state != TaskState.PENDING) {
            Log.d(TAG, "Task $taskId no longer PENDING — skipping redial")
            return
        }
        VoiceCallEnforcer.dispatchOrFallback(
            context = context,
            transactionId = transactionId,
            task = task,
            lateMinutes = lateMinutes + 2,
            now = System.currentTimeMillis(),
            tierOverride = tier.coerceIn(1, 3)
        )
    }

    companion object {
        private const val TAG = "VoiceCallRedialRx"
        private const val REQUEST_CODE_BASE = 95_000
        private const val PREF_ACTIVE_REDIAL_TX = "voice_call_active_redial_tx"
        const val REDIAL_DELAY_MILLIS = 2 * 60_000L

        private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

        fun scheduleRedial(
            context: Context,
            transactionId: String,
            taskId: String,
            lateMinutes: Int,
            nextTier: Int
        ) {
            if (!VoiceCallEnforcer.canPlaceCall(context)) return

            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pi = buildPendingIntent(context, transactionId, taskId, lateMinutes, nextTier)
            val triggerAt = System.currentTimeMillis() + REDIAL_DELAY_MILLIS

            CheckmatePrefs.putString(PREF_ACTIVE_REDIAL_TX, transactionId)
            try {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            } catch (se: SecurityException) {
                Log.w(TAG, "Exact alarm unavailable, falling back to setAndAllowWhileIdle: ${se.message}")
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            }
            Log.d(TAG, "Scheduled redial for $transactionId in 2m at tier $nextTier")
        }

        fun cancelRedial(context: Context, transactionId: String) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pi = buildPendingIntent(context, transactionId, "", 0, 1)
            am.cancel(pi)
            if (CheckmatePrefs.getString(PREF_ACTIVE_REDIAL_TX, null) == transactionId) {
                CheckmatePrefs.remove(PREF_ACTIVE_REDIAL_TX)
            }
        }

        fun cancelAll(context: Context) {
            val activeTx = CheckmatePrefs.getString(PREF_ACTIVE_REDIAL_TX, null)
            if (!activeTx.isNullOrBlank()) {
                cancelRedial(context, activeTx)
                VoiceCallEnforcer.cancelNotification(context, activeTx)
            }
        }

        private fun buildPendingIntent(
            context: Context,
            transactionId: String,
            taskId: String,
            lateMinutes: Int,
            tier: Int
        ): PendingIntent {
            val intent = Intent(context, VoiceCallRedialReceiver::class.java).apply {
                putExtra(VoiceCallEnforcer.EXTRA_TRANSACTION_ID, transactionId)
                putExtra(VoiceCallEnforcer.EXTRA_TASK_ID, taskId)
                putExtra(VoiceCallEnforcer.EXTRA_LATE_MINUTES, lateMinutes)
                putExtra(VoiceCallEnforcer.EXTRA_TIER, tier)
            }
            return PendingIntent.getBroadcast(
                context,
                requestCode(transactionId),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        private fun requestCode(transactionId: String): Int =
            REQUEST_CODE_BASE + (transactionId.hashCode() and 0x0FFF)
    }
}
