package com.checkmate.testmate

import android.util.Log
import com.checkmate.core.CheckmatePrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Thin REST client for the Testmate test-prep platform
 * (test-platform-blueprint.md §3 — Phase 6: Checkmate integration).
 *
 * Hits the already-stabilized API surface directly:
 *   GET  /api/sessions/:id/results
 *   GET  /api/sessions/:id/leaderboard
 *   POST /api/tests/targeted   (P0b — see [createTargetedTest])
 *
 * Base URL + token are configured in Settings → Test Platform and stored via
 * CheckmatePrefs (same pattern as the LLM provider keys in LlmGateway).
 * No coupling to the Next.js/Supabase web frontend — Checkmate is "just
 * another client hitting these endpoints" per spec §5.
 */
object TestmateApi {

    private const val TAG = "TestmateApi"
    const val PREF_BASE_URL = "testmate_base_url"
    const val PREF_TOKEN    = "testmate_token"

    // ── Base URL allow-list ──────────────────────────────────────────────────
    // Settings → Test Platform only lets a value be saved if it passes
    // [isAllowedBaseUrl], and [baseUrl] below re-checks it on every read — so a
    // value written some other way (e.g. directly to SharedPrefs, or a stale
    // value saved before this allow-list existed) can't quietly redirect
    // Testmate API calls, which carry the access token, to an
    // attacker-controlled host. Exactly three hosts are allowed:
    //  1. testmate2.com, or any subdomain of it (e.g. api.testmate2.com).
    //  2. testmate2.vercel.app — exact match only, not any *.vercel.app, since
    //     that would allow-list every other Vercel-hosted app too. This is the
    //     current production deployment host (testmate2.com isn't live yet).
    //  3. This specific Testmate Supabase project's auth-verify endpoint —
    //     used for the magic-link flow, not general API calls, but it's a
    //     legitimate Testmate-owned endpoint so it's allow-listed too.
    private const val VERCEL_HOST = "testmate2.vercel.app"
    private const val SUPABASE_AUTH_HOST = "donhabgdgdkygcklqxdj.supabase.co"
    private const val SUPABASE_AUTH_PATH_PREFIX = "/auth/v1/verify"

    /**
     * True if [raw] is an https URL whose host is testmate2.com (or a subdomain),
     * exactly testmate2.vercel.app, or this project's Supabase auth-verify host+path.
     * Anything else — a different domain, a bare IP, http (not https), a lookalike
     * domain, etc. — is rejected.
     */
    fun isAllowedBaseUrl(raw: String): Boolean {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isBlank()) return false

        val uri = try { java.net.URI(trimmed) } catch (_: Exception) { return false }
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        val host = uri.host?.lowercase() ?: return false

        if (host == "testmate2.com" || host.endsWith(".testmate2.com")) return true
        if (host == VERCEL_HOST) return true
        if (host == SUPABASE_AUTH_HOST && (uri.path ?: "").startsWith(SUPABASE_AUTH_PATH_PREFIX)) return true

        return false
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private fun baseUrl(): String? {
        val saved = CheckmatePrefs.getString(PREF_BASE_URL, null)?.trim()?.trimEnd('/')
            ?.takeIf { it.isNotBlank() } ?: return null
        if (!isAllowedBaseUrl(saved)) {
            Log.w(TAG, "Stored Testmate base URL failed the allow-list check — refusing to use it")
            return null
        }
        return saved
    }

    private fun token(): String? =
        CheckmatePrefs.getString(PREF_TOKEN, null)?.trim()?.takeIf { it.isNotBlank() }

    // BUGFIX (topic="null" corruption, P0b re-intervention loop part 3): Android's bundled
    // org.json turns a genuine JSON `null` into the four-character STRING "null" when read
    // via bare optString(key) — JSONObject.NULL's toString() is literally "null", and
    // optString has no way to distinguish "key held JSON null" from "key held the text
    // null" once it's already stringified. `.takeIf { it.isNotBlank() }` doesn't catch this
    // because "null" is non-blank text, so it silently survives as if it were a real value.
    // Confirmed live: a question with a genuine NULL topic in Testmate's DB (verified via
    // direct query) round-tripped through this exact code path as the STRING "null", which
    // then flowed into Checkmate's GapTaskLedger, changed KnowledgeGraph.conceptId()'s hash
    // (topic is only chapter-folded when it's Kotlin null, not the text "null"), minted a
    // brand-new concept instead of continuing the original one, and got sent back to
    // POST /api/tests/targeted as topic: "null" — which matches zero real questions via
    // that route's exact `.eq('topic', ...)` filter, producing the 422 "no questions
    // available" failure. Every optString(...) read below that can legitimately be null
    // server-side now checks o.isNull(key) FIRST, same pattern selectedAnswer/isCorrect
    // already used two lines below this comment (they were never affected — this closes
    // the gap for the fields that were still using bare optString).
    private fun optStringOrNull(o: JSONObject, key: String): String? =
        if (o.isNull(key)) null else o.optString(key).takeIf { it.isNotBlank() }

    suspend fun fetchResult(sessionId: String): TestmateResultOutcome = withContext(Dispatchers.IO) {
        val base = baseUrl() ?: return@withContext TestmateResultOutcome.Error(
            "Set the Testmate base URL in Settings → Test Platform first."
        )
        val authToken = token() ?: return@withContext TestmateResultOutcome.Error(
            "Set the Testmate access token in Settings → Test Platform first."
        )
        val id = sessionId.trim()
        if (id.isEmpty()) return@withContext TestmateResultOutcome.Error("Enter a session ID.")

        val req = Request.Builder()
            .url("$base/api/sessions/$id/results")
            .addHeader("Authorization", "Bearer $authToken")
            .get()
            .build()

        try {
            val resp = client.newCall(req).execute()
            val bodyStr = resp.body?.string() ?: "{}"
            if (!resp.isSuccessful) {
                Log.e(TAG, "GET /api/sessions/$id/results HTTP ${resp.code} body=$bodyStr")
                return@withContext TestmateResultOutcome.Error(errorMessageFor(resp.code, bodyStr))
            }
            TestmateResultOutcome.Success(parseResult(id, JSONObject(bodyStr)))
        } catch (e: Exception) {
            Log.e(TAG, "fetchResult failed: ${e.message}")
            TestmateResultOutcome.Error("Couldn't reach Testmate: ${e.message ?: "unknown error"}")
        }
    }

    /**
     * P0b — the actual seam that closes the evidence loop. Asks Testmate to build a
     * fresh test out of the student's own wrong/skipped history (or unseen questions,
     * depending on [pool]) for one chapter/topic, and immediately starts a solo session
     * against it, so Checkmate never has to also implement `POST /api/sessions` +
     * question selection itself. See app/api/tests/targeted/route.ts on the Testmate
     * side for exactly how [pool] resolves to a question set.
     *
     * Idempotent by [interventionId] — Testmate's own route returns the SAME test/session
     * on a repeated call with the same [interventionId] rather than creating a duplicate
     * (see that route's doc). Safe to call again if a caller isn't sure whether it already
     * succeeded; [com.checkmate.service.GapTaskManager] still avoids the redundant network
     * call by checking [com.checkmate.planner.intervention.GapTaskLedger.activeTestmateSessionId]
     * first, but this being idempotent is what makes that check "an optimization," not "a
     * correctness requirement."
     */
    suspend fun createTargetedTest(
        interventionId: String,
        chapter: String,
        topic: String?,
        questionCount: Int = 15,
        pool: TestmateQuestionPool = TestmateQuestionPool.WRONG_SKIPPED,
        // NEW (external-report pathway): a report Checkmate parsed locally but that
        // was never actually taken on Testmate has no `questions`/`responses` rows
        // there to look up by chapter — see this function's own class doc and
        // app/api/tests/targeted/route.ts's `external_questions` doc. When non-empty,
        // this REPLACES server-side selection entirely; [questionCount]/[pool] are
        // still sent for logging consistency but have no effect on which questions
        // come back.
        externalQuestions: List<TestmateExternalQuestion> = emptyList(),
        // NEW: exam label (e.g. "NEET-2027") the route appends to the generated test's
        // title as " (NEET-2027)", so the repair/retention report.md carries the same
        // trailing exam suffix an uploaded FT's does — see TestReportParser.TITLE_EXAM_SUFFIX
        // and app/api/tests/targeted/route.ts's `exam` note. Null/blank = omitted from the
        // payload (old title, unchanged).
        exam: String? = null
    ): TestmateTargetedTestOutcome = withContext(Dispatchers.IO) {
        val base = baseUrl() ?: return@withContext TestmateTargetedTestOutcome.Error(
            "Set the Testmate base URL in Settings → Test Platform first."
        )
        val authToken = token() ?: return@withContext TestmateTargetedTestOutcome.Error(
            "Set the Testmate access token in Settings → Test Platform first."
        )
        if (chapter.isBlank()) {
            return@withContext TestmateTargetedTestOutcome.Error("chapter is required to target a test.")
        }

        val payload = JSONObject().apply {
            put("intervention_id", interventionId)
            put("chapter", chapter)
            // BUGFIX (topic-"null" 422 loop): isNotBlank() alone doesn't catch a [topic]
            // that holds the literal 4-character string "null" — that's non-blank text,
            // not a null reference, so it used to sail through and get sent verbatim as
            // "topic":"null", which is the exact text Testmate's 422 error echoed back.
            // See GapTaskLedger.sanitizeTopicOrChapter's doc for where that string
            // actually originates (a Question row corrupted by this same class's own
            // now-fixed parseResult bug, before this fix shipped). Guarding here too,
            // not just at the GapTaskLedger/GapTaskManager source, since this is the
            // last point before the value leaves the device.
            topic?.takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) }
                ?.let { put("topic", it) }
            put("question_count", questionCount)
            put("pool", pool.name)
            exam?.trim()?.takeIf { it.isNotEmpty() }?.let { put("exam", it) }
            if (externalQuestions.isNotEmpty()) {
                put("external_questions", JSONArray().apply {
                    externalQuestions.forEach { eq ->
                        put(JSONObject().apply {
                            put("question_text", eq.questionText)
                            eq.options?.let { opts ->
                                put("options", JSONObject().apply { opts.forEach { (k, v) -> put(k, v) } })
                            }
                            eq.correctOption?.let { put("correct_answer", it) }
                            eq.explanation?.let { put("explanation", it) }
                        })
                    }
                })
            }
        }
        val body = payload.toString().toRequestBody("application/json".toMediaType())

        val req = Request.Builder()
            .url("$base/api/tests/targeted")
            .addHeader("Authorization", "Bearer $authToken")
            .post(body)
            .build()

        try {
            val resp = client.newCall(req).execute()
            val bodyStr = resp.body?.string() ?: "{}"
            if (!resp.isSuccessful) {
                Log.e(TAG, "POST /api/tests/targeted HTTP ${resp.code} body=$bodyStr")
                return@withContext TestmateTargetedTestOutcome.Error(errorMessageFor(resp.code, bodyStr))
            }
            val json = JSONObject(bodyStr)
            val test = json.optJSONObject("test")
            val session = json.optJSONObject("session")
            if (test == null || session == null) {
                return@withContext TestmateTargetedTestOutcome.Error("Testmate response missing test/session.")
            }
            TestmateTargetedTestOutcome.Success(
                TestmateTargetedTest(
                    testId = test.optString("id"),
                    sessionId = session.optString("id"),
                    interventionId = session.optString("intervention_id", interventionId),
                    questionCount = json.optInt("question_count", questionCount)
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "createTargetedTest failed: ${e.message}")
            TestmateTargetedTestOutcome.Error("Couldn't reach Testmate: ${e.message ?: "unknown error"}")
        }
    }

    // ── P0c: Q-bank daily-target bridge (FT-schedule-boosted coverage) ─────────

    /**
     * GET /api/qbank/daily-target — Testmate's self-correcting per-subject
     * coverage/repair/retention breakdown for today, FT-schedule-boosted (see
     * lib/daily-target-engine.ts's own doc). Safe to call repeatedly; each call
     * re-derives from current server state rather than reading a cached number.
     * Feeds [com.checkmate.service.QbankDailyTaskManager], which turns
     * [TestmateDailyTarget.subjectBreakdown]'s per-subject targets into actual
     * [startQbankPractice] sessions.
     */
    suspend fun fetchDailyTarget(): TestmateDailyTargetOutcome = withContext(Dispatchers.IO) {
        val base = baseUrl() ?: return@withContext TestmateDailyTargetOutcome.Error(
            "Set the Testmate base URL in Settings → Test Platform first."
        )
        val authToken = token() ?: return@withContext TestmateDailyTargetOutcome.Error(
            "Set the Testmate access token in Settings → Test Platform first."
        )

        val req = Request.Builder()
            .url("$base/api/qbank/daily-target")
            .addHeader("Authorization", "Bearer $authToken")
            .get()
            .build()

        try {
            val resp = client.newCall(req).execute()
            val bodyStr = resp.body?.string() ?: "{}"
            if (!resp.isSuccessful) {
                Log.e(TAG, "GET /api/qbank/daily-target HTTP ${resp.code} body=$bodyStr")
                return@withContext TestmateDailyTargetOutcome.Error(errorMessageFor(resp.code, bodyStr))
            }
            TestmateDailyTargetOutcome.Success(parseDailyTarget(JSONObject(bodyStr)))
        } catch (e: Exception) {
            Log.e(TAG, "fetchDailyTarget failed: ${e.message}")
            TestmateDailyTargetOutcome.Error("Couldn't reach Testmate: ${e.message ?: "unknown error"}")
        }
    }

    /**
     * POST /api/qbank/practice — the Q-bank COVERAGE-practice sibling of
     * [createTargetedTest]. See that route's own doc for the NEW/WRONG_SKIPPED pool
     * split and why this deliberately never sends/receives an intervention_id (a
     * qbank_practice session must stay structurally invisible to the
     * [GapTaskManager] repair pipeline). Idempotent per chapter/topic/pool — the
     * route hands back a still-live session for the same three instead of forking
     * a duplicate (see [TestmateQbankPractice.reused]), so
     * [com.checkmate.service.QbankDailyTaskManager] can call this again the same
     * day without risk.
     *
     * [pool] only accepts [TestmateQuestionPool.NEW] (coverage drilling — the
     * daily-target use case) or [TestmateQuestionPool.WRONG_SKIPPED] (retry a
     * chapter's past Q-bank misses) — WRONG/SKIPPED alone aren't valid here, unlike
     * [createTargetedTest]'s pool. [questionCount] omitted/null lets the server
     * apply its own default (20 for NEW; uncapped for WRONG_SKIPPED).
     *
     * [checkinChapter] (a Daily Check-In chapter name, e.g. "Kinematics") switches the NEW pool to every
     * question tagged for that check-in chapter (see Testmate lib/checkin-topics.ts); the server then also
     * uses the check-in name as the session's chapter label. [chapter] must still be non-blank here, so
     * callers pass the same name for both.
     *
     * [topics] narrows the session to SEVERAL syllabus topics at once (one combined session; the server
     * labels it with the sorted topics joined by " | "). It is merged with [topic] when both are given.
     */
    suspend fun startQbankPractice(
        chapter: String,
        topic: String? = null,
        pool: TestmateQuestionPool = TestmateQuestionPool.NEW,
        questionCount: Int? = null,
        durationSeconds: Int? = null,
        checkinChapter: String? = null,
        topics: List<String>? = null,
        origin: String? = null // "test_prep" for the FT-schedule auto pick; check-in sessions are tagged server-side
    ): TestmateQbankPracticeOutcome = withContext(Dispatchers.IO) {
        val base = baseUrl() ?: return@withContext TestmateQbankPracticeOutcome.Error(
            "Set the Testmate base URL in Settings → Test Platform first."
        )
        val authToken = token() ?: return@withContext TestmateQbankPracticeOutcome.Error(
            "Set the Testmate access token in Settings → Test Platform first."
        )
        if (chapter.isBlank()) {
            return@withContext TestmateQbankPracticeOutcome.Error("chapter is required for Q-bank practice.")
        }
        if (pool != TestmateQuestionPool.NEW && pool != TestmateQuestionPool.WRONG_SKIPPED) {
            return@withContext TestmateQbankPracticeOutcome.Error(
                "startQbankPractice only supports NEW or WRONG_SKIPPED pools."
            )
        }

        val payload = JSONObject().apply {
            put("chapter", chapter)
            // Same "null"-string guard as createTargetedTest's topic — see that
            // function's own BUGFIX comment.
            topic?.takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) }?.let { put("topic", it) }
            topics?.filter { it.isNotBlank() && !it.equals("null", ignoreCase = true) }
                ?.takeIf { it.isNotEmpty() }
                ?.let { list -> put("topics", org.json.JSONArray(list)) }
            put("pool", pool.name)
            questionCount?.let { put("question_count", it) }
            durationSeconds?.let { put("duration_seconds", it) }
            checkinChapter?.takeIf { it.isNotBlank() }?.let { put("checkin_chapter", it) }
            origin?.takeIf { it.isNotBlank() }?.let { put("origin", it) }
        }
        val body = payload.toString().toRequestBody("application/json".toMediaType())

        val req = Request.Builder()
            .url("$base/api/qbank/practice")
            .addHeader("Authorization", "Bearer $authToken")
            .post(body)
            .build()

        try {
            val resp = client.newCall(req).execute()
            val bodyStr = resp.body?.string() ?: "{}"
            if (!resp.isSuccessful) {
                Log.e(TAG, "POST /api/qbank/practice HTTP ${resp.code} body=$bodyStr")
                return@withContext TestmateQbankPracticeOutcome.Error(errorMessageFor(resp.code, bodyStr))
            }
            val json = JSONObject(bodyStr)
            val test = json.optJSONObject("test")
            val session = json.optJSONObject("session")
            if (test == null || session == null) {
                return@withContext TestmateQbankPracticeOutcome.Error("Testmate response missing test/session.")
            }
            TestmateQbankPracticeOutcome.Success(
                TestmateQbankPractice(
                    testId = test.optString("id"),
                    sessionId = session.optString("id"),
                    questionCount = json.optInt("question_count", questionCount ?: 0),
                    reused = json.optBoolean("reused", false)
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "startQbankPractice failed: ${e.message}")
            TestmateQbankPracticeOutcome.Error("Couldn't reach Testmate: ${e.message ?: "unknown error"}")
        }
    }

    private fun parseDailyTarget(json: JSONObject): TestmateDailyTarget {
        fun subjectBreakdown(): List<TestmateSubjectCoverage> {
            val arr = json.optJSONArray("subject_breakdown") ?: return emptyList()
            return (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                TestmateSubjectCoverage(
                    subject = o.optString("subject"),
                    total = o.optInt("total", 0),
                    completed = o.optInt("completed", 0),
                    remaining = o.optInt("remaining", 0),
                    coverageTarget = o.optInt("coverage_target", 0)
                )
            }
        }

        fun coverageGaps(): List<TestmateCoverageGap>? {
            val arr = json.optJSONArray("coverage_gaps") ?: return null
            return (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                TestmateCoverageGap(
                    chapter = o.optString("chapter"),
                    subject = o.optString("subject"),
                    totalQuestions = o.optInt("total_questions", 0),
                    remainingQuestions = o.optInt("remaining_questions", 0),
                    nextTest = optStringOrNull(o, "next_test"),
                    nextTestDate = optStringOrNull(o, "next_test_date"),
                    nextStudyDeadline = optStringOrNull(o, "next_study_deadline"),
                    daysUntilStudyDeadline = if (o.isNull("days_until_study_deadline")) null else o.optInt("days_until_study_deadline"),
                    urgency = o.optDouble("urgency", 0.0),
                    remainingCoachingModuleQuestions =
                        if (o.has("remaining_coaching_module_questions") && !o.isNull("remaining_coaching_module_questions"))
                            o.optInt("remaining_coaching_module_questions") else null
                )
            }
        }

        fun upcomingTests(): List<TestmateUpcomingFt> {
            val arr = json.optJSONArray("upcoming_tests") ?: return emptyList()
            return (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                fun strings(key: String): List<String> {
                    val a = o.optJSONArray(key) ?: return emptyList()
                    return (0 until a.length()).map { a.getString(it) }
                }
                TestmateUpcomingFt(
                    name = o.optString("name"),
                    testDate = o.optString("test_date"),
                    studyDeadline = o.optString("study_deadline"),
                    studyDeadlineIsCustom = o.optBoolean("study_deadline_is_custom", false),
                    daysUntilTest = o.optInt("days_until_test", 0),
                    daysUntilStudyDeadline = o.optInt("days_until_study_deadline", 0),
                    chapters = strings("chapters"),
                    chaptersWithoutQuestions = strings("chapters_without_questions"),
                    remainingInScope = o.optInt("remaining_in_scope", 0),
                    cumulativeRemaining = o.optInt("cumulative_remaining", 0),
                    requiredPerDay = o.optDouble("required_per_day", 0.0)
                )
            }
        }

        fun ftPressure(): TestmateFtPressure? {
            val o = json.optJSONObject("ft_pressure") ?: return null
            return TestmateFtPressure(
                applied = o.optBoolean("applied", false),
                globalRate = o.optDouble("global_rate", 0.0),
                ftRate = o.optDouble("ft_rate", 0.0),
                baseTarget = o.optInt("base_target", 0),
                boostedTarget = o.optInt("boosted_target", 0),
                boost = o.optInt("boost", 0),
                bindingTest = optStringOrNull(o, "binding_test")
            )
        }

        val todayTargetObj = json.optJSONObject("today_target")
        return TestmateDailyTarget(
            configured = json.optBoolean("configured", false),
            examDate = optStringOrNull(json, "exam_date"),
            syllabusDeadline = optStringOrNull(json, "syllabus_deadline"),
            deadlineSource = optStringOrNull(json, "deadline_source"),
            daysLeft = if (json.isNull("days_left")) null else json.optInt("days_left"),
            totalQuestions = json.optInt("total_questions", 0),
            completedQuestions = json.optInt("completed_questions", 0),
            remainingQuestions = json.optInt("remaining_questions", 0),
            todayCoverageTarget = todayTargetObj?.optInt("coverage", 0) ?: 0,
            todayRepairTarget = todayTargetObj?.optInt("repair", 0) ?: 0,
            todayRetentionTarget = todayTargetObj?.optInt("retention", 0) ?: 0,
            todayTotalTarget = todayTargetObj?.optInt("total", 0) ?: 0,
            subjectBreakdown = subjectBreakdown(),
            todayCompleted = json.optInt("today_completed", 0),
            todayVerifiedTotal = if (json.has("today_verified_total") && !json.isNull("today_verified_total"))
                json.optInt("today_verified_total") else null,
            todayVerifiedPhysChem = if (json.has("today_verified_phys_chem") && !json.isNull("today_verified_phys_chem"))
                json.optInt("today_verified_phys_chem") else null,
            capacityCapped = json.optBoolean("capacity_capped", false),
            upcomingTests = upcomingTests(),
            coverageGaps = coverageGaps(),
            ftPressure = ftPressure(),
            computedAt = json.optString("computed_at")
        )
    }

    private fun errorMessageFor(code: Int, bodyStr: String): String = when (code) {
        401, 403 -> "Testmate rejected the token — check Settings → Test Platform."
        404      -> "No result found for that session ID."
        422      -> "Testmate couldn't build a test from the available questions."
        else     -> "Testmate returned HTTP $code."
    }.let { msg ->
        // Surface a server-provided `error` field when present, without letting
        // a malformed body crash the error path.
        runCatching { JSONObject(bodyStr).optString("error").takeIf { it.isNotBlank() } }
            .getOrNull()?.let { "$msg ($it)" } ?: msg
    }

    private fun parseResult(sessionId: String, json: JSONObject): TestmateResult {
        // BUGFIX (topic="null" corruption): chapter/topic here feed the exact same
        // KnowledgeGraph.conceptId() hash and Testmate `topic` filter as the breakdown
        // rows below — same optStringOrNull guard applies for the same reason.
        fun weakAreas(key: String): List<TestmateWeakArea> {
            val arr = json.optJSONArray(key) ?: return emptyList()
            return (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                TestmateWeakArea(
                    name        = optStringOrNull(o, if (key == "weak_chapters") "chapter" else "topic") ?: "",
                    accuracyPct = o.optDouble("accuracy_pct", 0.0),
                    attempted   = o.optInt("attempted", 0)
                )
            }
        }

        // P0b addition: previously this route's `breakdown` array was fetched but never
        // read — every field below it existed server-side already (see
        // app/api/sessions/[id]/results/route.ts), this is just the client finally parsing
        // it into something TargetedTestEvidenceImporter can write as real evidence.
        fun optionsMap(o: JSONObject): Map<String, String>? {
            val opts = o.optJSONObject("options") ?: return null
            val map = mutableMapOf<String, String>()
            opts.keys().forEach { k -> map[k] = opts.optString(k) }
            return map.takeIf { it.isNotEmpty() }
        }

        val breakdownArr: JSONArray? = json.optJSONArray("breakdown")
        val breakdown = breakdownArr?.let { arr ->
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                TestmateBreakdownRow(
                    questionId       = optStringOrNull(o, "question_id"),
                    questionNumber   = o.optInt("question_number", i + 1),
                    questionText     = optStringOrNull(o, "question_text"),
                    // BUGFIX (topic="null" corruption, P0b re-intervention loop part 3):
                    // chapter/topic/correctAnswer/explanation used to read via bare
                    // optString(...).takeIf { it.isNotBlank() } — see optStringOrNull's own
                    // doc for exactly how that let a genuine NULL survive as the literal
                    // text "null" and mint a bogus new concept. selectedAnswer/isCorrect
                    // were already correct (they used o.isNull(...) first); these four are
                    // now guarded the same way.
                    chapter          = optStringOrNull(o, "chapter"),
                    topic            = optStringOrNull(o, "topic"),
                    correctAnswer    = optStringOrNull(o, "correct_answer"),
                    selectedAnswer   = if (o.isNull("selected_answer")) null else o.optString("selected_answer").takeIf { it.isNotBlank() },
                    isCorrect        = if (o.isNull("is_correct")) null else o.optBoolean("is_correct"),
                    timeSpentSeconds = o.optInt("time_spent_seconds", 0),
                    options          = optionsMap(o),
                    explanation      = optStringOrNull(o, "explanation")
                )
            }
        } ?: emptyList()

        return TestmateResult(
            sessionId          = sessionId,
            testTitle          = json.optString("test_title", "Test"),
            score              = json.optDouble("score", 0.0),
            totalMarks         = json.optDouble("total_marks", 0.0),
            accuracyPct        = json.optDouble("accuracy_pct", 0.0),
            attemptedCount     = json.optInt("attempted_count", 0),
            correctCount       = json.optInt("correct_count", 0),
            incorrectCount     = json.optInt("incorrect_count", 0),
            skippedCount       = json.optInt("skipped_count", 0),
            avgTimePerQuestion = json.optDouble("avg_time_per_question", 0.0),
            weakChapters       = weakAreas("weak_chapters"),
            weakTopics         = weakAreas("weak_topics"),
            rankInSession      = if (json.isNull("rank_in_session")) null else json.optInt("rank_in_session"),
            interventionId     = optStringOrNull(json, "intervention_id"),
            breakdown          = breakdown
        )
    }
}
