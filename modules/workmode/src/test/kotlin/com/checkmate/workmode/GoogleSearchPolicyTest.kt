package com.checkmate.workmode

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GoogleSearchPolicyTest {

    @Test
    fun blocksNonRobinActivitiesInGoogleQuickSearchBox() {
        assertTrue(
            WorkModeManager.isBlockedGoogleSearchActivity(
                WorkModeManager.GOOGLE_PKG,
                "com.google.android.googlequicksearchbox.SearchActivity"
            )
        )
        assertTrue(
            WorkModeManager.isBlockedGoogleSearchActivity(
                WorkModeManager.GOOGLE_PKG,
                "com.google.android.apps.search.googleapp.activity.GoogleAppActivity"
            )
        )
    }

    @Test
    fun allowsGeminiRobinActivities() {
        assertFalse(
            WorkModeManager.isBlockedGoogleSearchActivity(
                WorkModeManager.GOOGLE_PKG,
                "com.google.android.apps.search.assistant.surfaces.voice.robin.main.MainActivity"
            )
        )
        assertFalse(
            WorkModeManager.isBlockedGoogleSearchActivity(
                WorkModeManager.GOOGLE_PKG,
                "com.google.android.apps.search.assistant.surfaces.voice.robin.launcher.RobinEntryPointActivity"
            )
        )
    }

    @Test
    fun ignoresOtherPackagesAndBlankClasses() {
        assertFalse(WorkModeManager.isBlockedGoogleSearchActivity("com.android.chrome", "org.chromium.chrome.browser.ChromeTabbedActivity"))
        assertFalse(WorkModeManager.isBlockedGoogleSearchActivity(WorkModeManager.GOOGLE_PKG, null))
        assertFalse(WorkModeManager.isBlockedGoogleSearchActivity(WorkModeManager.GOOGLE_PKG, "   "))
    }
}
