package com.checkmate.workmode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlanCompletionGateTest {

    // ── Target calculation ──────────────────────────────────────────────────

    @Test
    fun heavyDayCapsAt250TotalAnd80PhysChem() {
        val targets = PlanCompletionGate.computeTargets(scheduledTotal = 585, scheduledPhysChem = 318)
        assertEquals(250, targets.targetTotal)
        assertEquals(80, targets.targetPhysChem)
    }

    @Test
    fun lightDayScalesDownTo75PercentAndCapsPhysChemAtScheduled() {
        val targets = PlanCompletionGate.computeTargets(scheduledTotal = 180, scheduledPhysChem = 50)
        assertEquals(135, targets.targetTotal)
        assertEquals(50, targets.targetPhysChem)
    }

    @Test
    fun tinyDayNeverSetsPhysChemAboveTargetTotal() {
        val targets = PlanCompletionGate.computeTargets(scheduledTotal = 40, scheduledPhysChem = 40)
        assertEquals(30, targets.targetTotal)
        assertEquals(30, targets.targetPhysChem)
    }

    @Test
    fun zeroScheduledProducesZeroTargets() {
        val targets = PlanCompletionGate.computeTargets(scheduledTotal = 0, scheduledPhysChem = 0)
        assertEquals(0, targets.targetTotal)
        assertEquals(0, targets.targetPhysChem)
    }

    // ── Anti-spam attempt filter ────────────────────────────────────────────

    @Test
    fun antiSpamRejectsSkipsAndSpeedClicks() {
        assertFalse(PlanCompletionGate.isValidAttempt(SubjectGroup.BIOLOGY, null, 20))
        assertFalse(PlanCompletionGate.isValidAttempt(SubjectGroup.BIOLOGY, "", 20))
        assertFalse(PlanCompletionGate.isValidAttempt(SubjectGroup.BIOLOGY, "   ", 20))
        assertFalse(PlanCompletionGate.isValidAttempt(SubjectGroup.BIOLOGY, "A", 3))
        assertTrue(PlanCompletionGate.isValidAttempt(SubjectGroup.BIOLOGY, "A", 4))

        assertFalse(PlanCompletionGate.isValidAttempt(SubjectGroup.PHYS_CHEM, "B", 7))
        assertTrue(PlanCompletionGate.isValidAttempt(SubjectGroup.PHYS_CHEM, "B", 8))
    }

    // ── Gate evaluation ─────────────────────────────────────────────────────

    @Test
    fun failsStrictWhenNotSyncedToday() {
        val state = GateState(
            syncedDay = "20261219",
            verifiedTotal = 300,
            verifiedPhysChem = 120,
            targetTotal = 250,
            targetPhysChem = 80
        )
        val decision = PlanCompletionGate.evaluate(state, todayKey = "20261220", hasRemoteOverride = false)
        assertTrue(decision.holdingLockdown)
        assertEquals("awaiting_sync", decision.reason)
    }

    @Test
    fun bioOnly250QuestionsStillHoldsLockdownWhenPhysChemUnmet() {
        val state = GateState(
            syncedDay = "20261220",
            verifiedTotal = 250,
            verifiedPhysChem = 40,
            targetTotal = 250,
            targetPhysChem = 80
        )
        val decision = PlanCompletionGate.evaluate(state, todayKey = "20261220", hasRemoteOverride = false)
        assertTrue(decision.holdingLockdown)
        assertEquals("below_target", decision.reason)
    }

    @Test
    fun unlocksWhenBothTotalAndPhysChemFloorsMet() {
        val state = GateState(
            syncedDay = "20261220",
            verifiedTotal = 250,
            verifiedPhysChem = 80,
            targetTotal = 250,
            targetPhysChem = 80
        )
        val decision = PlanCompletionGate.evaluate(state, todayKey = "20261220", hasRemoteOverride = false)
        assertFalse(decision.holdingLockdown)
        assertEquals("target_met", decision.reason)
    }

    @Test
    fun remoteOverrideAlwaysReleasesGate() {
        val state = GateState(
            syncedDay = null,
            verifiedTotal = 0,
            verifiedPhysChem = 0,
            targetTotal = 250,
            targetPhysChem = 80
        )
        val decision = PlanCompletionGate.evaluate(state, todayKey = "20261220", hasRemoteOverride = true)
        assertFalse(decision.holdingLockdown)
        assertEquals("remote_override", decision.reason)
    }

    @Test
    fun zeroTargetDoesNotLockWhenSyncedToday() {
        val state = GateState(
            syncedDay = "20261220",
            verifiedTotal = 0,
            verifiedPhysChem = 0,
            targetTotal = 0,
            targetPhysChem = 0
        )
        val decision = PlanCompletionGate.evaluate(state, todayKey = "20261220", hasRemoteOverride = false)
        assertFalse(decision.holdingLockdown)
        assertEquals("no_qp_scheduled", decision.reason)
    }

    // ── Live return-home geofence rules ─────────────────────────────────────

    @Test
    fun awayThenReturnHomeRevokesExemptionForRestOfDay() {
        val day = "20261220"
        val start = AwayLocationState(day, false, false, false, 0L)

        // At coaching (~17 km away)
        val away = AwayGeofenceRules.onLocationSample(start, day, 1_000L, 17_000f, 35f, false)
        assertTrue(AwayGeofenceRules.isCurrentlyAway(away, day, 60_000L))

        // Arrives home (< 3 km)
        val home = AwayGeofenceRules.onLocationSample(away, day, 300_000L, 150f, 25f, false)
        assertFalse(AwayGeofenceRules.isCurrentlyAway(home, day, 301_000L))
        assertTrue(home.returnedHomeToday)

        // Walking/driving out again later does NOT reopen exemption same day
        val leftAgain = AwayGeofenceRules.onLocationSample(home, day, 600_000L, 5_000f, 20f, false)
        assertFalse(AwayGeofenceRules.isCurrentlyAway(leftAgain, day, 601_000L))
    }

    @Test
    fun leavingHomeLaterInWindowStillGrantsAwayExemption() {
        val day = "20261220"
        val start = AwayLocationState(day, false, false, false, 0L)

        // At home at 15:00
        val stillHome = AwayGeofenceRules.onLocationSample(start, day, 1_000L, 100f, 30f, false)
        assertFalse(stillHome.returnedHomeToday)
        assertFalse(AwayGeofenceRules.isCurrentlyAway(stillHome, day, 2_000L))

        // Leaves for coaching at 15:20
        val nowAway = AwayGeofenceRules.onLocationSample(stillHome, day, 20 * 60_000L, 6_000f, 40f, false)
        assertTrue(AwayGeofenceRules.isCurrentlyAway(nowAway, day, 21 * 60_000L))
    }

    @Test
    fun staleAwayFixExpiresAfter12Minutes() {
        val day = "20261220"
        val away = AwayLocationState(
            dayKey = day,
            wasAwayToday = true,
            awayActive = true,
            returnedHomeToday = false,
            lastFreshAwayFixMs = 1_000L
        )
        assertTrue(AwayGeofenceRules.isCurrentlyAway(away, day, 1_000L + 11 * 60_000L))
        assertFalse(AwayGeofenceRules.isCurrentlyAway(away, day, 1_000L + 13 * 60_000L))
    }

    @Test
    fun mockLocationDropsAwayExemptionImmediately() {
        val day = "20261220"
        val away = AwayLocationState(day, true, true, false, 1_000L)
        val mocked = AwayGeofenceRules.onLocationSample(away, day, 2_000L, 17_000f, 15f, isMock = true)
        assertFalse(AwayGeofenceRules.isCurrentlyAway(mocked, day, 2_500L))
    }

    @Test
    fun noisyAccuracyFixIsIgnoredWithoutRevokingAway() {
        val day = "20261220"
        val away = AwayLocationState(day, true, true, false, 1_000L)
        val noisy = AwayGeofenceRules.onLocationSample(away, day, 2_000L, 500f, accuracyMeters = 1_500f, isMock = false)
        assertTrue(AwayGeofenceRules.isCurrentlyAway(noisy, day, 2_500L))
        assertFalse(noisy.returnedHomeToday)
    }

    @Test
    fun midnightRolloverResetsReturnedHomeFlag() {
        val yesterdayHome = AwayLocationState("20261219", true, false, true, 1_000L)
        val todayAway = AwayGeofenceRules.onLocationSample(yesterdayHome, "20261220", 10_000L, 15_000f, 30f, false)
        assertTrue(AwayGeofenceRules.isCurrentlyAway(todayAway, "20261220", 11_000L))
        assertFalse(todayAway.returnedHomeToday)
    }
}
