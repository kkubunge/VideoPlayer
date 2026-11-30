package com.aiutil.videoplayer.update

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdaterTest {

    @Test
    fun `버전 코드가 높으면 새 업데이트로 판단한다`() {
        val remote = RemoteVersionInfo(
            versionCode = 115,
            versionName = "1.0.15",
            buildId = "abc1234",
            apkUrl = "https://example.com/VideoPlayer-debug.apk",
        )
        assertTrue(AppUpdater.isNewerVersion(114, "def5678", remote))
    }

    @Test
    fun `버전 코드가 같고 빌드 해시가 다르면 새 업데이트로 판단한다`() {
        val remote = RemoteVersionInfo(
            versionCode = 115,
            versionName = "1.0.15",
            buildId = "abc1234",
            apkUrl = "https://example.com/VideoPlayer-debug.apk",
        )
        assertTrue(AppUpdater.isNewerVersion(115, "def5678", remote))
        assertFalse(AppUpdater.isNewerVersion(115, "abc1234", remote))
        assertFalse(AppUpdater.isNewerVersion(115, "local", remote))
    }

    @Test
    fun `원격 버전 코드가 낮으면 업데이트가 아니다`() {
        val remote = RemoteVersionInfo(
            versionCode = 100,
            versionName = "1.0.0",
            buildId = "abc1234",
            apkUrl = "https://example.com/VideoPlayer-debug.apk",
        )
        assertFalse(AppUpdater.isNewerVersion(115, "def5678", remote))
    }
}
