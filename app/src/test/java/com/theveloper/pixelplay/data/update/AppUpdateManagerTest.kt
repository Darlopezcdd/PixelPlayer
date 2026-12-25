package com.theveloper.pixelplay.data.update

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AppUpdateManagerTest {

    @Test
    fun `isRemoteVersionNewer returns true when remote minor or patch is higher`() {
        assertTrue(AppUpdateManager.isRemoteVersionNewer("v0.7.6-beta", "0.7.5-beta"))
        assertTrue(AppUpdateManager.isRemoteVersionNewer("v0.8.0", "0.7.5-beta"))
        assertTrue(AppUpdateManager.isRemoteVersionNewer("0.7.5-darlopc.2", "0.7.5-darlopc.1"))
    }

    @Test
    fun `isRemoteVersionNewer returns false when remote matches or is older`() {
        assertFalse(AppUpdateManager.isRemoteVersionNewer("v0.7.5-beta", "0.7.5-beta"))
        assertFalse(AppUpdateManager.isRemoteVersionNewer("v0.7.4", "0.7.5-beta"))
        assertFalse(AppUpdateManager.isRemoteVersionNewer("0.5.0-beta", "0.7.5-beta"))
    }

    @Test
    fun `isRemoteVersionNewer treats stable release as newer than beta of same numeric version`() {
        assertTrue(AppUpdateManager.isRemoteVersionNewer("v0.7.5", "0.7.5-beta"))
        assertFalse(AppUpdateManager.isRemoteVersionNewer("v0.7.5-beta", "0.7.5"))
    }

    @Test
    fun `isRemoteVersionNewer handles beta progression and graduation to stable`() {
        assertTrue(AppUpdateManager.isRemoteVersionNewer("v1.4.0-beta.1-JOSELITO-CTM", "1.3.2 - JOSELITO CTM"))
        assertTrue(AppUpdateManager.isRemoteVersionNewer("v1.4.0-beta.2-JOSELITO-CTM", "1.4.0-beta.1 - JOSELITO CTM"))
        assertTrue(AppUpdateManager.isRemoteVersionNewer("v1.4.0-JOSELITO-CTM", "1.4.0-beta.2 - JOSELITO CTM"))
    }

    @Test
    fun `shouldIncludeRelease hides betas for normal users and includes them for beta program`() {
        assertFalse(AppUpdateManager.shouldIncludeRelease(isDraft = true, isPrerelease = false, tagName = "v1.4.0", includeBetas = true))
        assertFalse(AppUpdateManager.shouldIncludeRelease(isDraft = false, isPrerelease = true, tagName = "v1.4.0-beta.1", includeBetas = false))
        assertFalse(AppUpdateManager.shouldIncludeRelease(isDraft = false, isPrerelease = false, tagName = "v1.4.0-beta.1", includeBetas = false))
        assertTrue(AppUpdateManager.shouldIncludeRelease(isDraft = false, isPrerelease = false, tagName = "v1.4.0-JOSELITO-CTM", includeBetas = false))
        assertTrue(AppUpdateManager.shouldIncludeRelease(isDraft = false, isPrerelease = true, tagName = "v1.4.0-beta.1", includeBetas = true))
    }

    @Test
    fun `parseAtomReleaseEntries extracts tags cleanly as HTTP 403 fallback`() {
        val sampleAtom = """
            <feed>
              <entry>
                <title>PixelPlayer v1.6.0-beta.5-JOSELITO-CTM</title>
                <link rel="alternate" type="text/html" href="https://github.com/Darlopezcdd/PixelPlayer/releases/tag/v1.6.0-beta.5-JOSELITO-CTM"/>
              </entry>
              <entry>
                <title>PixelPlayer v1.3.3-JOSELITO-CTM</title>
                <link rel="alternate" type="text/html" href="https://github.com/Darlopezcdd/PixelPlayer/releases/tag/v1.3.3-JOSELITO-CTM"/>
              </entry>
            </feed>
        """.trimIndent()

        val entries = AppUpdateManager.parseAtomReleaseEntries(sampleAtom)
        assertEquals(2, entries.size)
        assertEquals("v1.6.0-beta.5-JOSELITO-CTM", entries[0].first)
        assertEquals("v1.3.3-JOSELITO-CTM", entries[1].first)
    }
}
