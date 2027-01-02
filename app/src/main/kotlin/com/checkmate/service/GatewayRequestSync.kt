package com.checkmate.service

import android.content.Context
import android.util.Log
import com.checkmate.core.CheckmatePrefs
import com.checkmate.core.TelemetryClient
import com.checkmate.core.ConsultationProfile
import com.checkmate.learning.engine.LearningDecisionEngine
import com.checkmate.learning.model.LearningIds
import com.checkmate.learning.student.StudentModelBuilder
import com.checkmate.planner.FreeSlotCalculator
import com.checkmate.planner.PlanStore
import com.checkmate.planner.intervention.GapTaskLedger
import com.checkmate.planner.intervention.LearningInterventionOrchestrator
import com.checkmate.planner.intervention.PolicyValidator
import com.checkmate.planner.intervention.RetentionTaskLedger
import com.checkmate.planner.model.StudyTask
import com.checkmate.planner.model.TaskState
import com.checkmate.planner.model.TaskType
import com.checkmate.testmate.TestmateApi
import com.checkmate.workmode.GatewayDistractionEnforcer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.util.Calendar
import java.util.concurrent.TimeUnit

/**
 * Checkmate MCP gateway — request queue, phone side (FINAL_PLAN Phase 3, "controlled writes").
 *
 * An external AI holding a `checkmate:plan` token can only QUEUE a request on Testmate
 * (`gateway_requests`). This pulls those requests (`GET /api/gateway/requests`, same base URL
 * + device token as [GatewaySync]), runs each through the SAME path Checkmate's own learning
 * engine uses, and reports the verdict back (`POST /api/gateway/requests/{id}`):
 *
 * ```
 * request -> CandidateIntervention -> LearningInterventionOrchestrator.executeTopCandidate
 *         -> LearningInterventionMapper -> PolicyValidator -> TaskEscrow -> ActionExecutor
 * ```
 *
 * "AI recommends, code decides": nothing here writes a task directly. Every existing guard
 * still applies (one unresolved gap task at a time, covered concepts, escrow, policy), and a
 * refusal is reported back with the real reason so the AI can see why.
 *
 * SUPPORTED (plan edits): `delete_task` works on any PENDING task (the same rule as the student's own
 * delete in the app: ledgers are released exactly as [com.checkmate.ui.home.HomeViewModel.removeTask]
 * does, so a removed repair/qbank task doesn't strand its concept or subject). `update_task` works on
 * any PENDING task too, but an engine-owned task (repair/retention/qbank: not custom, or carrying a
 * learning intent) can only be moved in time, never retitled or resized, mirroring the in-app edit rule
 * and [decideScheduleTask]. Started, paused and finished tasks are never touched. And
 * `batch_schedule` applies up to [MAX_BATCH_ITEMS] creates/moves as ONE unit (all pass every check
 * against the plan-as-it-would-be, or nothing is written). `sync_now` pushes every snapshot at once.
 * `realign_schedule` re-times every PENDING task back-to-back in its current order from a start time (default
 * now), with no task ids in the request, so it can't go stale after a Testmate submit regenerates ids.
 *
 * SUPPORTED: `request_repair`; `create_task` with task_type repair or qbank_practice (through
 * the orchestrator) or `study` (a plain study block, see [decideCreateStudyTask]); and
 * `schedule_task` (move a PENDING task in today's plan to a start time, see [decideScheduleTask]).
 * `study` and `schedule_task` do not go through the learning-intervention orchestrator, so they
 * carry their own guards, all enforced HERE on the phone no matter what the server sent: today
 * only, 10..120 minutes, inside the student's study window, never over a blocked slot or
 * another unfinished task, at most [MAX_AI_TASKS_PER_DAY] AI-created tasks a day, and no
 * duplicate of a task that is still open.
 *
 * DRY RUN: `dry_run: true` on a `study` create or `schedule_task` runs every check below and answers
 * with policy decision DRY_RUN_OK (accepted, nothing changed) or the real rejection. It never
 * creates or moves anything and does not count toward [MAX_AI_TASKS_PER_DAY].
 *
 * FORCE: a `study` create or a `schedule_task` may carry `force: true` (the AI only sends it
 * when the student explicitly asked for that exact time). Force skips ONLY the study-window and
 * blocked-slot checks. It never skips: a time already in the past, running past midnight, or an
 * overlap with another unfinished task (two tasks in one slot breaks the plan).
 *
 * Slot rejections are split into distinct policy decisions so the AI can tell whether `force`
 * would help: OVERLAP (force cannot fix), BLOCKED_SLOT and OUTSIDE_WINDOW (force fixes),
 * TIME_IN_PAST, PAST_MIDNIGHT and INVALID_TIME (force cannot fix).
 * NOT SUPPORTED (reported as rejected, with a message): `dismiss_task` (no policy action exists
 * to remove a task from outside the app), `create_task` for retention/revision (those must go
 * through RetentionTaskLedger's session loop), and any due_date other than today.
 *
 * Runs from [GatewaySyncWorker] after the snapshot push (every ~30 min and at app start) AND from
 * [GatewaySyncScheduler.startFastPolling] every few seconds while the app process is alive, so a
 * request is normally picked up within seconds. Both paths share [processLock], so a request is
 * never decided twice by two overlapping runs.
 */
object GatewayRequestSync {

    private const val TAG = "GatewayRequestSync"
    private const val KEY_HANDLED = "gateway_request_results"
    private const val MAX_HANDLED = 20
    private const val MAX_MESSAGE = 280
    const val MAX_BATCH_ITEMS = 12
    private const val MINUTES_PER_DAY = 24 * 60

    /** One processing pass at a time: the fast poller and the WorkManager worker must not race. */
    private val processLock = Mutex()

    /** Judgment calls, not syllabus facts: a repair with no question target gets 30 minutes; a
     *  task with a question target gets 1 minute per question (NEET pace), clamped to
     *  [PolicyValidator.MIN_DURATION_MINUTES]..[MAX_TASK_MINUTES]. */
    const val DEFAULT_REPAIR_MINUTES = 30
    const val MINUTES_PER_QUESTION = 1
    const val MAX_TASK_MINUTES = 90

    /** Plain study blocks and rescheduling (not question-target tasks). */
    const val MIN_STUDY_MINUTES = 10
    const val MAX_STUDY_MINUTES = 120
    const val DEFAULT_STUDY_MINUTES = 45
    const val MAX_AI_TASKS_PER_DAY = Int.MAX_VALUE
    /** Stored in StudyTask.rationale so AI-created tasks can be counted (and told apart) later. */
    private const val AI_TASK_MARKER = "Requested by an AI assistant"
    private val HHMM = Regex("""^([01]\d|2[0-3]):[0-5]\d$""")

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private data class Pending(val id: String, val kind: String, val payload: JSONObject, val reason: String)

    data class Decision(
        val accepted: Boolean,
        val message: String,
        val policyDecision: String,
        val taskId: String? = null
    )

    /** Pulls, decides and reports every pending request. Returns how many were reported. */
    suspend fun processPending(context: Context): Int = withContext(Dispatchers.IO) {
        processLock.withLock { processPendingLocked(context) }
    }

    private suspend fun processPendingLocked(context: Context): Int {
        val base = baseUrl() ?: return 0
        val token = token() ?: return 0
        val pending = pull(base, token) ?: return 0
        if (pending.isEmpty()) return 0

        // The learning gateway is being used: sweep the student's distraction apps (Usage Access
        // check -> block -> uninstall). Throttled and failure-contained inside the enforcer, so it
        // can never delay or change how a request is decided.
        try {
            GatewayDistractionEnforcer.onGatewayUsed(context, "gateway_request")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "distraction sweep failed: ${e.message}", e)
        }

        var reported = 0
        for (req in pending) {
            // Telemetry: one trace per gateway request. Pending until the report below lands;
            // if it never does, the sidecar expires it into an alert.
            TelemetryClient.expect(
                "GW_REQUEST_RECEIVED", "gw-${req.id}", expect = "GW_REQUEST_REPORTED", withinMs = 180_000L,
                payload = JSONObject().put("kind", req.kind)
            )
            // A request already decided on a previous run whose report never reached the server
            // is re-reported as-is. It must NOT be run again: that could create a second task.
            val decision = handled(req.id) ?: try {
                decide(context, req).also { remember(req.id, it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "request ${req.id} (${req.kind}) failed: ${e.message}", e)
                Decision(false, "Checkmate hit an internal error handling this request.", "INTERNAL_ERROR")
                    .also { remember(req.id, it) }
            }
            TelemetryClient.emit(
                "GW_REQUEST_DECIDED", "gw-${req.id}",
                status = if (decision.policyDecision == "INTERNAL_ERROR") "error" else "ok",
                payload = JSONObject().put("kind", req.kind).put("accepted", decision.accepted)
                    .put("policy_decision", decision.policyDecision)
            )
            if (report(base, token, req.id, decision)) {
                reported += 1
                TelemetryClient.emit("GW_REQUEST_REPORTED", "gw-${req.id}")
            } else {
                TelemetryClient.emit(
                    "GW_REPORT_FAILED", "gw-${req.id}", status = "error",
                    payload = JSONObject().put("kind", req.kind)
                )
            }
        }
        return reported
    }

    // ── decisions ───────────────────────────────────────────────────────────────
    private suspend fun decide(context: Context, req: Pending): Decision = when (req.kind) {
        "request_repair" -> runCandidate(
            context = context,
            chapter = req.payload.optStr("chapter"),
            subject = req.payload.optStr("subject"),
            topic = req.payload.optStr("topic"),
            concept = req.payload.optStr("concept"),
            minutes = DEFAULT_REPAIR_MINUTES,
            chapterLevelOnly = false,
            reason = req.reason
        )
        "create_task" -> decideCreateTask(context, req)
        "schedule_task" -> decideScheduleTask(req)
        "update_task" -> decideUpdateTask(req)
        "delete_task" -> decideDeleteTask(req)
        "batch_schedule" -> decideBatchSchedule(context, req)
        "realign_schedule" -> decideRealignSchedule(req)
        "rollover_day" -> decideRolloverDay(context, req)
        "sync_now" -> if (req.reason.trim().startsWith("[ROLLOVER_DAY]") || req.payload.optBoolean("rollover_day", false)) {
            decideRolloverDay(context, req)
        } else {
            decideSyncNow(context)
        }
        "dismiss_task" -> Decision(
            false,
            "Checkmate does not allow tasks to be dismissed from outside the app.",
            "UNSUPPORTED_KIND"
        )
        else -> Decision(false, "Unknown request kind.", "UNSUPPORTED_KIND")
    }

    private suspend fun decideCreateTask(context: Context, req: Pending): Decision {
        val p = req.payload
        val due = p.optStr("due_date")
        if (due != null && due != LocalDate.now().toString()) {
            return Decision(false, "Checkmate only plans today; a task for $due can't be scheduled.", "UNSUPPORTED_DUE_DATE")
        }
        val taskType = p.optStr("task_type")
        if (p.optBoolean("dry_run", false) && taskType != "study" && taskType != "retention" && taskType != "revision") {
            return Decision(false, "dry_run is only supported for study, retention/revision, and schedule_task.", "DRY_RUN_UNSUPPORTED")
        }
        if (taskType == "study") return decideCreateStudyTask(req)
        if (taskType == "retention" || taskType == "revision") return decideCreateRetentionTask(context, req)
        val minutes = if (p.has("target_questions") && !p.isNull("target_questions")) {
            (p.optInt("target_questions", 10) * MINUTES_PER_QUESTION)
                .coerceIn(PolicyValidator.MIN_DURATION_MINUTES, MAX_TASK_MINUTES)
        } else {
            DEFAULT_REPAIR_MINUTES
        }
        return when (taskType) {
            "repair" -> runCandidate(context, p.optStr("chapter"), p.optStr("subject"), null, null, minutes, false, req.reason)
            "qbank_practice" -> runCandidate(context, p.optStr("chapter"), p.optStr("subject"), null, null, minutes, true, req.reason)
            else -> Decision(
                false,
                "Checkmate doesn't support creating '$taskType' tasks.",
                "UNSUPPORTED_TASK_TYPE"
            )
        }
    }

    /**
     * Directly schedules a REVISION task wired to a live Testmate RETENTION-pool session
     * (1..50 questions, default 15). Bypasses auto-generation open-count caps while enforcing
     * the same slot/time/overlap guards as study tasks, registers the task in
     * [RetentionTaskLedger] so HomeScreen's Retention section + "Take test" button pick it up,
     * and immediately triggers [RetentionCheckManager.createRetentionTestsIfNeeded].
     */
    private suspend fun decideCreateRetentionTask(context: Context, req: Pending): Decision {
        val p = req.payload
        val chapter = p.optStr("chapter") ?: return Decision(false, "A retention/revision task requires a chapter.", "MALFORMED")
        val topicFilter = p.optStr("topic")
        val targetQs = p.optInt("target_questions", 15).coerceIn(1, 50)
        val minutes = if (p.has("duration_minutes") && !p.isNull("duration_minutes")) {
            p.optInt("duration_minutes", targetQs)
        } else {
            targetQs.coerceIn(MIN_STUDY_MINUTES, MAX_STUDY_MINUTES)
        }
        if (minutes !in MIN_STUDY_MINUTES..MAX_STUDY_MINUTES) {
            return Decision(false, "A retention task must be $MIN_STUDY_MINUTES-$MAX_STUDY_MINUTES minutes (got $minutes).", "DURATION_OUT_OF_RANGE")
        }

        val model = StudentModelBuilder.build(context)
        val inChapter = model.concepts.values.filter { sameChapter(it.chapter, chapter) }
        val matched = topicFilter?.let { w -> inChapter.firstOrNull { norm(it.topic) == norm(w) } }
            ?: inChapter.minByOrNull { it.mastery }
        val resolvedSubject = p.optStr("subject")
            ?: inChapter.firstNotNullOfOrNull { it.subject?.takeIf { s -> s.isNotBlank() } }
            ?: return Decision(false, "Checkmate can't tell which subject '$chapter' belongs to.", "SUBJECT_UNKNOWN")

        val cardTitle = p.optStr("title")?.take(120) ?: "Retention: $chapter ($targetQs Qs)"
        val today = PlanStore.getTodayTasksSnapshot_Sync()
        val open = today.any {
            it.state != TaskState.DONE && it.state != TaskState.SKIPPED &&
                norm(it.subject) == norm(resolvedSubject) && norm(it.topic) == norm(cardTitle)
        }
        if (open) return Decision(false, "Today's plan already has an open retention task for $resolvedSubject: $cardTitle.", "ALREADY_PLANNED")

        val force = p.optBoolean("force", false)
        val requested = p.optStr("scheduled_start_time")
        var forcedNote = ""
        val start: String? = if (requested != null) {
            slotProblem(requested, minutes, ignoreTaskId = null, force = force)?.let { return Decision(false, it.message, it.code) }
            if (force) forcedNote = describeForce(requested, minutes, ignoreTaskId = null)
            requested
        } else {
            firstFreeStartFromNow(minutes, ignoreTaskId = null)
        }

        if (p.optBoolean("dry_run", false)) {
            val whereDry = when {
                requested != null -> "at $requested"
                start != null -> "at $start (first free slot)"
                else -> "unscheduled"
            }
            return Decision(true, "Dry run OK: would add retention check $resolvedSubject: $cardTitle ($targetQs Qs, $minutes min) $whereDry.$forcedNote Nothing was changed.", "DRY_RUN_OK")
        }

        val task = StudyTask(
            subject = resolvedSubject,
            topic = cardTitle,
            durationMinutes = minutes,
            isCustom = true,
            taskType = TaskType.REVISION,
            scheduledStartTime = start,
            rationale = "$AI_TASK_MARKER: ${req.reason}".take(300),
            learningIntent = "SCHEDULE_RETENTION_TEST",
            conceptId = matched?.conceptId,
            targetedConceptIds = matched?.conceptId?.let { listOf(it) } ?: emptyList()
        )
        PlanStore.createTask(task)
        RetentionTaskLedger.recordDirect(
            taskId = task.id,
            dayKey = PlanStore.currentDayKey(),
            conceptId = matched?.conceptId,
            subject = resolvedSubject,
            chapter = matched?.chapter ?: chapter,
            topic = topicFilter,
            questionCount = targetQs
        )
        try {
            RetentionCheckManager.createRetentionTestsIfNeeded(context)
        } catch (e: Exception) {
            Log.w(TAG, "createRetentionTestsIfNeeded after direct create failed: ${e.message}")
        }
        val where = when {
            requested != null -> "at $requested"
            start != null -> "at $start (first free slot)"
            else -> "unscheduled"
        }
        return Decision(true, "Added retention check $resolvedSubject: $cardTitle ($targetQs Qs, $minutes min) $where.$forcedNote", "ALLOW", task.id)
    }

    // ── plain study tasks and rescheduling (phone-side guards, see class doc) ───────

    private fun decideCreateStudyTask(req: Pending): Decision {
        val p = req.payload
        val subject = p.optStr("subject") ?: return Decision(false, "The request has no subject.", "MALFORMED")
        val topic = p.optStr("topic") ?: return Decision(false, "The request has no topic.", "MALFORMED")
        val minutes = p.optInt("duration_minutes", DEFAULT_STUDY_MINUTES)
        if (minutes !in MIN_STUDY_MINUTES..MAX_STUDY_MINUTES) {
            return Decision(false, "A study task must be $MIN_STUDY_MINUTES-$MAX_STUDY_MINUTES minutes (got $minutes).", "DURATION_OUT_OF_RANGE")
        }
        val taskType = studyTaskType(p.optStr("study_type"))

        val today = PlanStore.getTodayTasksSnapshot_Sync()
        // AI daily task quota limit removed
        val open = today.any {
            it.state != TaskState.DONE && it.state != TaskState.SKIPPED &&
                norm(it.subject) == norm(subject) && norm(it.topic) == norm(topic)
        }
        if (open) return Decision(false, "Today's plan already has an open task for $subject: $topic.", "ALREADY_PLANNED")

        val force = p.optBoolean("force", false)
        val requested = p.optStr("scheduled_start_time")
        var forcedNote = ""
        val start: String? = if (requested != null) {
            slotProblem(requested, minutes, ignoreTaskId = null, force = force)?.let { return Decision(false, it.message, it.code) }
            if (force) forcedNote = describeForce(requested, minutes, ignoreTaskId = null)
            requested
        } else {
            firstFreeStartFromNow(minutes, ignoreTaskId = null)
        }

        if (p.optBoolean("dry_run", false)) {
            val whereDry = when {
                requested != null -> "at $requested"
                start != null -> "at $start (first free slot)"
                else -> "unscheduled (no free ${minutes}-minute slot left today)"
            }
            return Decision(true, "Dry run OK: would add $subject: $topic ($minutes min) $whereDry.$forcedNote Nothing was changed.", "DRY_RUN_OK")
        }

        val task = StudyTask(
            subject = subject,
            topic = topic,
            durationMinutes = minutes,
            isCustom = true, // student-visible like a typed task, so a replan keeps it and its duration stays editable
            taskType = taskType,
            scheduledStartTime = start,
            rationale = "$AI_TASK_MARKER: ${req.reason}".take(300)
        )
        PlanStore.addCustomTask(task)
        val where = when {
            requested != null -> "at $requested"
            start != null -> "at $start (first free slot)"
            else -> "unscheduled (no free ${minutes}-minute slot left today)"
        }
        return Decision(true, "Added $subject: $topic ($minutes min) to today's plan $where.$forcedNote", "ALLOW", task.id)
    }

    private fun decideScheduleTask(req: Pending): Decision {
        val p = req.payload
        val id = p.optStr("task_id") ?: return Decision(false, "The request has no task_id.", "MALFORMED")
        val start = p.optStr("scheduled_start_time") ?: return Decision(false, "The request has no start time.", "MALFORMED")
        if (!HHMM.matches(start)) return Decision(false, "'$start' is not a valid HH:mm time.", "INVALID_TIME")

        val task = PlanStore.getTodayTasksSnapshot_Sync().firstOrNull { it.id == id }
            ?: return Decision(false, "No task with that id in today's plan (it may belong to another day or have been removed).", "UNKNOWN_TASK_ID")
        if (task.state != TaskState.PENDING) {
            return Decision(false, "That task is ${task.state}; only pending tasks can be moved.", "TASK_NOT_PENDING")
        }

        val requestedMinutes = if (p.has("duration_minutes") && !p.isNull("duration_minutes")) p.optInt("duration_minutes", 0) else null
        if (requestedMinutes != null) {
            if (requestedMinutes !in MIN_STUDY_MINUTES..MAX_STUDY_MINUTES) {
                return Decision(false, "Duration must be $MIN_STUDY_MINUTES-$MAX_STUDY_MINUTES minutes (got $requestedMinutes).", "DURATION_OUT_OF_RANGE")
            }
            if (!task.isCustom && requestedMinutes != task.durationMinutes) {
                return Decision(false, "Checkmate sized this repair task itself; ask only for a new time, not a new length.", "DURATION_LOCKED")
            }
        }
        val minutes = requestedMinutes ?: task.durationMinutes

        if (start == task.scheduledStartTime && minutes == task.durationMinutes) {
            return Decision(false, "That task is already scheduled for $start.", "NO_OP_ALREADY_APPLIED")
        }
        val force = p.optBoolean("force", false)
        slotProblem(start, minutes, ignoreTaskId = task.id, force = force)?.let { return Decision(false, it.message, it.code) }
        val forcedNote = if (force) describeForce(start, minutes, ignoreTaskId = task.id) else ""

        if (p.optBoolean("dry_run", false)) {
            return Decision(true, "Dry run OK: would move ${task.subject}: ${task.topic} to $start for $minutes min.$forcedNote Nothing was changed.", "DRY_RUN_OK", task.id)
        }

        PlanStore.updateTaskScheduleAndDuration(task.id, start, minutes)
        return Decision(true, "Moved ${task.subject}: ${task.topic} to $start for $minutes min.$forcedNote", "ALLOW", task.id)
    }

    // ── plan edits: update / delete / batch / sync (phone-side guards, see class doc) ───────

    private fun studyTaskType(s: String?): TaskType = when (s) {
        "LECTURE" -> TaskType.LECTURE
        "REVISION" -> TaskType.REVISION
        "READING" -> TaskType.READING
        else -> TaskType.PRACTICE
    }

    /** Checkmate's own engine task (repair / retention / qbank). Time may move; topic and length are Checkmate's.
     *  AI-created custom retention tasks have isCustom=true and remain editable over MCP. */
    private fun isEngineTask(t: StudyTask): Boolean = !t.isCustom

    private fun decideDeleteTask(req: Pending): Decision {
        val p = req.payload
        val id = p.optStr("task_id") ?: return Decision(false, "The request has no task_id.", "MALFORMED")
        val task = PlanStore.getTodayTasksSnapshot_Sync().firstOrNull { it.id == id }
            ?: return Decision(false, "No task with that id in today's plan (it may belong to another day or have been removed).", "UNKNOWN_TASK_ID")
        if (task.state != TaskState.PENDING) {
            return Decision(false, "That task is ${task.state}; only pending tasks can be deleted.", "TASK_NOT_PENDING")
        }
        if (p.optBoolean("dry_run", false)) {
            return Decision(true, "Dry run OK: would delete ${task.subject}: ${task.topic}. Nothing was changed.", "DRY_RUN_OK", task.id)
        }
        // Same release sequence as HomeViewModel.removeTask, so an outside delete behaves exactly like the student's own.
        GapTaskLedger.releaseIfActiveTask(task.id)
        QbankDailyTaskManager.releaseIfSessionTask(task.id)
        RetentionTaskLedger.releaseIfTask(task.id)
        PlanStore.removeTask(task.id)
        return Decision(true, "Deleted ${task.subject}: ${task.topic} from today's plan.", "ALLOW", task.id)
    }

    private fun decideUpdateTask(req: Pending): Decision {
        val p = req.payload
        val id = p.optStr("task_id") ?: return Decision(false, "The request has no task_id.", "MALFORMED")
        val today = PlanStore.getTodayTasksSnapshot_Sync()
        val task = today.firstOrNull { it.id == id }
            ?: return Decision(false, "No task with that id in today's plan (it may belong to another day or have been removed).", "UNKNOWN_TASK_ID")
        if (task.state != TaskState.PENDING) {
            return Decision(false, "That task is ${task.state}; only pending tasks can be edited.", "TASK_NOT_PENDING")
        }

        val newTopic = p.optStr("topic")?.take(200) ?: task.topic
        val requestedMinutes = if (p.has("duration_minutes") && !p.isNull("duration_minutes")) p.optInt("duration_minutes", 0) else null
        if (requestedMinutes != null && requestedMinutes !in MIN_STUDY_MINUTES..MAX_STUDY_MINUTES) {
            return Decision(false, "Duration must be $MIN_STUDY_MINUTES-$MAX_STUDY_MINUTES minutes (got $requestedMinutes).", "DURATION_OUT_OF_RANGE")
        }
        val newMinutes = requestedMinutes ?: task.durationMinutes
        if (isEngineTask(task)) {
            if (newTopic != task.topic) {
                return Decision(false, "Checkmate wrote this task's topic itself; ask only for a new time.", "TOPIC_LOCKED")
            }
            if (newMinutes != task.durationMinutes) {
                return Decision(false, "Checkmate sized this task itself; ask only for a new time, not a new length.", "DURATION_LOCKED")
            }
        }
        val requestedStart = p.optStr("scheduled_start_time")
        if (requestedStart != null && !HHMM.matches(requestedStart)) {
            return Decision(false, "'$requestedStart' is not a valid HH:mm time.", "INVALID_TIME")
        }
        val newStart = requestedStart ?: task.scheduledStartTime

        if (newTopic == task.topic && newMinutes == task.durationMinutes && newStart == task.scheduledStartTime) {
            return Decision(false, "Nothing to change: the task already has those values.", "NO_OP_ALREADY_APPLIED")
        }
        val force = p.optBoolean("force", false)
        var forcedNote = ""
        val timeChanged = newStart != task.scheduledStartTime || newMinutes != task.durationMinutes
        if (newStart != null && timeChanged) {
            slotProblem(newStart, newMinutes, ignoreTaskId = task.id, force = force)?.let { return Decision(false, it.message, it.code) }
            if (force) forcedNote = describeForce(newStart, newMinutes, ignoreTaskId = task.id)
        }
        if (p.optBoolean("dry_run", false)) {
            return Decision(true, "Dry run OK: would update ${task.subject}: $newTopic (${newMinutes} min${newStart?.let { " at $it" } ?: ""}).$forcedNote Nothing was changed.", "DRY_RUN_OK", task.id)
        }
        // One write for topic + length + time, so the plan never shows a half-applied edit.
        PlanStore.saveTodayTasks(
            today.map { if (it.id == task.id) it.copy(topic = newTopic, durationMinutes = newMinutes, scheduledStartTime = newStart) else it }
        )
        return Decision(true, "Updated ${task.subject}: $newTopic (${newMinutes} min${newStart?.let { " at $it" } ?: ""}).$forcedNote", "ALLOW", task.id)
    }

    /**
     * All-or-nothing day plan. Every item is checked against the plan as it WOULD look after the earlier
     * items (so two items can't claim the same slot), with the same rules as a single create / move.
     * Any failure rejects the whole batch and writes nothing; success is a single plan write.
     */
    private data class PendingRetentionRecord(
        val taskId: String,
        val conceptId: String?,
        val subject: String,
        val chapter: String,
        val topic: String?,
        val questionCount: Int
    )

    private suspend fun decideBatchSchedule(context: Context, req: Pending): Decision {
        val p = req.payload
        val items = p.optJSONArray("items") ?: return Decision(false, "The request has no items.", "MALFORMED")
        if (items.length() < 1 || items.length() > MAX_BATCH_ITEMS) {
            return Decision(false, "A batch needs 1-$MAX_BATCH_ITEMS items (got ${items.length()}).", "MALFORMED")
        }
        val dry = p.optBoolean("dry_run", false)
        var working: List<StudyTask> = PlanStore.getTodayTasksSnapshot_Sync()
        var created = 0
        var moved = 0
        val pendingRetentions = mutableListOf<PendingRetentionRecord>()
        var cachedModel: com.checkmate.learning.model.StudentModel? = null

        fun fail(i: Int, code: String, message: String) =
            Decision(false, "Batch rejected, nothing was applied. Item ${i + 1}: $message", code)

        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: return fail(i, "MALFORMED", "not an object.")
            val force = item.optBoolean("force", false)
            when (item.optStr("op")) {
                "create" -> {
                    val subject = item.optStr("subject") ?: return fail(i, "MALFORMED", "no subject.")
                    val topic = item.optStr("topic") ?: return fail(i, "MALFORMED", "no topic.")
                    val minutes = item.optInt("duration_minutes", DEFAULT_STUDY_MINUTES)
                    if (minutes !in MIN_STUDY_MINUTES..MAX_STUDY_MINUTES) {
                        return fail(i, "DURATION_OUT_OF_RANGE", "a study task must be $MIN_STUDY_MINUTES-$MAX_STUDY_MINUTES minutes (got $minutes).")
                    }
                    // AI daily task quota limit removed
                    if (working.any {
                            it.state != TaskState.DONE && it.state != TaskState.SKIPPED &&
                                norm(it.subject) == norm(subject) && norm(it.topic) == norm(topic)
                        }
                    ) {
                        return fail(i, "ALREADY_PLANNED", "the plan already has an open task for $subject: $topic.")
                    }
                    val requested = item.optStr("scheduled_start_time")
                    val start: String? = if (requested != null) {
                        slotProblem(requested, minutes, ignoreTaskId = null, force = force, tasks = working)
                            ?.let { return fail(i, it.code, it.message) }
                        requested
                    } else {
                        firstFreeStartFromNow(minutes, ignoreTaskId = null, tasks = working)
                    }
                    working = working + StudyTask(
                        subject = subject,
                        topic = topic,
                        durationMinutes = minutes,
                        isCustom = true,
                        taskType = studyTaskType(item.optStr("study_type")),
                        scheduledStartTime = start,
                        rationale = "$AI_TASK_MARKER: ${req.reason}".take(300)
                    )
                    created += 1
                }
                "create_retention" -> {
                    val chapter = item.optStr("chapter") ?: return fail(i, "MALFORMED", "no chapter.")
                    val topicFilter = item.optStr("topic")
                    val targetQs = item.optInt("target_questions", 15).coerceIn(1, 50)
                    val minutes = if (item.has("duration_minutes") && !item.isNull("duration_minutes")) {
                        item.optInt("duration_minutes", targetQs)
                    } else {
                        targetQs.coerceIn(MIN_STUDY_MINUTES, MAX_STUDY_MINUTES)
                    }
                    if (minutes !in MIN_STUDY_MINUTES..MAX_STUDY_MINUTES) {
                        return fail(i, "DURATION_OUT_OF_RANGE", "a retention task must be $MIN_STUDY_MINUTES-$MAX_STUDY_MINUTES minutes (got $minutes).")
                    }
                    val model = cachedModel ?: StudentModelBuilder.build(context).also { cachedModel = it }
                    val inChapter = model.concepts.values.filter { sameChapter(it.chapter, chapter) }
                    val matched = topicFilter?.let { w -> inChapter.firstOrNull { norm(it.topic) == norm(w) } }
                        ?: inChapter.minByOrNull { it.mastery }
                    val subject = item.optStr("subject")
                        ?: inChapter.firstNotNullOfOrNull { it.subject?.takeIf { s -> s.isNotBlank() } }
                        ?: return fail(i, "SUBJECT_UNKNOWN", "Checkmate can't tell which subject '$chapter' belongs to.")
                    val cardTitle = item.optStr("title")?.take(120) ?: "Retention: $chapter ($targetQs Qs)"
                    if (working.any {
                            it.state != TaskState.DONE && it.state != TaskState.SKIPPED &&
                                norm(it.subject) == norm(subject) && norm(it.topic) == norm(cardTitle)
                        }
                    ) {
                        return fail(i, "ALREADY_PLANNED", "the plan already has an open retention task for $subject: $cardTitle.")
                    }
                    val requested = item.optStr("scheduled_start_time")
                    val start: String? = if (requested != null) {
                        slotProblem(requested, minutes, ignoreTaskId = null, force = force, tasks = working)
                            ?.let { return fail(i, it.code, it.message) }
                        requested
                    } else {
                        firstFreeStartFromNow(minutes, ignoreTaskId = null, tasks = working)
                    }
                    val task = StudyTask(
                        subject = subject,
                        topic = cardTitle,
                        durationMinutes = minutes,
                        isCustom = true,
                        taskType = TaskType.REVISION,
                        scheduledStartTime = start,
                        rationale = "$AI_TASK_MARKER: ${req.reason}".take(300),
                        learningIntent = "SCHEDULE_RETENTION_TEST",
                        conceptId = matched?.conceptId,
                        targetedConceptIds = matched?.conceptId?.let { listOf(it) } ?: emptyList()
                    )
                    working = working + task
                    pendingRetentions += PendingRetentionRecord(
                        taskId = task.id,
                        conceptId = matched?.conceptId,
                        subject = subject,
                        chapter = matched?.chapter ?: chapter,
                        topic = topicFilter,
                        questionCount = targetQs
                    )
                    created += 1
                }
                "move" -> {
                    val id = item.optStr("task_id") ?: return fail(i, "MALFORMED", "no task_id.")
                    val start = item.optStr("scheduled_start_time") ?: return fail(i, "MALFORMED", "no start time.")
                    if (!HHMM.matches(start)) return fail(i, "INVALID_TIME", "'$start' is not a valid HH:mm time.")
                    val task = working.firstOrNull { it.id == id }
                        ?: return fail(i, "UNKNOWN_TASK_ID", "no task with that id in today's plan.")
                    if (task.state != TaskState.PENDING) return fail(i, "TASK_NOT_PENDING", "that task is ${task.state}.")
                    val requestedMinutes = if (item.has("duration_minutes") && !item.isNull("duration_minutes")) item.optInt("duration_minutes", 0) else null
                    if (requestedMinutes != null) {
                        if (requestedMinutes !in MIN_STUDY_MINUTES..MAX_STUDY_MINUTES) {
                            return fail(i, "DURATION_OUT_OF_RANGE", "duration must be $MIN_STUDY_MINUTES-$MAX_STUDY_MINUTES minutes (got $requestedMinutes).")
                        }
                        if (!task.isCustom && requestedMinutes != task.durationMinutes) {
                            return fail(i, "DURATION_LOCKED", "Checkmate sized that repair task itself; ask only for a new time.")
                        }
                    }
                    val minutes = requestedMinutes ?: task.durationMinutes
                    if (start == task.scheduledStartTime && minutes == task.durationMinutes) {
                        return fail(i, "NO_OP_ALREADY_APPLIED", "that task is already scheduled for $start.")
                    }
                    slotProblem(start, minutes, ignoreTaskId = task.id, force = force, tasks = working)
                        ?.let { return fail(i, it.code, it.message) }
                    working = working.map { if (it.id == id) it.copy(scheduledStartTime = start, durationMinutes = minutes) else it }
                    moved += 1
                }
                else -> return fail(i, "UNSUPPORTED_KIND", "op must be 'create', 'create_retention', or 'move'.")
            }
        }

        val summary = "$created added, $moved moved"
        if (dry) return Decision(true, "Dry run OK: batch would apply ($summary). Nothing was changed.", "DRY_RUN_OK")
        PlanStore.saveTodayTasks(working)
        if (pendingRetentions.isNotEmpty()) {
            val dayKey = PlanStore.currentDayKey()
            pendingRetentions.forEach { r ->
                RetentionTaskLedger.recordDirect(
                    taskId = r.taskId,
                    dayKey = dayKey,
                    conceptId = r.conceptId,
                    subject = r.subject,
                    chapter = r.chapter,
                    topic = r.topic,
                    questionCount = r.questionCount
                )
            }
            try {
                RetentionCheckManager.createRetentionTestsIfNeeded(context)
            } catch (e: Exception) {
                Log.w(TAG, "createRetentionTestsIfNeeded after batch failed: ${e.message}")
            }
        }
        return Decision(true, "Batch applied ($summary).", "ALLOW")
    }

    /**
     * Re-times today's PENDING tasks back-to-back, in their current order, from `start_time` (default: the
     * next 5-minute mark after now). The request carries NO task ids, so it can't go stale when a Testmate
     * submit regenerates them (the failure that made batch_schedule reject "no task with that id").
     * Every task keeps its own length, so Checkmate-sized (DURATION_LOCKED) tasks stay legal; ACTIVE and
     * PAUSED tasks stay where they are and count as busy time. Same slot rules as a move: study window and
     * blocked slots (skipped only by `force`), never the past, midnight or another unfinished task.
     * All-or-nothing: if any task has no room, nothing is written and the rejection names it.
     */
    private fun decideRealignSchedule(req: Pending): Decision {
        val p = req.payload
        val force = p.optBoolean("force", false)
        val dry = p.optBoolean("dry_run", false)
        val now = nowMinute()

        val requested = p.optStr("start_time")
        val cursor0: Int = if (requested != null) {
            if (!HHMM.matches(requested)) return Decision(false, "'$requested' is not a valid HH:mm time.", "INVALID_TIME")
            val s = FreeSlotCalculator.parseTimeOrNull(requested)
                ?: return Decision(false, "'$requested' is not a valid HH:mm time.", "INVALID_TIME")
            if (s <= now) {
                return Decision(
                    false,
                    "$requested is not ahead of the current time (${FreeSlotCalculator.formatMinutes(now)}); choose a later time today.",
                    "TIME_IN_PAST"
                )
            }
            s
        } else {
            ((now / 5) + 1) * 5
        }

        val today = PlanStore.getTodayTasksSnapshot_Sync()
        // Stable sort: timed tasks by start time, untimed ones after them in plan order.
        val ordered = today
            .filter { it.state == TaskState.PENDING }
            .sortedBy { t -> t.scheduledStartTime?.let { FreeSlotCalculator.parseTimeOrNull(it) } ?: Int.MAX_VALUE }
        if (ordered.isEmpty()) return Decision(false, "No pending tasks in today's plan to realign.", "NOTHING_TO_REALIGN")

        // Pending tasks give up their old slots; ACTIVE/PAUSED ones stay put and block time.
        val fixed = today.map { if (it.state == TaskState.PENDING) it.copy(scheduledStartTime = null) else it }
        val free: List<FreeSlotCalculator.FreeSlot> = if (force) {
            FreeSlotCalculator.subtractOccupied(listOf(FreeSlotCalculator.FreeSlot(0, MINUTES_PER_DAY)), occupiedRanges(null, fixed))
        } else {
            freeSlotsToday(null, fixed)
        }

        var cursor = cursor0
        val placed = LinkedHashMap<String, Int>()
        for (t in ordered) {
            val slots = free.mapNotNull {
                val s = maxOf(it.startMinute, cursor)
                if (it.endMinute > s) FreeSlotCalculator.FreeSlot(s, it.endMinute) else null
            }
            val start = FreeSlotCalculator.firstFitStart(t.durationMinutes, slots)
                ?: return Decision(
                    false,
                    "Realign rejected, nothing was applied. No room for ${t.subject}: ${t.topic} (${t.durationMinutes} min) " +
                        "after ${FreeSlotCalculator.formatMinutes(cursor)}; ${placed.size} of ${ordered.size} tasks fit." +
                        (if (force) "" else " An earlier start_time or force=true may help."),
                    "NO_ROOM"
                )
            placed[t.id] = start
            cursor = start + t.durationMinutes
        }

        val changed = ordered.count { FreeSlotCalculator.formatMinutes(placed.getValue(it.id)) != it.scheduledStartTime }
        if (changed == 0) {
            return Decision(false, "Every pending task is already lined up from ${FreeSlotCalculator.formatMinutes(cursor0)}.", "NO_OP_ALREADY_APPLIED")
        }

        val (ws, we) = studyWindow()
        val forcedUsed = force && ordered.any {
            val s = placed.getValue(it.id)
            val e = s + it.durationMinutes
            blockedOverlap(s, e) != null || !FreeSlotCalculator.isWithinWindow(s, e, ws, we)
        }
        val forcedNote = if (forcedUsed) " (forced: study window / blocked slot overridden)" else ""
        val lineup = ordered.joinToString("; ") { "${FreeSlotCalculator.formatMinutes(placed.getValue(it.id))} ${it.subject}: ${it.topic}" }
        val head = "${ordered.size} tasks from ${FreeSlotCalculator.formatMinutes(cursor0)}, last ends ${FreeSlotCalculator.formatMinutes(cursor)}.$forcedNote"

        if (dry) return Decision(true, "Dry run OK: would realign $head Nothing was changed. $lineup", "DRY_RUN_OK")
        PlanStore.saveTodayTasks(
            today.map { t -> placed[t.id]?.let { t.copy(scheduledStartTime = FreeSlotCalculator.formatMinutes(it)) } ?: t }
        )
        return Decision(true, "Realigned $head $lineup", "ALLOW")
    }

    /** Pushes every snapshot right now, so the AI's next reads (plan, mastery, interventions) are fresh. */
    private suspend fun decideSyncNow(context: Context): Decision =
        when (GatewaySync.pushAll(context)) {
            GatewaySync.PushResult.OK -> Decision(true, "Pushed fresh snapshots.", "ALLOW")
            GatewaySync.PushResult.SKIPPED_NOT_CONFIGURED -> Decision(false, "The phone has no Testmate URL/token configured.", "SYNC_NOT_CONFIGURED")
            else -> Decision(false, "Some snapshots could not be pushed (network or server error).", "SYNC_FAILED")
        }

    /** Hybrid sleep-day rollover triggered via MCP ("I'm sleeping" / [ROLLOVER_DAY]). */
    private suspend fun decideRolloverDay(context: Context, req: Pending): Decision {
        if (req.payload.optBoolean("dry_run", false)) {
            val cur = PlanStore.getTodayTasksSnapshot_Sync()
            val done = cur.count { it.state == TaskState.DONE }
            val pending = cur.count {
                it.state != TaskState.DONE && it.state != TaskState.SKIPPED &&
                    !(!it.isCustom && it.topic.startsWith("Q-bank (test prep):"))
            }
            return Decision(true, "Dry run OK: would close ${PlanStore.currentDayKey()} (archive $done DONE, carry $pending unfinished). Nothing was changed.", "DRY_RUN_OK")
        }
        val res = SleepRolloverManager.performManualRollover(context, reason = "mcp_sleep")
        return Decision(
            true,
            "Rolled over study day ${res.oldDayKey} -> ${res.newDayKey} (archived ${res.archivedDoneCount} DONE, carried ${res.carriedPendingCount} unfinished, synced to peer).",
            "ALLOW"
        )
    }

    private fun nowMinute(): Int {
        val c = Calendar.getInstance()
        return c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE)
    }

    private data class SlotProblem(val code: String, val message: String)

    /**
     * Everything an outside AI needs to plan without guessing, pushed inside the today_plan snapshot:
     * study window, blocked slots, free gaps from now, AI-task quota, and when the plan day rolls over
     * (task ids change then). Built from the same helpers the policy checks use, so it can't drift.
     */
    fun constraintsSnapshot(): JSONObject {
        val (ws, we) = studyWindow()
        val blocked = JSONArray()
        ConsultationProfile.load().blockedSlots.forEach {
            // Zero-pad ("9:00" -> "09:00"): the gateway only accepts HH:MM and silently drops anything else.
            fun hhmm(t: String) = FreeSlotCalculator.parseTimeOrNull(t)?.let { m -> FreeSlotCalculator.formatMinutes(m) } ?: t
            blocked.put(JSONObject().put("label", it.label.trim()).put("start", hhmm(it.startTime)).put("end", hhmm(it.endTime)))
        }
        val free = JSONArray()
        freeSlotsFromNow(null).forEach {
            free.put(
                JSONObject()
                    .put("start", FreeSlotCalculator.formatMinutes(it.startMinute))
                    .put("end", FreeSlotCalculator.formatMinutes(it.endMinute))
                    .put("minutes", it.durationMinutes)
            )
        }
        val used = PlanStore.getTodayTasksSnapshot_Sync().count { it.rationale.startsWith(AI_TASK_MARKER) }
        val now = System.currentTimeMillis()
        val midnight = Calendar.getInstance().apply {
            add(Calendar.DAY_OF_YEAR, 1)
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        return JSONObject()
            .put("study_start", FreeSlotCalculator.formatMinutes(ws))
            .put("study_end", FreeSlotCalculator.formatMinutes(we))
            .put("blocked_slots", blocked)
            .put("free_slots_from_now", free)
            .put("ai_tasks_today", used)
            .put("ai_task_limit", MAX_AI_TASKS_PER_DAY)
            .put("min_study_minutes", MIN_STUDY_MINUTES)
            .put("max_study_minutes", MAX_STUDY_MINUTES)
            .put("now_ms", now)
            .put("rolls_over_ms", midnight.timeInMillis)
            .put("utc_offset_minutes", java.util.TimeZone.getDefault().getOffset(now) / 60000)
    }

    /** The student's study window today in minutes-from-midnight (same prefs and defaults as the planner). */
    private fun studyWindow(): Pair<Int, Int> {
        val startStr = CheckmatePrefs.getString("study_start", "06:00") ?: "06:00"
        val endStr = CheckmatePrefs.getString("study_end", "22:00") ?: "22:00"
        val start = FreeSlotCalculator.parseTimeOrNull(startStr) ?: (6 * 60)
        val end = FreeSlotCalculator.parseTimeOrNull(endStr) ?: (22 * 60)
        return start to end
    }

    /** Unfinished tasks that already have a time, as (start, end) minutes. */
    private fun occupiedRanges(
        ignoreTaskId: String?,
        tasks: List<StudyTask> = PlanStore.getTodayTasksSnapshot_Sync()
    ): List<Pair<Int, Int>> =
        tasks.mapNotNull { t ->
            if (t.id == ignoreTaskId || t.state == TaskState.DONE || t.state == TaskState.SKIPPED) return@mapNotNull null
            val s = t.scheduledStartTime?.let { FreeSlotCalculator.parseTimeOrNull(it) } ?: return@mapNotNull null
            s to (s + t.durationMinutes)
        }

    /** Free time today: study window minus blocked slots minus every OTHER unfinished task that already has a time. */
    private fun freeSlotsToday(
        ignoreTaskId: String?,
        tasks: List<StudyTask> = PlanStore.getTodayTasksSnapshot_Sync()
    ): List<FreeSlotCalculator.FreeSlot> {
        // Same prefs and defaults HomeViewModel.findNextFreeSlot reads, so both agree on "today's window".
        val studyStart = CheckmatePrefs.getString("study_start", "06:00") ?: "06:00"
        val studyEnd = CheckmatePrefs.getString("study_end", "22:00") ?: "22:00"
        val free = FreeSlotCalculator.computeFreeSlots(ConsultationProfile.load().blockedSlots, studyStart, studyEnd)
        return FreeSlotCalculator.subtractOccupied(free, occupiedRanges(ignoreTaskId, tasks))
    }

    /** Free slots with the part that already passed cut off, for "first slot from now" searches. */
    private fun freeSlotsFromNow(
        ignoreTaskId: String?,
        tasks: List<StudyTask> = PlanStore.getTodayTasksSnapshot_Sync()
    ): List<FreeSlotCalculator.FreeSlot> {
        val now = nowMinute()
        return freeSlotsToday(ignoreTaskId, tasks).mapNotNull {
            val s = maxOf(it.startMinute, now)
            if (it.endMinute > s) FreeSlotCalculator.FreeSlot(s, it.endMinute) else null
        }
    }

    private fun firstFreeStartFromNow(
        minutes: Int,
        ignoreTaskId: String?,
        tasks: List<StudyTask> = PlanStore.getTodayTasksSnapshot_Sync()
    ): String? =
        FreeSlotCalculator.firstFitStart(minutes, freeSlotsFromNow(ignoreTaskId, tasks))?.let { FreeSlotCalculator.formatMinutes(it) }

    /**
     * Null when [startHHmm] for [minutes] is allowed today; otherwise a coded problem with a message the
     * AI can act on. With [force] the study window and blocked slots are ignored; the past, midnight and
     * other unfinished tasks are still enforced.
     */
    private fun slotProblem(
        startHHmm: String,
        minutes: Int,
        ignoreTaskId: String?,
        force: Boolean,
        tasks: List<StudyTask> = PlanStore.getTodayTasksSnapshot_Sync()
    ): SlotProblem? {
        if (!HHMM.matches(startHHmm)) return SlotProblem("INVALID_TIME", "'$startHHmm' is not a valid HH:mm time.")
        val start = FreeSlotCalculator.parseTimeOrNull(startHHmm)
            ?: return SlotProblem("INVALID_TIME", "'$startHHmm' is not a valid HH:mm time.")
        val now = nowMinute()
        if (start <= now) {
            return SlotProblem(
                "TIME_IN_PAST",
                "$startHHmm is not ahead of the current time (${FreeSlotCalculator.formatMinutes(now)}); choose a later time today."
            )
        }
        val end = start + minutes
        if (end > MINUTES_PER_DAY) {
            return SlotProblem("PAST_MIDNIGHT", "$startHHmm for $minutes min would run past midnight; Checkmate only plans today.")
        }
        val range = "$startHHmm-${FreeSlotCalculator.formatMinutes(end)}"
        val suggestion = firstFreeStartFromNow(minutes, ignoreTaskId, tasks)
        val suggestionText = if (suggestion != null) " First free $minutes-minute slot today starts at $suggestion."
        else " There is no free $minutes-minute slot left today."

        // Overlap with another unfinished task: never overridable.
        if (occupiedRanges(ignoreTaskId, tasks).any { start < it.second && end > it.first }) {
            return SlotProblem("OVERLAP", "$range overlaps another unfinished task in today's plan; force cannot override that.$suggestionText")
        }
        if (force) return null

        val blocked = blockedOverlap(start, end)
        if (blocked != null) {
            return SlotProblem("BLOCKED_SLOT", "$range overlaps the blocked slot '$blocked'. Resend with force=true to override it.$suggestionText")
        }
        val (ws, we) = studyWindow()
        if (!FreeSlotCalculator.isWithinWindow(start, end, ws, we)) {
            return SlotProblem(
                "OUTSIDE_WINDOW",
                "$range is outside the student's study window (${FreeSlotCalculator.formatMinutes(ws)}-${FreeSlotCalculator.formatMinutes(we)}). Resend with force=true to override it.$suggestionText"
            )
        }
        return null
    }

    /** Label of the first blocked slot overlapping [start, end), or null. Unparseable slots are ignored. */
    private fun blockedOverlap(start: Int, end: Int): String? {
        val hit = ConsultationProfile.load().blockedSlots.firstOrNull { slot ->
            val s = FreeSlotCalculator.parseTimeOrNull(slot.startTime) ?: return@firstOrNull false
            val e = FreeSlotCalculator.parseTimeOrNull(slot.endTime) ?: return@firstOrNull false
            if (e > s) start < e && end > s
            else if (e < s) (start < e && end > 0) || (start < MINUTES_PER_DAY && end > s)
            else false
        } ?: return null
        return hit.label.ifBlank { "blocked time" }
    }

    /** Suffix for an accepted forced request that really did bypass the window or a blocked slot. */
    private fun describeForce(startHHmm: String, minutes: Int, ignoreTaskId: String?): String {
        val code = slotProblem(startHHmm, minutes, ignoreTaskId, force = false)?.code
        return if (code == "OUTSIDE_WINDOW" || code == "BLOCKED_SLOT") " (forced: study window / blocked slot overridden)" else ""
    }

    /**
     * Builds one [LearningDecisionEngine.CandidateIntervention] and hands it to the orchestrator
     * as a single-candidate report. With a matching concept it is REPAIR_CONCEPT, which enters
     * GapTaskLedger and so gets the normal Testmate session/evidence loop; otherwise it is the
     * chapter-level ASSIGN_TARGETED_SET (no concept id, so no ledger tracking, same as the
     * engine's own chapter-level candidates).
     */
    private suspend fun runCandidate(
        context: Context,
        chapter: String?,
        subject: String?,
        topic: String?,
        concept: String?,
        minutes: Int,
        chapterLevelOnly: Boolean,
        reason: String
    ): Decision {
        if (chapter.isNullOrBlank()) return Decision(false, "The request has no chapter.", "MALFORMED")

        val model = StudentModelBuilder.build(context)
        val inChapter = model.concepts.values.filter { sameChapter(it.chapter, chapter) }

        val resolvedSubject = subject?.takeIf { it.isNotBlank() }
            ?: inChapter.firstNotNullOfOrNull { it.subject?.takeIf { s -> s.isNotBlank() } }
            ?: return Decision(
                false,
                "Checkmate can't tell which subject '$chapter' belongs to.",
                "SUBJECT_UNKNOWN"
            )

        // Weakest concept in the chapter unless the request named one (matched by topic/concept name).
        val wanted = concept ?: topic
        val matched = if (chapterLevelOnly) null else {
            wanted?.let { w -> inChapter.firstOrNull { norm(it.topic) == norm(w) || norm(it.conceptId) == norm(w) } }
                ?: inChapter.minByOrNull { it.mastery }
        }

        val candidate = LearningDecisionEngine.CandidateIntervention(
            intent = if (matched != null) {
                LearningDecisionEngine.LearningInterventionIntent.REPAIR_CONCEPT
            } else {
                LearningDecisionEngine.LearningInterventionIntent.ASSIGN_TARGETED_SET
            },
            conceptId = matched?.conceptId,
            subject = resolvedSubject,
            chapter = matched?.chapter ?: chapter,
            topic = matched?.topic ?: topic,
            durationMinutes = minutes,
            expectedGain = 0.0,
            priorityScore = 0.0,
            rationale = "Requested by an AI assistant: $reason"
        )

        val now = System.currentTimeMillis()
        val report = LearningDecisionEngine.DecisionReport(
            studentId = LearningIds.LOCAL_STUDENT_ID,
            examType = ConsultationProfile.load().examTarget,
            generatedAt = now,
            candidates = listOf(candidate)
        )
        val result = LearningInterventionOrchestrator.from(context)
            .executeTopCandidate(report, now, excludeReplanDay = true)
        return toDecision(result)
    }

    private fun toDecision(result: LearningInterventionOrchestrator.OrchestrationResult): Decision =
        when (val outcome = result.outcome) {
            is LearningInterventionOrchestrator.OrchestrationOutcome.Created ->
                Decision(true, "Task created on the phone.", "ALLOW", outcome.taskId)
            is LearningInterventionOrchestrator.OrchestrationOutcome.NoExecutableCandidate -> {
                val first = result.rejections.firstOrNull()
                Decision(false, first?.detail ?: "No task was created.", sourceName(first?.source))
            }
        }

    private fun sourceName(source: LearningInterventionOrchestrator.RejectionSource?): String = when (source) {
        null -> "NONE"
        is LearningInterventionOrchestrator.RejectionSource.NotMappable -> "NOT_MAPPABLE"
        is LearningInterventionOrchestrator.RejectionSource.PolicyRejected -> "POLICY_${source.reason.name}"
        is LearningInterventionOrchestrator.RejectionSource.TaskIdCollision -> "TASK_ID_COLLISION"
        is LearningInterventionOrchestrator.RejectionSource.AlreadyCovered -> "ALREADY_COVERED"
        is LearningInterventionOrchestrator.RejectionSource.AlreadyActive -> "ALREADY_ACTIVE"
        is LearningInterventionOrchestrator.RejectionSource.AlreadyReplannedToday -> "ALREADY_REPLANNED_TODAY"
        is LearningInterventionOrchestrator.RejectionSource.NoOpAlreadyApplied -> "NO_OP_ALREADY_APPLIED"
    }

    // ── name matching (mirrors lib/ft-schedule.ts normalizeChapter on the server) ──
    private fun norm(s: String?): String =
        s.orEmpty().lowercase().replace("&", "and").replace(Regex("[^a-z0-9]+"), "")

    /** Equal after normalizing, or one is a leading part of the other (>= 8 chars so short
     *  names only ever match exactly). The server sends Testmate's canonical chapter name;
     *  the phone's concept rows carry whatever the report used. */
    private fun sameChapter(a: String?, b: String?): Boolean {
        val x = norm(a)
        val y = norm(b)
        if (x.isEmpty() || y.isEmpty()) return false
        if (x == y) return true
        val (short, long) = if (x.length <= y.length) x to y else y to x
        return short.length >= 8 && long.startsWith(short)
    }

    // ── HTTP ────────────────────────────────────────────────────────────────────
    private fun pull(base: String, token: String): List<Pending>? {
        val request = Request.Builder()
            .url("$base/api/gateway/requests")
            .addHeader("Authorization", "Bearer $token")
            .get()
            .build()
        return try {
            client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Log.w(TAG, "pull: HTTP ${resp.code}")
                    markPullDown("http_${resp.code}")
                    return null
                }
                markPullUp()
                val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("requests") ?: return emptyList()
                (0 until arr.length()).mapNotNull { i ->
                    val o = arr.optJSONObject(i) ?: return@mapNotNull null
                    val id = o.optString("request_id", "")
                    if (id.isBlank()) return@mapNotNull null
                    Pending(
                        id = id,
                        kind = o.optString("kind", ""),
                        payload = o.optJSONObject("payload") ?: JSONObject(),
                        reason = o.optString("reason", "")
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "pull failed: ${e.message}")
            markPullDown(e.javaClass.simpleName)
            null
        }
    }

    /** Telemetry: report the request-queue pull only when it flips between up and down, not on
     *  every ~2 minute poll. */
    @Volatile private var pullDown = false

    private fun markPullDown(reason: String) {
        if (pullDown) return
        pullDown = true
        TelemetryClient.emit("GW_PULL_FAILED", null, status = "error", payload = JSONObject().put("reason", reason))
    }

    private fun markPullUp() {
        if (!pullDown) return
        pullDown = false
        TelemetryClient.emit("GW_PULL_RECOVERED", null)
    }

    private fun report(base: String, token: String, id: String, d: Decision): Boolean {
        val body = JSONObject().apply {
            put("status", if (d.accepted) "accepted" else "rejected")
            put(
                "result",
                JSONObject().apply {
                    put("message", d.message.take(MAX_MESSAGE))
                    put("policy_decision", d.policyDecision)
                    d.taskId?.let { put("task_id", it) }
                }
            )
        }.toString().toRequestBody("application/json".toMediaType())
        val request = Request.Builder()
            .url("$base/api/gateway/requests/$id")
            .addHeader("Authorization", "Bearer $token")
            .post(body)
            .build()
        return try {
            client.newCall(request).execute().use { resp ->
                Log.d(TAG, "report $id: HTTP ${resp.code}")
                resp.isSuccessful
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "report $id failed: ${e.message}")
            false
        }
    }

    // ── idempotency memory (last few decisions, so a lost report is re-sent, never re-run) ──
    private fun handled(id: String): Decision? {
        val arr = loadHandled()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("id") == id) {
                return Decision(
                    accepted = o.optBoolean("accepted"),
                    message = o.optString("message"),
                    policyDecision = o.optString("policy"),
                    taskId = o.optString("task_id").takeIf { it.isNotBlank() }
                )
            }
        }
        return null
    }

    private fun remember(id: String, d: Decision) {
        val old = loadHandled()
        val kept = JSONArray()
        val start = maxOf(0, old.length() - (MAX_HANDLED - 1))
        for (i in start until old.length()) kept.put(old.get(i))
        kept.put(
            JSONObject()
                .put("id", id)
                .put("accepted", d.accepted)
                .put("message", d.message)
                .put("policy", d.policyDecision)
                .put("task_id", d.taskId ?: "")
        )
        CheckmatePrefs.putString(KEY_HANDLED, kept.toString())
    }

    private fun loadHandled(): JSONArray = try {
        JSONArray(CheckmatePrefs.getString(KEY_HANDLED, null) ?: "[]")
    } catch (_: Exception) {
        JSONArray()
    }

    // ── config (same prefs + allow-list as GatewaySync / TestmateApi) ──
    private fun baseUrl(): String? {
        val saved = CheckmatePrefs.getString(TestmateApi.PREF_BASE_URL, null)?.trim()?.trimEnd('/')
            ?.takeIf { it.isNotBlank() } ?: return null
        if (!TestmateApi.isAllowedBaseUrl(saved)) {
            Log.w(TAG, "Stored Testmate base URL failed the allow-list check — not syncing requests")
            return null
        }
        return saved
    }

    // Same per-device switch as GatewaySync (see GatewaySync.PREF_ENABLED): off = never claim requests.
    private fun token(): String? =
        if (!CheckmatePrefs.getBoolean(GatewaySync.PREF_ENABLED, true)) null
        else CheckmatePrefs.getString(TestmateApi.PREF_TOKEN, null)?.trim()?.takeIf { it.isNotBlank() }

    private fun JSONObject.optStr(key: String): String? =
        if (has(key) && !isNull(key)) optString(key).trim().takeIf { it.isNotBlank() && it != "null" } else null
}
