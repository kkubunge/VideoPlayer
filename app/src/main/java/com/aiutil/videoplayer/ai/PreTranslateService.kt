package com.aiutil.videoplayer.ai

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.provider.MediaStore
import android.util.Log
import androidx.core.app.NotificationCompat
import com.aiutil.videoplayer.App
import com.aiutil.videoplayer.files.VideoScanner
import com.aiutil.videoplayer.model.SubtitleCue
import com.aiutil.videoplayer.ui.MainActivity
import com.aiutil.videoplayer.util.SubtitleParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * 다운로더 등 외부 앱에서 새 영상 저장이 끝났을 때 호출되어,
 * 백그라운드에서 영상 언어를 판별하고 한국어가 아니면 전체 구간을 미리 번역해
 * 동반 `.ko.srt` 자막 파일로 저장하는 포그라운드 서비스.
 */
class PreTranslateService : Service() {

    private data class Request(
        val uriString: String,
        val displayPath: String,
        val fileName: String,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queue = Channel<Request>(Channel.UNLIMITED)
    private val engine = TranslationEngine()
    private val pendingCount = AtomicInteger(0)
    private var workerJob: Job? = null
    private var isForeground = false

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            if (!isForeground) startForegroundCompat(buildProgressNotification("사전 번역 취소 중…", 0, 0))
            workerJob?.cancel()
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }

        val uriString = intent?.getStringExtra(EXTRA_VIDEO_URI)
            ?: intent?.dataString
            ?: ""
        val displayPath = intent?.getStringExtra(EXTRA_DISPLAY_PATH).orEmpty()
        val fileName = intent?.getStringExtra(EXTRA_FILE_NAME).orEmpty()
            .ifBlank { displayPath.substringAfterLast('/') }
            .ifBlank { "동영상" }

        if (uriString.isBlank() && displayPath.isBlank()) {
            if (!isForeground) startForegroundCompat(buildProgressNotification("사전 번역 대기 중", 0, 0))
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }

        if (!isForeground) {
            startForegroundCompat(buildProgressNotification("사전 번역 준비 중 · $fileName", 0, 0))
        }

        pendingCount.incrementAndGet()
        queue.trySend(Request(uriString, displayPath, fileName))
        ensureWorkerStarted()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        workerJob?.cancel()
        queue.close()
        engine.close()
        scope.cancel()
        isForeground = false
        super.onDestroy()
    }

    private fun ensureWorkerStarted() {
        if (workerJob?.isActive == true) return
        workerJob = scope.launch {
            try {
                for (req in queue) {
                    try {
                        processRequest(req)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        Log.w(TAG, "사전 번역 실패: ${req.fileName}", t)
                        showResultNotification(
                            title = "사전 번역 실패 · ${req.fileName}",
                            text = t.message ?: "오류가 발생했습니다",
                        )
                    } finally {
                        if (pendingCount.decrementAndGet() <= 0) {
                            break
                        }
                    }
                }
            } finally {
                withContext(Dispatchers.Main) {
                    stopForegroundCompat()
                    stopSelf()
                }
            }
        }
    }

    private suspend fun processRequest(req: Request) {
        val settings = App.settings.settings.value
        val targetLang = settings.targetLangCode.ifBlank { "ko" }.lowercase()
        val apiKey = settings.geminiApiKey.trim()

        if (apiKey.isBlank()) {
            showResultNotification(
                title = "사전 번역 건너뜀 · ${req.fileName}",
                text = "꺼벙이플레이어 설정에서 Gemini API 키를 입력해 주세요.",
            )
            return
        }

        val resolvedPath = resolveFilePath(req.displayPath)
        if (resolvedPath.isNotBlank() && VideoScanner.findCompanionSubtitles(resolvedPath).isNotEmpty()) {
            Log.d(TAG, "이미 자막이 있어 사전 번역 생략: $resolvedPath")
            return
        }

        val durationMs = queryDurationMs(req.uriString, resolvedPath)
        if (durationMs <= 0L) {
            showResultNotification(
                title = "사전 번역 실패 · ${req.fileName}",
                text = "영상 길이를 읽을 수 없어 번역을 진행하지 못했습니다.",
            )
            return
        }

        val totalChunks = ((durationMs + CHUNK_DURATION_MS - 1L) / CHUNK_DURATION_MS)
            .toInt()
            .coerceAtLeast(1)

        val collectedCues = mutableListOf<SubtitleCue>()
        var languageVerified = false
        var speechChunksChecked = 0

        for (chunkIndex in 0 until totalChunks) {
            val startMs = chunkIndex * CHUNK_DURATION_MS
            val remainMs = (durationMs - startMs).coerceAtLeast(2_000L)
            val chunkLenMs = minOf(CHUNK_DURATION_MS, remainMs)

            updateProgressNotification(
                text = if (!languageVerified) {
                    "언어 확인 중 (${chunkIndex + 1}/$totalChunks) · ${req.fileName}"
                } else {
                    "한국어 자막 번역 중 (${chunkIndex + 1}/$totalChunks) · ${req.fileName}"
                },
                current = chunkIndex,
                total = totalChunks,
            )

            val wav = AudioChunkExtractor.extractWavChunk(
                context = this,
                uriString = req.uriString,
                filePath = resolvedPath,
                startMs = startMs,
                durationMs = chunkLenMs,
                maxDurationMs = CHUNK_DURATION_MS,
                maxDecodeWallMs = MAX_PRETRANSLATE_DECODE_MS,
            ) ?: continue

            val segments = engine.transcribeAndTranslateAudio(
                wavBytes = wav,
                targetLangCode = targetLang,
                geminiApiKey = apiKey,
            )
            if (segments.isEmpty()) continue

            if (!languageVerified) {
                speechChunksChecked++
                val sampleOriginal = segments.joinToString(" ") { it.originalText.trim() }.trim()
                if (sampleOriginal.length >= 6 || speechChunksChecked >= MAX_LANG_CHECK_CHUNKS) {
                    val alreadyTargetLang = isAlreadyTargetLanguage(sampleOriginal, targetLang)
                    if (alreadyTargetLang) {
                        showResultNotification(
                            title = "사전 번역 건너뜀 · ${req.fileName}",
                            text = "한국어 영상으로 확인되어 자막 번역을 생략했습니다.",
                        )
                        return
                    }
                    languageVerified = true
                }
            }

            val baseIdx = collectedCues.size + 1
            segments.forEachIndexed { idx, seg ->
                collectedCues.add(
                    SubtitleCue(
                        index = baseIdx + idx,
                        startMs = startMs + seg.startOffsetMs,
                        endMs = startMs + seg.endOffsetMs,
                        originalText = seg.originalText,
                        translatedText = seg.translatedText,
                    )
                )
            }
        }

        if (collectedCues.isEmpty()) {
            showResultNotification(
                title = "사전 번역 결과 없음 · ${req.fileName}",
                text = "인식된 대사가 없어 자막 파일을 만들지 않았습니다.",
            )
            return
        }

        val sorted = collectedCues
            .sortedBy { it.startMs }
            .mapIndexed { idx, cue -> cue.copy(index = idx + 1) }
        val srtText = SubtitleParser.toSrt(sorted, useTranslated = true)
        val savedName = saveSubtitleSrt(
            resolvedVideoPath = resolvedPath,
            displayPath = req.displayPath,
            fileName = req.fileName,
            targetLang = targetLang,
            srtContent = srtText,
        )

        showResultNotification(
            title = "사전 번역 완료 (${sorted.size}줄)",
            text = "$savedName 저장됨 · 바로 재생할 수 있습니다.",
        )
    }

    private suspend fun isAlreadyTargetLanguage(sample: String, targetLang: String): Boolean {
        if (sample.isBlank()) return false
        if (targetLang == "ko") {
            val letters = sample.filter { it.isLetter() }
            if (letters.isNotEmpty()) {
                val hangulCount = letters.count { it in '\uAC00'..'\uD7A3' }
                if (hangulCount.toFloat() / letters.length >= 0.4f) return true
            }
        }
        val detected = engine.identifyLanguageCode(sample)
        return detected.equals(targetLang, ignoreCase = true)
    }

    private fun resolveFilePath(displayPath: String): String {
        if (displayPath.isBlank()) return ""
        if (displayPath.startsWith("/")) return displayPath
        return File(Environment.getExternalStorageDirectory(), displayPath).absolutePath
    }

    private fun queryDurationMs(uriString: String, filePath: String): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            if (filePath.isNotBlank() && File(filePath).canRead()) {
                retriever.setDataSource(filePath)
            } else if (uriString.isNotBlank()) {
                retriever.setDataSource(this, Uri.parse(uriString))
            } else {
                return 0L
            }
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (t: Throwable) {
            Log.w(TAG, "영상 길이 조회 실패", t)
            0L
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun saveSubtitleSrt(
        resolvedVideoPath: String,
        displayPath: String,
        fileName: String,
        targetLang: String,
        srtContent: String,
    ): String {
        val baseName = fileName.substringBeforeLast('.', fileName).ifBlank { "subtitle" }
        val srtFileName = "$baseName.$targetLang.srt"

        // 1순위: 영상 파일과 같은 폴더에 직접 저장 (MANAGE_EXTERNAL_STORAGE 권한 보유 시)
        if (resolvedVideoPath.isNotBlank()) {
            val dir = File(resolvedVideoPath).parentFile
            if (dir != null && (dir.exists() || dir.mkdirs())) {
                val direct = File(dir, srtFileName)
                val wrote = runCatching {
                    direct.writeText(srtContent, Charsets.UTF_8)
                    true
                }.getOrDefault(false)
                if (wrote) return srtFileName
            }
        }

        // 2순위: Android 10+ MediaStore Files를 통해 같은 상대 경로에 저장
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val relDir = displayPath.substringBeforeLast('/', "${Environment.DIRECTORY_MOVIES}/꺼벙이 다운로더")
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, srtFileName)
                put(MediaStore.MediaColumns.MIME_TYPE, "application/x-subrip")
                put(MediaStore.MediaColumns.RELATIVE_PATH, relDir)
            }
            val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = contentResolver.insert(collection, values)
            if (uri != null) {
                contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(srtContent.toByteArray(Charsets.UTF_8))
                }
                return srtFileName
            }
        }

        error("자막 파일($srtFileName)을 저장할 권한이 없습니다.")
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val mgr = getSystemService(NotificationManager::class.java) ?: return
        if (mgr.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "AI 사전 자막 번역",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "다운로드 완료된 외국어 영상의 한국어 자막을 백그라운드에서 미리 생성합니다."
            setShowBadge(false)
        }
        mgr.createNotificationChannel(channel)
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        isForeground = true
    }

    private fun stopForegroundCompat() {
        if (!isForeground) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        isForeground = false
    }

    private fun updateProgressNotification(text: String, current: Int, total: Int) {
        val mgr = getSystemService(NotificationManager::class.java) ?: return
        mgr.notify(NOTIFICATION_ID, buildProgressNotification(text, current, total))
    }

    private fun buildProgressNotification(text: String, current: Int, total: Int): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val cancelIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, PreTranslateService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_edit)
            .setContentTitle("꺼벙이플레이어 AI 사전 번역")
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(total, current, total <= 0)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "취소", cancelIntent)
            .build()
    }

    private fun showResultNotification(title: String, text: String) {
        val mgr = getSystemService(NotificationManager::class.java) ?: return
        val openIntent = PendingIntent.getActivity(
            this,
            2,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .build()
        mgr.notify(RESULT_NOTIFICATION_BASE_ID + (System.currentTimeMillis() % 1000).toInt(), notification)
    }

    companion object {
        private const val TAG = "PreTranslateService"
        private const val CHANNEL_ID = "ai_pre_translate"
        private const val NOTIFICATION_ID = 4201
        private const val RESULT_NOTIFICATION_BASE_ID = 4300

        /** 구간당 45초 단위로 오디오를 쪼개 Gemini API 호출 횟수와 문맥 품질의 균형을 맞춘다. */
        private const val CHUNK_DURATION_MS = 45_000L
        private const val MAX_PRETRANSLATE_DECODE_MS = 20_000L
        private const val MAX_LANG_CHECK_CHUNKS = 2

        const val ACTION_PRE_TRANSLATE = "com.aiutil.videoplayer.action.PRE_TRANSLATE"
        const val ACTION_CANCEL = "com.aiutil.videoplayer.action.CANCEL_PRE_TRANSLATE"
        const val EXTRA_VIDEO_URI = "video_uri"
        const val EXTRA_DISPLAY_PATH = "display_path"
        const val EXTRA_FILE_NAME = "file_name"
    }
}
