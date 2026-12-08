package com.aiutil.videoplayer.ai

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ServiceInfo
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
import com.aiutil.videoplayer.model.TranslationEngineMode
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
 * 백그라운드에서 영상 언어를 판별하고 일본어·중국어·영어 영상이면
 * 무료 온디바이스 AI(Silero VAD + SenseVoice + ML Kit, 선택적 Gemini 문맥 보강)로
 * 전체 구간을 미리 번역해 동반 `.ko.srt` 자막 파일로 점진 저장하는 포그라운드 서비스.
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
    private val onDeviceStt by lazy { OnDeviceSttEngine(applicationContext) }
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
        onDeviceStt.release()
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

        val resolvedPath = resolveFilePath(req.displayPath)
        val existingSubs = if (resolvedPath.isNotBlank()) VideoScanner.findCompanionSubtitles(resolvedPath) else emptyList()
        if (existingSubs.any { LanguageFilter.isPreTranslatedKoreanSubtitleFile(it.name) }) {
            Log.d(TAG, "이미 한국어 자막이 있어 사전 번역 생략: $resolvedPath")
            return
        }

        // 기존 외국어 자막 파일이 있으면 오디오 전사 없이 텍스트만 1~3초 만에 번역
        val foreignSub = existingSubs.firstOrNull()
        if (foreignSub != null) {
            val parsed = runCatching {
                SubtitleParser.parseAuto(foreignSub.readText(Charsets.UTF_8), foreignSub.extension)
            }.getOrDefault(emptyList())
            if (parsed.isNotEmpty()) {
                val sample = parsed.take(5).joinToString(" ") { it.originalText }
                val lang = engine.identifyLanguageCode(sample)
                if (!LanguageFilter.isAllowedSourceLanguage(lang)) {
                    showResultNotification(
                        title = "사전 번역 건너뜀 · ${req.fileName}",
                        text = "번역 대상 언어(일·중·영)가 아니어서 생략했습니다.",
                    )
                    return
                }
                updateProgressNotification("자막 파일 번역 중 · ${req.fileName}", 50, 100)
                val translated = engine.translateBatch(
                    texts = parsed.map { it.originalText },
                    targetLangCode = targetLang,
                    mode = if (apiKey.isNotBlank()) settings.translationEngine else TranslationEngineMode.ML_KIT,
                    geminiApiKey = apiKey,
                )
                val merged = parsed.mapIndexed { idx, cue ->
                    cue.copy(translatedText = translated.getOrNull(idx)?.ifBlank { cue.originalText } ?: cue.originalText)
                }
                val srtText = SubtitleParser.toSrt(merged, useTranslated = true)
                val saved = saveOrUpdateSubtitleSrt(
                    resolvedVideoPath = resolvedPath,
                    displayPath = req.displayPath,
                    fileName = req.fileName,
                    targetLang = targetLang,
                    srtContent = srtText,
                    existingMediaStoreUri = null,
                )
                showResultNotification(
                    title = "사전 번역 완료 (${merged.size}줄)",
                    text = "${saved.first} 저장됨 · 바로 재생할 수 있습니다.",
                )
                return
            }
        }

        updateProgressNotification("무료 AI 모델 확인 중 · ${req.fileName}", 0, 100)
        OnDeviceModelManager.ensureModelsReady(applicationContext)

        val collectedCues = ArrayList<SubtitleCue>()
        var existingMediaStoreUri: Uri? = null
        var lastSaveTimeMs = System.currentTimeMillis()
        var lastSavedCount = 0

        val translateMode = if (apiKey.isNotBlank() && settings.translationEngine != TranslationEngineMode.ML_KIT) {
            TranslationEngineMode.AUTO
        } else {
            TranslationEngineMode.ML_KIT
        }

        val summary = onDeviceStt.transcribeFullVideoStream(
            uriString = req.uriString,
            filePath = resolvedPath,
            onProgress = { frac ->
                val pct = (frac * 100).toInt().coerceIn(0, 99)
                updateProgressNotification(
                    text = "무료 AI 자막 생성 중 ($pct% · ${collectedCues.size}줄) · ${req.fileName}",
                    current = pct,
                    total = 100,
                )
            },
            onBatchReady = { batch ->
                val translated = engine.translateBatch(
                    texts = batch.map { it.text },
                    targetLangCode = targetLang,
                    mode = translateMode,
                    geminiApiKey = apiKey,
                )
                batch.forEachIndexed { idx, seg ->
                    val tr = translated.getOrNull(idx)?.ifBlank { seg.text } ?: seg.text
                    collectedCues.add(
                        SubtitleCue(
                            index = collectedCues.size + 1,
                            startMs = seg.startMs,
                            endMs = seg.endMs,
                            originalText = seg.text,
                            translatedText = tr,
                        )
                    )
                }
                val now = System.currentTimeMillis()
                if (collectedCues.size - lastSavedCount >= 10 || now - lastSaveTimeMs >= 20_000L) {
                    lastSavedCount = collectedCues.size
                    lastSaveTimeMs = now
                    val srt = SubtitleParser.toSrt(collectedCues, useTranslated = true)
                    val saved = saveOrUpdateSubtitleSrt(
                        resolvedVideoPath = resolvedPath,
                        displayPath = req.displayPath,
                        fileName = req.fileName,
                        targetLang = targetLang,
                        srtContent = srt,
                        existingMediaStoreUri = existingMediaStoreUri,
                    )
                    existingMediaStoreUri = saved.second
                }
            },
        )

        if (summary.skippedReason != null) {
            showResultNotification(
                title = "사전 번역 건너뜀 · ${req.fileName}",
                text = summary.skippedReason,
            )
            return
        }

        if (collectedCues.isEmpty()) {
            showResultNotification(
                title = "사전 번역 결과 없음 · ${req.fileName}",
                text = "인식된 일·중·영 대사가 없어 자막 파일을 만들지 않았습니다.",
            )
            return
        }

        val sorted = collectedCues
            .sortedBy { it.startMs }
            .mapIndexed { idx, cue -> cue.copy(index = idx + 1) }
        val srtText = SubtitleParser.toSrt(sorted, useTranslated = true)
        val saved = saveOrUpdateSubtitleSrt(
            resolvedVideoPath = resolvedPath,
            displayPath = req.displayPath,
            fileName = req.fileName,
            targetLang = targetLang,
            srtContent = srtText,
            existingMediaStoreUri = existingMediaStoreUri,
        )

        showResultNotification(
            title = "사전 번역 완료 (${sorted.size}줄)",
            text = "${saved.first} 저장됨 · 바로 재생할 수 있습니다.",
        )
    }

    private fun resolveFilePath(displayPath: String): String {
        if (displayPath.isBlank()) return ""
        if (displayPath.startsWith("/")) return displayPath
        return File(Environment.getExternalStorageDirectory(), displayPath).absolutePath
    }

    private fun saveOrUpdateSubtitleSrt(
        resolvedVideoPath: String,
        displayPath: String,
        fileName: String,
        targetLang: String,
        srtContent: String,
        existingMediaStoreUri: Uri?,
    ): Pair<String, Uri?> {
        val baseName = fileName.substringBeforeLast('.', fileName).ifBlank { "subtitle" }
        val srtFileName = "$baseName.$targetLang.srt"

        // 1순위: 영상 파일과 같은 폴더에 직접 덮어쓰기 (MANAGE_EXTERNAL_STORAGE 권한 보유 시)
        if (resolvedVideoPath.isNotBlank()) {
            val dir = File(resolvedVideoPath).parentFile
            if (dir != null && (dir.exists() || dir.mkdirs())) {
                val direct = File(dir, srtFileName)
                val wrote = runCatching {
                    direct.writeText(srtContent, Charsets.UTF_8)
                    true
                }.getOrDefault(false)
                if (wrote) return srtFileName to existingMediaStoreUri
            }
        }

        // 2순위: Android 10+ MediaStore Files 동일 Uri 덮어쓰기 또는 생성
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val bytes = srtContent.toByteArray(Charsets.UTF_8)
            if (existingMediaStoreUri != null) {
                val updated = runCatching {
                    contentResolver.openOutputStream(existingMediaStoreUri, "wt")?.use { out ->
                        out.write(bytes)
                        out.flush()
                    } != null
                }.getOrDefault(false)
                if (updated) return srtFileName to existingMediaStoreUri
            }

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
                    out.write(bytes)
                    out.flush()
                }
                return srtFileName to uri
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
            description = "일본어·중국어·영어 영상의 한국어 자막을 백그라운드에서 무료로 생성합니다."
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
            .setContentTitle("꺼벙이플레이어 무료 AI 사전 번역")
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

        const val ACTION_PRE_TRANSLATE = "com.aiutil.videoplayer.action.PRE_TRANSLATE"
        const val ACTION_CANCEL = "com.aiutil.videoplayer.action.CANCEL_PRE_TRANSLATE"
        const val EXTRA_VIDEO_URI = "video_uri"
        const val EXTRA_DISPLAY_PATH = "display_path"
        const val EXTRA_FILE_NAME = "file_name"
    }
}
