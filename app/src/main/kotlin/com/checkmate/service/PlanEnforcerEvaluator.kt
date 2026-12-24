package com.checkmate.service

import android.content.Context
import com.checkmate.core.CheckmatePrefs
import com.checkmate.core.DebugTrail
import com.checkmate.planner.intervention.GapTaskLedger
import com.checkmate.planner.intervention.RetentionTaskLedger
import com.checkmate.testmate.TestmateApi
import com.checkmate.testmate.TestmateDailyTargetOutcome
import com.checkmate.testmate.TestmateResult
import com.checkmate.testmate.TestmateResultOutcome
import com.checkmate.workmode.PlanCompletionGate
import com.checkmate.workmode.SubjectGroup
import com.checkmate.workmode.WorkModeManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.util.concurrent.ConcurrentHashMap

/**
 * Evaluates server-truth Testmate progress for [PlanCompletionGate] and immediately reconciles
 * [WorkModeManager] so crossing today's verified-QP bar unlocks the device within seconds.
 *
 * Anti-cheese contract:
 *  - Never reads `StudyTask.state == DONE`.
 *  - Counts only verified question rows returned by `GET /api/sessions/:id/results` across
 *    today's Testmate sessions (Q-bank daily/check-in sessions, active gap-repair/retention
 *    sessions, and any Testmate `/test/<id>` or `/results/<id>` URL visited in
 *    `TestmateWebScreen` today).
 *  - Deduplicates questions across sessions by `questionId ?: "$sessionId#$questionNumber"`.
 *  - Applies [PlanCompletionGate.isValidAttempt] (non-skipped, >= 4 s Biology, >= 8 s
 *    Physics/Chemistry) and tracks total + Physics/Chemistry counts separately.
 */
object PlanEnforcerEvaluator {

    private const val TAG = "PlanEnforcerEvaluator"
    private const val PREF_OBSERVED_SESSIONS_DAY = "plan_enforcer_observed_sessions_day"
    private const val PREF_OBSERVED_SESSIONS_JSON = "plan_enforcer_observed_sessions_json"

    private val TEST_URL_REGEX = Regex("""/(?:test|results?)/([0-9a-fA-F-]{8,})""", RegexOption.IGNORE_CASE)
    private val RESULTS_URL_REGEX = Regex("""/results?/([0-9a-fA-F-]{8,})""", RegexOption.IGNORE_CASE)

    private val evalMutex = Mutex()
    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // In-memory cache of already-submitted session results for today so 15-min ticks don't
    // re-download unchanged breakdowns; cleared on day rollover or force=true.
    private var cacheDayKey: String? = null
    private val submittedResultsCache = ConcurrentHashMap<String, TestmateResult>()

    /**
     * Hooked from `TestmateWebScreen` (`onPageFinished` + `doUpdateVisitedHistory` for Next.js
     * client-side redirects). Records any session ID opened today so manually-started Testmate
     * sessions count alongside Checkmate-scheduled ones, and triggers an immediate evaluation
     * when a `/results/<id>` URL appears.
     */
    fun onTestmateUrlVisited(context: Context, url: String) {
        val match = TEST_URL_REGEX.find(url) ?: return
        val sessionId = match.groupValues[1]
        if (sessionId.isBlank()) return

        val today = PlanCompletionGate.dayKey()
        recordObservedSession(today, sessionId)

        if (RESULTS_URL_REGEX.containsMatchIn(url)) {
            DebugTrail.d(TAG, "results page visited for session=$sessionId — triggering immediate gate eval")
            evaluateAsync(context.applicationContext, force = true)
        }
    }

    fun evaluateAsync(context: Context, force: Boolean = false) {
        bgScope.launch {
            try {
                evaluate(context.applicationContext, force = force)
            } catch (e: Exception) {
                DebugTrail.e(TAG, "evaluateAsync failed: ${e.message}")
            }
        }
    }

    suspend fun evaluate(context: Context, force: Boolean = false) = withContext(NonCancellable) {
        evalMutex.withLock {
            val today = PlanCompletionGate.dayKey()
            if (force || cacheDayKey != today) {
                submittedResultsCache.clear()
                cacheDayKey = today
            }

            // 1. Fetch today's target + chapter->subject lookup from Testmate
            val target = when (val outcome = TestmateApi.fetchDailyTarget()) {
                is TestmateDailyTargetOutcome.Success -> outcome.target
                is TestmateDailyTargetOutcome.Error -> {
                    DebugTrail.e(TAG, "fetchDailyTarget failed: ${outcome.message}")
                    // Keep any existing state untouched (fail-strict if never synced today).
                    return@withLock
                }
            }

            val qbankSessions = QbankDailyTaskManager.todaysSessions()
            val scheduledTotal = when {
                !target.configured -> 0
                target.todayTotalTarget > 0 -> target.todayTotalTarget
                else -> qbankSessions.sumOf { it.questionCount }
            }
            val breakdownPhysChem = target.subjectBreakdown
                .filter { isPhysChemSubject(it.subject) }
                .sumOf { it.coverageTarget }
            val scheduledPhysChem = when {
                !target.configured -> 0
                breakdownPhysChem > 0 -> breakdownPhysChem
                else -> qbankSessions.filter { isPhysChemSubject(it.subject) }.sumOf { it.questionCount }
            }
            val targets = PlanCompletionGate.computeTargets(scheduledTotal, scheduledPhysChem)

            val chapterSubjectMap = (target.coverageGaps ?: emptyList())
                .associate { it.chapter.trim().lowercase() to it.subject }

            val verifiedTotal: Int
            val verifiedPhysChem: Int
            val source: String

            val serverVerifiedTotal = target.todayVerifiedTotal
            val serverVerifiedPhysChem = target.todayVerifiedPhysChem

            if (serverVerifiedTotal != null && serverVerifiedPhysChem != null) {
                // Primary path: account-wide server truth across OnePlus, tablet, M51 and web.
                verifiedTotal = serverVerifiedTotal
                verifiedPhysChem = serverVerifiedPhysChem
                source = "server_verified"
            } else {
                // Legacy fallback for older Testmate deploys without today_verified_* fields.
                // 2. Collect candidate session IDs + known subject hints for today only (no prior-day leakage)
                val sessionSubjectHints = linkedMapOf<String, String?>()

                for (s in qbankSessions) {
                    if (s.sessionId.isNotBlank()) {
                        sessionSubjectHints[s.sessionId] = s.subject
                    }
                }

                val observedToday = loadObservedSessions(today)
                val plannerTodayKey = GapTaskLedger.todayKey()

                val gapSessionId = GapTaskLedger.activeTestmateSessionId()
                if (!gapSessionId.isNullOrBlank()) {
                    val gapIsToday = GapTaskLedger.activeTaskDayKey() == plannerTodayKey ||
                        !GapTaskLedger.isActiveEvidenceImported() ||
                        gapSessionId in observedToday
                    if (gapIsToday) {
                        sessionSubjectHints.putIfAbsent(gapSessionId, GapTaskLedger.activeSubject())
                    }
                }

                for (r in RetentionTaskLedger.allSessions()) {
                    val sid = r.testmateSessionId?.takeIf { it.isNotBlank() } ?: continue
                    val retentionIsToday = r.dayKey == plannerTodayKey ||
                        !r.evidenceImported ||
                        sid in observedToday
                    if (retentionIsToday) {
                        sessionSubjectHints.putIfAbsent(sid, r.subject)
                    }
                }

                for (sid in observedToday) {
                    sessionSubjectHints.putIfAbsent(sid, null)
                }

                // 3. Fetch results & tally unique valid (non-skipped, non-speed-clicked) attempts
                val validQuestions = HashMap<String, SubjectGroup>()

                for ((sessionId, subjectHint) in sessionSubjectHints) {
                    val result = submittedResultsCache[sessionId] ?: when (val outcome = TestmateApi.fetchResult(sessionId)) {
                        is TestmateResultOutcome.Success -> {
                            if (outcome.result.breakdown.isNotEmpty()) {
                                submittedResultsCache[sessionId] = outcome.result
                            }
                            outcome.result
                        }
                        is TestmateResultOutcome.Error -> {
                            // In-progress (404) or transient error: skip for now, retry next cycle.
                            continue
                        }
                    }

                    for (row in result.breakdown) {
                        val subjectGroup = resolveSubjectGroup(
                            sessionSubjectHint = subjectHint,
                            rowChapter = row.chapter,
                            testTitle = result.testTitle,
                            chapterSubjectMap = chapterSubjectMap
                        )
                        if (!PlanCompletionGate.isValidAttempt(subjectGroup, row.selectedAnswer, row.timeSpentSeconds)) {
                            continue
                        }
                        val qKey = row.questionId?.takeIf { it.isNotBlank() } ?: "$sessionId#${row.questionNumber}"
                        val existing = validQuestions[qKey]
                        if (existing == null || subjectGroup == SubjectGroup.PHYS_CHEM) {
                            validQuestions[qKey] = subjectGroup
                        }
                    }
                }

                verifiedTotal = validQuestions.size
                verifiedPhysChem = validQuestions.values.count { it == SubjectGroup.PHYS_CHEM }
                source = "local_fallback(${sessionSubjectHints.size})"
            }

            PlanCompletionGate.updateProgress(
                syncedDay = today,
                verifiedTotal = verifiedTotal,
                verifiedPhysChem = verifiedPhysChem,
                targetTotal = targets.targetTotal,
                targetPhysChem = targets.targetPhysChem
            )

            DebugTrail.d(
                TAG,
                "evaluate: day=$today source=$source verified=$verifiedTotal/${targets.targetTotal} " +
                    "physChem=$verifiedPhysChem/${targets.targetPhysChem} " +
                    "holding=${PlanCompletionGate.isHoldingLockdown()}"
            )

            // Reconcile immediately so hitting the target releases WorkMode/ScreenTimeLock within seconds.
            WorkModeManager.evaluateSchedule(context)
        }
    }

    private fun isPhysChemSubject(raw: String?): Boolean {
        val s = raw?.trim()?.lowercase() ?: return false
        return s.contains("physics") || s.contains("chem")
    }

    private fun isBiologySubject(raw: String?): Boolean {
        val s = raw?.trim()?.lowercase() ?: return false
        return s.contains("bio") || s.contains("botany") || s.contains("zoology")
    }

    private fun resolveSubjectGroup(
        sessionSubjectHint: String?,
        rowChapter: String?,
        testTitle: String?,
        chapterSubjectMap: Map<String, String>
    ): SubjectGroup {
        if (isPhysChemSubject(sessionSubjectHint)) return SubjectGroup.PHYS_CHEM
        if (isBiologySubject(sessionSubjectHint)) return SubjectGroup.BIOLOGY

        val chapterKey = rowChapter?.trim()?.lowercase()
        val mapped = chapterKey?.let { chapterSubjectMap[it] }
        if (isPhysChemSubject(mapped)) return SubjectGroup.PHYS_CHEM
        if (isBiologySubject(mapped)) return SubjectGroup.BIOLOGY

        if (isPhysChemSubject(testTitle)) return SubjectGroup.PHYS_CHEM
        return SubjectGroup.BIOLOGY
    }

    private fun loadObservedSessions(today: String): MutableSet<String> {
        if (CheckmatePrefs.getString(PREF_OBSERVED_SESSIONS_DAY, null) != today) return linkedSetOf()
        val raw = CheckmatePrefs.getString(PREF_OBSERVED_SESSIONS_JSON, null) ?: return linkedSetOf()
        return try {
            val arr = JSONArray(raw)
            val set = linkedSetOf<String>()
            for (i in 0 until arr.length()) {
                val id = arr.optString(i)
                if (id.isNotBlank()) set.add(id)
            }
            set
        } catch (_: Exception) {
            linkedSetOf()
        }
    }

    @Synchronized
    private fun recordObservedSession(today: String, sessionId: String) {
        val set = loadObservedSessions(today)
        if (!set.add(sessionId)) return
        val arr = JSONArray()
        set.forEach { arr.put(it) }
        CheckmatePrefs.putString(PREF_OBSERVED_SESSIONS_DAY, today)
        CheckmatePrefs.putString(PREF_OBSERVED_SESSIONS_JSON, arr.toString())
    }
}
