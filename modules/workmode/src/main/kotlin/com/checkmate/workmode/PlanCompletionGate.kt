package com.checkmate.workmode

import com.checkmate.core.CheckmatePrefs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.Calendar
import kotlin.math.ceil

enum class SubjectGroup {
    BIOLOGY,
    PHYS_CHEM
}

data class GateTargets(
    val targetTotal: Int,
    val targetPhysChem: Int
)

data class GateState(
    val syncedDay: String?,
    val verifiedTotal: Int,
    val verifiedPhysChem: Int,
    val targetTotal: Int,
    val targetPhysChem: Int
)

data class GateDecision(
    val holdingLockdown: Boolean,
    val reason: String
)

/**
 * Daily verified-QP gate for the 16:30–18:00 free window on OnePlus.
 *
 * Pure JVM policy helpers ([computeTargets], [isValidAttempt], [evaluate], [formatStatusChip])
 * live alongside the [CheckmatePrefs] persistence bridge so `:modules:workmode` never depends on
 * `:modules:testmate` or `:modules:planner`. `app`'s `PlanEnforcerEvaluator` fetches server truth
 * from Testmate, applies the skip/speed-click filter, and pushes counts here via [updateProgress].
 *
 * Rules:
 *  - Daily cap: 250 verified questions, scaled down to `ceil(0.75 * scheduledTotal)` on lighter days.
 *  - Subject balance floor: at least 80 of those verified questions must be Physics + Chemistry
 *    (capped by scheduled Physics+Chemistry and by `targetTotal`), closing the "250 rapid Bio MCQs"
 *    escape hatch.
 *  - Anti-spam: skips (`selectedAnswer` null/blank) earn 0 credit; answers faster than 4 s (Bio)
 *    or 8 s (Physics/Chemistry) earn 0 credit.
 *  - Tamper resistance: day-stamped with [TrustedTime] (`yyyyMMdd`). Fails strict (`awaiting_sync`)
 *    until today's Testmate target has synced at least once, unless [UninstallGuard.hasRemoteOverride]
 *    is active.
 */
object PlanCompletionGate {

    const val DAILY_CAP_QUESTIONS = 250
    const val LIGHT_DAY_RATIO = 0.75
    const val PHYS_CHEM_FLOOR = 80
    const val MIN_SECONDS_BIO = 4
    const val MIN_SECONDS_PHYS_CHEM = 8

    private const val KEY_SYNCED_DAY = "plan_enforcer_synced_day"
    private const val KEY_VERIFIED_TOTAL = "plan_enforcer_verified_total"
    private const val KEY_VERIFIED_PHYS_CHEM = "plan_enforcer_verified_phys_chem"
    private const val KEY_TARGET_TOTAL = "plan_enforcer_target_total"
    private const val KEY_TARGET_PHYS_CHEM = "plan_enforcer_target_phys_chem"

    private val _version = MutableStateFlow(0L)
    val version: StateFlow<Long> = _version.asStateFlow()

    fun trustedCal(): Calendar =
        Calendar.getInstance().apply { timeInMillis = TrustedTime.nowMillis() }

    fun dayKey(cal: Calendar = trustedCal()): String =
        (cal.get(Calendar.YEAR) * 10000 +
            (cal.get(Calendar.MONTH) + 1) * 100 +
            cal.get(Calendar.DAY_OF_MONTH)).toString()

    // ── Pure JVM policy rules ───────────────────────────────────────────────

    fun computeTargets(scheduledTotal: Int, scheduledPhysChem: Int): GateTargets {
        if (scheduledTotal <= 0) return GateTargets(targetTotal = 0, targetPhysChem = 0)
        val scaledTotal = ceil(scheduledTotal * LIGHT_DAY_RATIO).toInt()
        val targetTotal = minOf(DAILY_CAP_QUESTIONS, scaledTotal)
        val safePhysChem = scheduledPhysChem.coerceAtLeast(0)
        val targetPhysChem = minOf(PHYS_CHEM_FLOOR, safePhysChem, targetTotal)
        return GateTargets(targetTotal = targetTotal, targetPhysChem = targetPhysChem)
    }

    fun isValidAttempt(
        subject: SubjectGroup,
        selectedAnswer: String?,
        timeSpentSeconds: Int
    ): Boolean {
        if (selectedAnswer.isNullOrBlank()) return false
        val minSeconds = when (subject) {
            SubjectGroup.BIOLOGY -> MIN_SECONDS_BIO
            SubjectGroup.PHYS_CHEM -> MIN_SECONDS_PHYS_CHEM
        }
        return timeSpentSeconds >= minSeconds
    }

    fun evaluate(
        state: GateState,
        todayKey: String,
        hasRemoteOverride: Boolean
    ): GateDecision {
        if (hasRemoteOverride) {
            return GateDecision(holdingLockdown = false, reason = "remote_override")
        }
        if (state.syncedDay != todayKey) {
            return GateDecision(holdingLockdown = true, reason = "awaiting_sync")
        }
        if (state.targetTotal <= 0) {
            return GateDecision(holdingLockdown = false, reason = "no_qp_scheduled")
        }
        val metTotal = state.verifiedTotal >= state.targetTotal
        val metPhysChem = state.verifiedPhysChem >= state.targetPhysChem
        return if (metTotal && metPhysChem) {
            GateDecision(holdingLockdown = false, reason = "target_met")
        } else {
            GateDecision(holdingLockdown = true, reason = "below_target")
        }
    }

    fun formatStatusChip(state: GateState, todayKey: String): String {
        if (state.syncedDay != todayKey) return "QP Gate: Syncing…"
        if (state.targetTotal <= 0) return "QP Gate: No QPs due today"
        val done = state.verifiedTotal >= state.targetTotal &&
            state.verifiedPhysChem >= state.targetPhysChem
        return if (done) {
            "QP Gate: Unlocked (${state.verifiedTotal}/${state.targetTotal} Qs)"
        } else {
            "QP Gate: ${state.verifiedTotal}/${state.targetTotal} Qs · P+C ${state.verifiedPhysChem}/${state.targetPhysChem}"
        }
    }

    // ── CheckmatePrefs-backed state ─────────────────────────────────────────

    fun currentState(): GateState = GateState(
        syncedDay = CheckmatePrefs.getString(KEY_SYNCED_DAY, null)?.takeIf { it.isNotBlank() },
        verifiedTotal = CheckmatePrefs.getInt(KEY_VERIFIED_TOTAL, 0),
        verifiedPhysChem = CheckmatePrefs.getInt(KEY_VERIFIED_PHYS_CHEM, 0),
        targetTotal = CheckmatePrefs.getInt(KEY_TARGET_TOTAL, 0),
        targetPhysChem = CheckmatePrefs.getInt(KEY_TARGET_PHYS_CHEM, 0)
    )

    fun updateProgress(
        syncedDay: String,
        verifiedTotal: Int,
        verifiedPhysChem: Int,
        targetTotal: Int,
        targetPhysChem: Int
    ) {
        CheckmatePrefs.putString(KEY_SYNCED_DAY, syncedDay)
        CheckmatePrefs.putInt(KEY_VERIFIED_TOTAL, verifiedTotal.coerceAtLeast(0))
        CheckmatePrefs.putInt(KEY_VERIFIED_PHYS_CHEM, verifiedPhysChem.coerceAtLeast(0))
        CheckmatePrefs.putInt(KEY_TARGET_TOTAL, targetTotal.coerceAtLeast(0))
        CheckmatePrefs.putInt(KEY_TARGET_PHYS_CHEM, targetPhysChem.coerceAtLeast(0))
        _version.update { it + 1 }
    }

    fun decision(cal: Calendar = trustedCal()): GateDecision =
        evaluate(
            state = currentState(),
            todayKey = dayKey(cal),
            hasRemoteOverride = UninstallGuard.hasRemoteOverride()
        )

    fun isHoldingLockdown(cal: Calendar = trustedCal()): Boolean =
        decision(cal).holdingLockdown
}
