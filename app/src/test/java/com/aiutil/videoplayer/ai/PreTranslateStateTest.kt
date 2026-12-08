package com.aiutil.videoplayer.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PreTranslateStateTest {

    @Test
    fun `PreTranslateUiState models Running and Finished states accurately`() {
        val running = PreTranslateUiState.Running(
            fileName = "episode01.mp4",
            displayPath = "/Movies/episode01.mp4",
            stage = "음성 인식·번역 중 (42% · 35줄)",
            progress = 0.42f,
            cueCount = 35,
            queuedCount = 2,
            indeterminate = false,
        )
        assertEquals("episode01.mp4", running.fileName)
        assertEquals(0.42f, running.progress, 0.001f)
        assertEquals(35, running.cueCount)
        assertEquals(2, running.queuedCount)
        assertFalse(running.indeterminate)

        val finished = PreTranslateUiState.Finished(
            fileName = "episode01.mp4",
            message = "episode01.ko.srt 저장 완료 (120줄)",
            isError = false,
            isSkipped = false,
        )
        assertFalse(finished.isError)
        assertFalse(finished.isSkipped)
        assertTrue(finished.message.contains("120줄"))

        PreTranslateService.clearFinishedStatus()
        assertTrue(PreTranslateService.uiState.value is PreTranslateUiState.Idle)
    }
}
