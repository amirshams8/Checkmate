package com.checkmate.workmode

/**
 * GatewayEnforcementPolicy — pure decision helper for [GatewayDistractionEnforcer], the
 * distraction sweep that runs whenever the Checkmate learning gateway is used.
 *
 * Holds every rule that decides WHAT may be uninstalled and WHEN a system uninstall dialog may
 * be confirmed on the student's behalf, so those rules can be unit tested on the JVM. Kept free
 * of Android and prefs access; callers pass the clock reading.
 *
 * Uninstall safety rails (an uninstall is the one irreversible thing this feature does):
 *  - system apps are never uninstall targets (Android can't remove them anyway, and the dialog
 *    for an updated system app means "uninstall updates"); they are still blocked;
 *  - anything in [WorkModeManager.essentialPackages] or [NEVER_UNINSTALL] is skipped;
 *  - a package that was just attempted is not retried for [UNINSTALL_COOLDOWN_MS];
 *  - at most [MAX_QUEUED] packages are queued per sweep;
 *  - the dialog is only confirmed while a request we launched is fresh ([PENDING_TTL_MS]) and
 *    the dialog text names the exact app we asked about.
 */
object GatewayEnforcementPolicy {

    /** Minimum gap between two sweeps; a burst of gateway requests triggers one. */
    const val MIN_SWEEP_GAP_MS = 60_000L

    /** After an uninstall attempt (confirmed or cancelled) the same package waits this long. */
    const val UNINSTALL_COOLDOWN_MS = 10 * 60_000L

    /** How long a launched uninstall dialog may be auto-confirmed. */
    const val PENDING_TTL_MS = 60_000L

    /** Most packages queued for uninstall by a single sweep. */
    const val MAX_QUEUED = 5

    /** Shortest app label that is specific enough to match a dialog against. */
    const val MIN_LABEL_LENGTH = 3

    /**
     * Never uninstalled even if the guardian listed them as blocked: Checkmate's own guardian
     * channel (WhatsApp automation) and the dev/fleet tooling it depends on.
     */
    val NEVER_UNINSTALL = setOf(
        "com.whatsapp",
        "com.whatsapp.w4b",
        "com.termux",
        "com.termux.api",
        "com.tailscale.ipn"
    )

    /** Exact (trimmed, lower-case) button texts of the system uninstall confirmation. */
    private val CONFIRM_BUTTON_TEXTS = setOf("ok", "uninstall", "delete")

    data class InstalledApp(
        val packageName: String,
        val label: String,
        val isSystem: Boolean,
        /** Usage Access saw it in the foreground recently or with foreground time today. */
        val inUse: Boolean
    )

    /** True when enough time has passed since the last sweep. A clock moved backwards sweeps. */
    fun shouldSweep(lastSweepAtMs: Long, nowMs: Long): Boolean =
        lastSweepAtMs == 0L || nowMs < lastSweepAtMs || nowMs - lastSweepAtMs >= MIN_SWEEP_GAP_MS

    /**
     * Which of [installed] to queue for uninstall, apps Usage Access saw in use first.
     * [lastAttemptAtMs] maps package -> when its uninstall was last launched.
     */
    fun uninstallTargets(
        installed: Collection<InstalledApp>,
        protectedPackages: Set<String>,
        lastAttemptAtMs: Map<String, Long>,
        nowMs: Long
    ): List<InstalledApp> =
        installed
            .asSequence()
            .filter { !it.isSystem }
            .filter { it.packageName !in protectedPackages && it.packageName !in NEVER_UNINSTALL }
            .filter { app ->
                val last = lastAttemptAtMs[app.packageName]
                last == null || nowMs < last || nowMs - last >= UNINSTALL_COOLDOWN_MS
            }
            .sortedWith(compareByDescending<InstalledApp> { it.inUse }.thenBy { it.label.lowercase() })
            .take(MAX_QUEUED)
            .toList()

    /**
     * True if [visibleText] (all text on the window) is the uninstall confirmation for [label]:
     * it says "uninstall" and names the app as a whole word. Labels shorter than
     * [MIN_LABEL_LENGTH] never match — too generic to tell one dialog from another.
     */
    fun isUninstallDialogFor(visibleText: String, label: String): Boolean {
        val wanted = label.trim()
        if (wanted.length < MIN_LABEL_LENGTH) return false
        val text = visibleText.lowercase()
        if (!text.contains("uninstall")) return false
        val word = Regex("(?<![\\p{L}\\p{N}])" + Regex.escape(wanted.lowercase()) + "(?![\\p{L}\\p{N}])")
        return word.containsMatchIn(text)
    }

    /** True if [text] is exactly the confirm button of the system uninstall dialog (never Cancel). */
    fun isConfirmButtonText(text: String): Boolean =
        text.trim().trimEnd('.', '!', '?').lowercase() in CONFIRM_BUTTON_TEXTS
}
