package com.theveloper.pixelplay.data.telegram

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class DeezloadDownloadPathHelperTest {

    @Test
    fun `formatDisplayPath returns default label for null or blank`() {
        assertEquals(
            DeezloadDownloadPathHelper.DEFAULT_DISPLAY_LABEL,
            DeezloadDownloadPathHelper.formatDisplayPath(null)
        )
        assertEquals(
            DeezloadDownloadPathHelper.DEFAULT_DISPLAY_LABEL,
            DeezloadDownloadPathHelper.formatDisplayPath("   ")
        )
    }
}
