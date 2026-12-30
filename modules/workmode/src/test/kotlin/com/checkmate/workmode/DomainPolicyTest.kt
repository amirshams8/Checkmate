package com.checkmate.workmode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DomainPolicyTest {

    private val guardian = setOf("example-game.com")

    @Test
    fun urlCheckRunsDuringLockdownOutsideEnforcement() {
        // The bug: lockdown active, not enforcing -> no URL check at all.
        assertTrue(DomainPolicy.urlCheckActive(enforcing = false, inLockdown = true))
        assertTrue(DomainPolicy.urlCheckActive(enforcing = true, inLockdown = false))
        assertFalse(DomainPolicy.urlCheckActive(enforcing = false, inLockdown = false))
    }

    @Test
    fun lockdownBlocksWatchlistWebsites() {
        val domains = DomainPolicy.blockedDomains(false, true, guardian)
        assertEquals("youtube.com", DomainPolicy.match("youtube.com", domains))
        assertEquals("instagram.com", DomainPolicy.match("www.instagram.com", domains))
        assertEquals("example-game.com", DomainPolicy.match("example-game.com", domains))
    }

    @Test
    fun enforcementAloneUsesOnlyGuardianList() {
        val domains = DomainPolicy.blockedDomains(true, false, guardian)
        assertEquals(guardian, domains)
        assertNull(DomainPolicy.match("youtube.com", domains))
    }

    @Test
    fun neitherActiveBlocksNothing() {
        assertTrue(DomainPolicy.blockedDomains(false, false, guardian).isEmpty())
    }

    @Test
    fun browserLockBlocksOnlyClaudeAi() {
        // M51: the lock alone (no enforcement, no lockdown) must block claude.ai and nothing else.
        assertTrue(DomainPolicy.urlCheckActive(enforcing = false, inLockdown = false, browserLock = true))
        val domains = DomainPolicy.blockedDomains(false, false, guardian, browserLock = true)
        assertEquals(setOf("claude.ai"), domains)
        assertEquals("claude.ai", DomainPolicy.match("claude.ai", domains))
        assertEquals("claude.ai", DomainPolicy.match("code.claude.ai", domains))
        assertNull(DomainPolicy.match("instagram.com", domains))
        assertNull(DomainPolicy.match("youtube.com", domains))
        assertNull(DomainPolicy.match("notclaude.ai", domains))
    }

    @Test
    fun socialLockBlocksYouTubeAndInstagramUntil10Am() {
        assertTrue(DomainPolicy.urlCheckActive(enforcing = false, inLockdown = false, socialLock = true))
        val domains = DomainPolicy.blockedDomains(false, false, guardian, socialLock = true)
        assertEquals(setOf("youtube.com", "youtu.be", "instagram.com"), domains)
        assertEquals("youtube.com", DomainPolicy.match("m.youtube.com", domains))
        assertEquals("youtu.be", DomainPolicy.match("youtu.be", domains))
        assertEquals("instagram.com", DomainPolicy.match("www.instagram.com", domains))
        assertNull(DomainPolicy.match("claude.ai", domains))

        val cal959 = java.util.Calendar.getInstance().apply {
            set(java.util.Calendar.HOUR_OF_DAY, 9); set(java.util.Calendar.MINUTE, 59)
        }
        val cal1000 = java.util.Calendar.getInstance().apply {
            set(java.util.Calendar.HOUR_OF_DAY, 10); set(java.util.Calendar.MINUTE, 0)
        }
        assertTrue(BrowserLock.isSocialLockActive(cal959))
        assertFalse(BrowserLock.isSocialLockActive(cal1000))
    }

    @Test
    fun matchDoesNotHitLookalikeHosts() {
        val domains = DomainPolicy.blockedDomains(false, true, emptySet())
        assertNull(DomainPolicy.match("notyoutube.com", domains))
        assertNull(DomainPolicy.match("youtube.com.evil.example", domains))
        assertEquals("x.com", DomainPolicy.match("m.x.com", domains))
        assertNull(DomainPolicy.match("netflix.com", domains))
    }
}
