package com.checkmate.workmode

import com.checkmate.workmode.GatewayEnforcementPolicy.InstalledApp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GatewayEnforcementPolicyTest {

    private val now = 10_000_000L

    private fun app(
        pkg: String,
        label: String = pkg.substringAfterLast('.').replaceFirstChar { it.uppercase() },
        system: Boolean = false,
        inUse: Boolean = false
    ) = InstalledApp(pkg, label, system, inUse)

    private fun targets(
        installed: List<InstalledApp>,
        protectedPackages: Set<String> = emptySet(),
        lastAttempt: Map<String, Long> = emptyMap()
    ) = GatewayEnforcementPolicy.uninstallTargets(installed, protectedPackages, lastAttempt, now)
        .map { it.packageName }

    // ── sweep throttle ──────────────────────────────────────────────────────────────

    @Test
    fun firstSweepAlwaysRuns() {
        assertTrue(GatewayEnforcementPolicy.shouldSweep(0L, now))
    }

    @Test
    fun burstOfGatewayRequestsSweepsOnce() {
        val last = now - (GatewayEnforcementPolicy.MIN_SWEEP_GAP_MS - 1)
        assertFalse(GatewayEnforcementPolicy.shouldSweep(last, now))
    }

    @Test
    fun sweepRunsAgainAfterTheGap() {
        val last = now - GatewayEnforcementPolicy.MIN_SWEEP_GAP_MS
        assertTrue(GatewayEnforcementPolicy.shouldSweep(last, now))
    }

    @Test
    fun clockMovedBackwardsDoesNotWedgeTheSweep() {
        assertTrue(GatewayEnforcementPolicy.shouldSweep(now + 5_000L, now))
    }

    // ── what may be uninstalled ─────────────────────────────────────────────────────

    @Test
    fun plainDistractionAppIsATarget() {
        assertEquals(listOf("com.instagram.android"), targets(listOf(app("com.instagram.android"))))
    }

    @Test
    fun systemAppIsNeverUninstalled() {
        // Blocked by the lockdown, but not an uninstall target (YouTube on most phones).
        assertTrue(targets(listOf(app("com.google.android.youtube", system = true))).isEmpty())
    }

    @Test
    fun essentialPackagesAreNeverUninstalled() {
        val result = targets(
            listOf(app("com.openai.chatgpt"), app("com.snapchat.android")),
            protectedPackages = setOf("com.openai.chatgpt")
        )
        assertEquals(listOf("com.snapchat.android"), result)
    }

    @Test
    fun guardianChannelAndDevToolingAreNeverUninstalledEvenIfListed() {
        val result = targets(
            listOf(app("com.whatsapp"), app("com.termux"), app("com.tailscale.ipn"), app("com.reddit.frontpage"))
        )
        assertEquals(listOf("com.reddit.frontpage"), result)
    }

    @Test
    fun recentlyAttemptedPackageWaitsOutTheCooldown() {
        val justTried = mapOf("com.snapchat.android" to now - 1_000L)
        assertTrue(targets(listOf(app("com.snapchat.android")), lastAttempt = justTried).isEmpty())

        val longAgo = mapOf("com.snapchat.android" to now - GatewayEnforcementPolicy.UNINSTALL_COOLDOWN_MS)
        assertEquals(listOf("com.snapchat.android"), targets(listOf(app("com.snapchat.android")), lastAttempt = longAgo))
    }

    @Test
    fun appsSeenInUseViaUsageAccessComeFirst() {
        val result = targets(
            listOf(
                app("com.a.alpha", label = "Alpha"),
                app("com.b.bravo", label = "Bravo", inUse = true),
                app("com.c.charlie", label = "Charlie")
            )
        )
        assertEquals(listOf("com.b.bravo", "com.a.alpha", "com.c.charlie"), result)
    }

    @Test
    fun queueIsCapped() {
        val many = (1..9).map { app("com.d.app$it", label = "App number $it") }
        assertEquals(GatewayEnforcementPolicy.MAX_QUEUED, targets(many).size)
    }

    // ── confirming the system dialog ────────────────────────────────────────────────

    @Test
    fun dialogNamingTheAppMatches() {
        assertTrue(
            GatewayEnforcementPolicy.isUninstallDialogFor(
                "Do you want to uninstall this app? Instagram Cancel OK", "Instagram"
            )
        )
    }

    @Test
    fun dialogForAnotherAppDoesNotMatch() {
        assertFalse(
            GatewayEnforcementPolicy.isUninstallDialogFor(
                "Do you want to uninstall this app? Calculator Cancel OK", "Instagram"
            )
        )
    }

    @Test
    fun labelMustBeAWholeWord() {
        // "Insta" must not confirm the dialog for "Instagram".
        assertFalse(
            GatewayEnforcementPolicy.isUninstallDialogFor("Do you want to uninstall this app? Instagram", "Insta")
        )
    }

    @Test
    fun nonUninstallWindowNeverMatches() {
        assertFalse(GatewayEnforcementPolicy.isUninstallDialogFor("Instagram app info Storage", "Instagram"))
    }

    @Test
    fun tooShortLabelNeverMatches() {
        assertFalse(GatewayEnforcementPolicy.isUninstallDialogFor("Do you want to uninstall this app? X", "X"))
        assertFalse(GatewayEnforcementPolicy.isUninstallDialogFor("uninstall app", ""))
    }

    @Test
    fun labelWithRegexCharactersIsMatchedLiterally() {
        assertTrue(GatewayEnforcementPolicy.isUninstallDialogFor("uninstall this app? C++ Shell", "C++ Shell"))
    }

    @Test
    fun onlyTheConfirmButtonIsClicked() {
        assertTrue(GatewayEnforcementPolicy.isConfirmButtonText("OK"))
        assertTrue(GatewayEnforcementPolicy.isConfirmButtonText(" Uninstall "))
        assertTrue(GatewayEnforcementPolicy.isConfirmButtonText("Delete"))
        assertFalse(GatewayEnforcementPolicy.isConfirmButtonText("Cancel"))
        assertFalse(GatewayEnforcementPolicy.isConfirmButtonText("Do you want to uninstall this app?"))
        assertFalse(GatewayEnforcementPolicy.isConfirmButtonText("Keep app data"))
    }
}
