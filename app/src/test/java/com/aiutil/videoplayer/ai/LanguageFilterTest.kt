package com.aiutil.videoplayer.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LanguageFilterTest {

    @Test
    fun `only ja zh en are allowed source languages`() {
        assertTrue(LanguageFilter.isAllowedSourceLanguage("ja"))
        assertTrue(LanguageFilter.isAllowedSourceLanguage("zh"))
        assertTrue(LanguageFilter.isAllowedSourceLanguage("yue"))
        assertTrue(LanguageFilter.isAllowedSourceLanguage("en"))

        assertFalse(LanguageFilter.isAllowedSourceLanguage("ko"))
        assertFalse(LanguageFilter.isAllowedSourceLanguage("de"))
        assertFalse(LanguageFilter.isAllowedSourceLanguage("fr"))
    }

    @Test
    fun `isPreTranslatedKoreanSubtitleFile detects ko subtitle files`() {
        assertTrue(LanguageFilter.isPreTranslatedKoreanSubtitleFile("movie.ko.srt"))
        assertTrue(LanguageFilter.isPreTranslatedKoreanSubtitleFile("Movie.KO.VTT"))
        assertFalse(LanguageFilter.isPreTranslatedKoreanSubtitleFile("movie.en.srt"))
        assertFalse(LanguageFilter.isPreTranslatedKoreanSubtitleFile("movie.srt"))
    }

    @Test
    fun `shouldSkipVideoEarly skips non-supported languages`() {
        assertTrue(LanguageFilter.shouldSkipVideoEarly(listOf("ko", "ko", "ko", "ko"), minSamples = 4))
        assertFalse(LanguageFilter.shouldSkipVideoEarly(listOf("ko", "en", "ko", "ko"), minSamples = 4))
        assertFalse(LanguageFilter.shouldSkipVideoEarly(List(7) { "ko" }))
        assertTrue(LanguageFilter.shouldSkipVideoEarly(List(8) { "ko" }))
    }

    @Test
    fun `toRelativeMediaStoreDir strips external root path for MediaStore RELATIVE_PATH`() {
        assertEquals(
            "Movies/꺼벙이 다운로더",
            PreTranslateService.toRelativeMediaStoreDir(
                "/storage/emulated/0/Movies/꺼벙이 다운로더/video.mp4",
                externalRootPath = "/storage/emulated/0",
            ),
        )
        assertEquals(
            "Download/Sub",
            PreTranslateService.toRelativeMediaStoreDir(
                "/sdcard/Download/Sub/clip.mp4",
                externalRootPath = "/storage/emulated/0",
            ),
        )
    }

    @Test
    fun `parseSenseVoiceLang prefers actual Japanese or English text over mistagged ko`() {
        assertEquals("ja", LanguageFilter.parseSenseVoiceLang("<|ko|>", "<|ko|>おはようございます"))
        assertEquals("en", LanguageFilter.parseSenseVoiceLang("<|ko|>", "<|ko|>Hello everyone"))
        assertEquals("ja", LanguageFilter.parseSenseVoiceLang("<|ja|>", "東京"))
    }
}
