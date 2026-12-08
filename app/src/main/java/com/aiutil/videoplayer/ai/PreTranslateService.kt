package com.aiutil.videoplayer.ai

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import android.provider.MediaStore
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.aiutil.videoplayer.App
import com.aiutil.videoplayer.files.VideoScanner
import com.aiutil.videoplayer.model.SubtitleCue
import com.aiutil.videoplayer.model.TranslationEngineMode
import com.aiutil.videoplayer.util.SubtitleParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

sealed interface PreTranslateUiState {
    data object Idle : PreTranslateUiState

    data class Running(
        val fileName: String,
        val displayPath: String,
        val stage: String,
        val progress: Float,
        val cueCount: Int,
        val queuedCount: Int,
        val indeterminate: Boolean,
    ) : PreTranslateUiState

    data class Finished(
        val fileName: String,
        val message: String,
        val isError: Boolean,
        val isSkipped: Boolean,
        val completedAtMs: Long = System.currentTimeMillis(),
    ) : PreTranslateUiState
}

/**
 * 일본어·중국어·영어 영상을 무료 온디바이스 AI(Silero VAD + SenseVoice + ML Kit)로
 * 전사·번역해 동반 `.ko.srt` 자막 파일로 점진 저장한다.
 * 알림 권한 팝업이나 완료 알림 없이 앱 내부([uiState])에서만 진행 현황을 표시하며,
 * 화면 잠금 시에도 중단되지 않도록 PARTIAL_WAKE_LOCK + 무음 포그라운드 생존 유지를 적용한다.
 */
class PreTranslateService : Service() {

    private data class Request(
        val uriString: String,
        val displayPath: String,
        val fileName: String,
    )

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_KEEP_ALIVE) {
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }

        ensureKeepAliveForeground()

        when (intent?.action) {
            ACTION_KEEP_ALIVE -> {
                if (workerJob?.isActive != true) {
                    stopForegroundCompat()
                    stopSelf()
                }
            }

            ACTION_CANCEL -> {
                cancelInApp()
                stopForegroundCompat()
                stopSelf()
            }

            else -> {
                val uriString = intent?.getStringExtra(EXTRA_VIDEO_URI)
                    ?: intent?.dataString
                    ?: ""
                val displayPath = intent?.getStringExtra(EXTRA_DISPLAY_PATH).orEmpty()
                val fileName = intent?.getStringExtra(EXTRA_FILE_NAME).orEmpty()
                    .ifBlank { displayPath.substringAfterLast('/') }
                    .ifBlank { "동영상" }
                if (uriString.isNotBlank() || displayPath.isNotBlank()) {
                    enqueueInApp(applicationContext, uriString, displayPath, fileName)
                } else if (workerJob?.isActive != true) {
                    stopForegroundCompat()
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun ensureKeepAliveForeground() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(NotificationManager::class.java)
            if (mgr != null && mgr.getNotificationChannel(CHANNEL_ID) == null) {
                mgr.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "AI 자막 백그라운드 유지", NotificationManager.IMPORTANCE_MIN).apply {
                        setShowBadge(false)
                    }
                )
            }
        }
        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_edit)
            .setContentTitle("AI 자막 처리 중")
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .build()
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIFICATION_ID, notif)
            }
        }
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        } else {
            @Suppress("DEPRECATION")
            runCatching { stopForeground(true) }
        }
    }

    companion object {
        private const val TAG = "PreTranslateService"
        private const val CHANNEL_ID = "ai_pre_translate_silent"
        private const val NOTIFICATION_ID = 4201

        const val ACTION_PRE_TRANSLATE = "com.aiutil.videoplayer.action.PRE_TRANSLATE"
        const val ACTION_CANCEL = "com.aiutil.videoplayer.action.CANCEL_PRE_TRANSLATE"
        const val ACTION_KEEP_ALIVE = "com.aiutil.videoplayer.action.KEEP_ALIVE_PRE_TRANSLATE"
        const val ACTION_STOP_KEEP_ALIVE = "com.aiutil.videoplayer.action.STOP_KEEP_ALIVE_PRE_TRANSLATE"
        const val EXTRA_VIDEO_URI = "video_uri"
        const val EXTRA_DISPLAY_PATH = "display_path"
        const val EXTRA_FILE_NAME = "file_name"

        private val _uiState = MutableStateFlow<PreTranslateUiState>(PreTranslateUiState.Idle)
        val uiState: StateFlow<PreTranslateUiState> = _uiState.asStateFlow()

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val queueLock = Any()
        private var queue = Channel<Request>(Channel.UNLIMITED)
        private val pendingCount = AtomicInteger(0)
        private var workerJob: Job? = null
        private val engine by lazy { TranslationEngine() }
        private var sttEngine: OnDeviceSttEngine? = null
        private var wakeLock: PowerManager.WakeLock? = null

        fun enqueueInApp(
            context: Context,
            uriString: String,
            displayPath: String,
            fileName: String,
        ) {
            if (uriString.isBlank() && displayPath.isBlank()) return
            val appCtx = context.applicationContext
            val cleanName = fileName.ifBlank { displayPath.substringAfterLast('/') }.ifBlank { "동영상" }

            synchronized(queueLock) {
                val totalPending = pendingCount.incrementAndGet()
                val cur = _uiState.value
                if (cur !is PreTranslateUiState.Running) {
                    _uiState.value = PreTranslateUiState.Running(
                        fileName = cleanName,
                        displayPath = displayPath,
                        stage = "사전 번역 준비 중…",
                        progress = 0f,
                        cueCount = 0,
                        queuedCount = (totalPending - 1).coerceAtLeast(0),
                        indeterminate = true,
                    )
                } else {
                    _uiState.value = cur.copy(queuedCount = (totalPending - 1).coerceAtLeast(0))
                }
                queue.trySend(Request(uriString, displayPath, cleanName))
                ensureWorkerStartedLocked(appCtx)
            }

            // 화면 잠금 시 OS가 프로세스를 동결하지 않도록 최소 무음 포그라운드 서비스로 생존 유지
            runCatching {
                ContextCompat.startForegroundService(
                    appCtx,
                    Intent(appCtx, PreTranslateService::class.java).setAction(ACTION_KEEP_ALIVE),
                )
            }
        }

        fun cancelInApp() {
            val runningName = (_uiState.value as? PreTranslateUiState.Running)?.fileName ?: "동영상"
            synchronized(queueLock) {
                workerJob?.cancel()
                workerJob = null
                queue.close()
                queue = Channel(Channel.UNLIMITED)
                pendingCount.set(0)
                releaseWakeLockLocked()
            }
            if (_uiState.value is PreTranslateUiState.Running) {
                _uiState.value = PreTranslateUiState.Finished(
                    fileName = runningName,
                    message = "사용자가 AI 자막 생성을 취소했습니다.",
                    isError = false,
                    isSkipped = true,
                )
            }
        }

        fun clearFinishedStatus() {
            if (_uiState.value is PreTranslateUiState.Finished) {
                _uiState.value = PreTranslateUiState.Idle
            }
        }

        private fun acquireWakeLockLocked(appCtx: Context) {
            if (wakeLock?.isHeld == true) return
            val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VideoPlayer:AiSubtitle").apply {
                setReferenceCounted(false)
                runCatching { acquire(2 * 60 * 60 * 1000L) }
            }
        }

        private fun releaseWakeLockLocked() {
            runCatching {
                if (wakeLock?.isHeld == true) wakeLock?.release()
            }
            wakeLock = null
        }

        private fun ensureWorkerStartedLocked(appCtx: Context) {
            if (workerJob?.isActive == true) return
            acquireWakeLockLocked(appCtx)
            val activeQueue = queue
            workerJob = scope.launch {
                try {
                    for (req in activeQueue) {
                        try {
                            processRequest(appCtx, req)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            Log.w(TAG, "사전 번역 실패: ${req.fileName}", t)
                            _uiState.value = PreTranslateUiState.Finished(
                                fileName = req.fileName,
                                message = t.message ?: "오류가 발생했습니다",
                                isError = true,
                                isSkipped = false,
                            )
                        } finally {
                            if (pendingCount.decrementAndGet() <= 0) {
                                pendingCount.set(0)
                                break
                            }
                        }
                    }
                } finally {
                    synchronized(queueLock) {
                        releaseWakeLockLocked()
                    }
                    runCatching {
                        appCtx.startService(
                            Intent(appCtx, PreTranslateService::class.java).setAction(ACTION_STOP_KEEP_ALIVE)
                        )
                    }
                }
            }
        }

        private fun publishRunning(
            req: Request,
            stage: String,
            progress: Float,
            cueCount: Int,
            indeterminate: Boolean,
        ) {
            val queued = (pendingCount.get() - 1).coerceAtLeast(0)
            _uiState.value = PreTranslateUiState.Running(
                fileName = req.fileName,
                displayPath = req.displayPath,
                stage = stage,
                progress = progress.coerceIn(0f, 1f),
                cueCount = cueCount,
                queuedCount = queued,
                indeterminate = indeterminate,
            )
        }

        private suspend fun processRequest(appCtx: Context, req: Request) {
            val settings = App.settings.settings.value
            val targetLang = settings.targetLangCode.ifBlank { "ko" }.lowercase()
            val apiKey = settings.geminiApiKey.trim()

            val resolvedPath = resolveFilePath(req.displayPath)
            val fallbackDir = appCtx.getExternalFilesDir("subtitles")
            val existingSubs = if (resolvedPath.isNotBlank()) {
                VideoScanner.findCompanionSubtitles(resolvedPath, fallbackDir)
            } else emptyList()
            if (existingSubs.any { LanguageFilter.isPreTranslatedKoreanSubtitleFile(it.name) }) {
                _uiState.value = PreTranslateUiState.Finished(
                    fileName = req.fileName,
                    message = "이미 한국어 자막(.ko.srt)이 있어 생략했습니다.",
                    isError = false,
                    isSkipped = true,
                )
                return
            }

            // 기존 외국어 자막 파일이 있으면 오디오 전사 없이 텍스트만 1~3초 만에 번역
            val foreignSub = existingSubs.firstOrNull()
            if (foreignSub != null) {
                val parsed = runCatching {
                    SubtitleParser.parseAuto(foreignSub.readText(Charsets.UTF_8), foreignSub.extension)
                }.getOrDefault(emptyList())
                if (parsed.isNotEmpty()) {
                    publishRunning(req, "외국어 자막 언어 확인 중…", 0.15f, 0, indeterminate = true)
                    val sample = parsed.take(5).joinToString(" ") { it.originalText }
                    val lang = engine.identifyLanguageCode(sample)
                    if (!LanguageFilter.isAllowedSourceLanguage(lang)) {
                        _uiState.value = PreTranslateUiState.Finished(
                            fileName = req.fileName,
                            message = "번역 대상 언어(일·중·영)가 아니어서 생략했습니다.",
                            isError = false,
                            isSkipped = true,
                        )
                        return
                    }
                    publishRunning(req, "자막 파일 번역 중 (${parsed.size}줄)…", 0.5f, 0, indeterminate = false)
                    val translated = runCatching {
                        engine.translateBatchWithHints(
                            items = parsed.map { it.originalText to lang },
                            targetLangCode = targetLang,
                            mode = if (apiKey.isNotBlank()) settings.translationEngine else TranslationEngineMode.ML_KIT,
                            geminiApiKey = apiKey,
                        )
                    }.getOrElse { e ->
                        throw IllegalStateException("[번역] ${e.message ?: "자막 번역 실패"}", e)
                    }
                    val merged = parsed.mapIndexed { idx, cue ->
                        cue.copy(translatedText = translated.getOrNull(idx)?.ifBlank { cue.originalText } ?: cue.originalText)
                    }
                    val srtText = SubtitleParser.toSrt(merged, useTranslated = true)
                    val saved = runCatching {
                        saveOrUpdateSubtitleSrt(
                            appCtx = appCtx,
                            resolvedVideoPath = resolvedPath,
                            displayPath = req.displayPath,
                            fileName = req.fileName,
                            targetLang = targetLang,
                            srtContent = srtText,
                            existingMediaStoreUri = null,
                        )
                    }.getOrElse { e ->
                        throw IllegalStateException("[자막 저장] ${e.message ?: "파일 저장 실패"}", e)
                    }
                    _uiState.value = PreTranslateUiState.Finished(
                        fileName = req.fileName,
                        message = "${saved.first} 저장 완료 (${merged.size}줄)",
                        isError = false,
                        isSkipped = false,
                    )
                    return
                }
            }

            publishRunning(req, "무료 AI 모델 확인 중…", 0f, 0, indeterminate = true)
            val modelWatchJob = scope.launch {
                OnDeviceModelManager.state.collectLatest { ms ->
                    if (ms is OnDeviceModelManager.ModelState.Downloading) {
                        val pct = (ms.progress * 100).toInt().coerceIn(0, 100)
                        publishRunning(
                            req = req,
                            stage = "${ms.phase} ($pct%)",
                            progress = ms.progress,
                            cueCount = 0,
                            indeterminate = ms.progress <= 0f,
                        )
                    }
                }
            }
            try {
                OnDeviceModelManager.ensureModelsReady(appCtx)
            } catch (t: Throwable) {
                throw IllegalStateException("[모델 준비] ${t.message ?: "모델 다운로드 실패"}", t)
            } finally {
                modelWatchJob.cancel()
            }

            val stt = sttEngine ?: OnDeviceSttEngine(appCtx).also { sttEngine = it }
            val collectedCues = ArrayList<SubtitleCue>()
            var existingMediaStoreUri: Uri? = null
            var lastSaveTimeMs = System.currentTimeMillis()
            var lastSavedCount = 0

            val translateMode = if (apiKey.isNotBlank() && settings.translationEngine != TranslationEngineMode.ML_KIT) {
                TranslationEngineMode.AUTO
            } else {
                TranslationEngineMode.ML_KIT
            }

            publishRunning(req, "음성 구간 분석 및 자막 생성 중 (0%)", 0.01f, 0, indeterminate = false)

            val summary = try {
                stt.transcribeFullVideoStream(
                    uriString = req.uriString,
                    filePath = resolvedPath,
                    onProgress = { frac ->
                        val pct = (frac * 100).toInt().coerceIn(0, 99)
                        publishRunning(
                            req = req,
                            stage = "음성 인식·번역 중 ($pct% · ${collectedCues.size}줄)",
                            progress = frac.coerceIn(0.01f, 0.99f),
                            cueCount = collectedCues.size,
                            indeterminate = false,
                        )
                    },
                    onBatchReady = { batch ->
                        val translated = runCatching {
                            engine.translateBatchWithHints(
                                items = batch.map { it.text to it.langCode },
                                targetLangCode = targetLang,
                                mode = translateMode,
                                geminiApiKey = apiKey,
                            )
                        }.getOrElse { e ->
                            throw IllegalStateException("[번역] ${e.message ?: "번역 실패"}", e)
                        }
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
                            runCatching {
                                val saved = saveOrUpdateSubtitleSrt(
                                    appCtx = appCtx,
                                    resolvedVideoPath = resolvedPath,
                                    displayPath = req.displayPath,
                                    fileName = req.fileName,
                                    targetLang = targetLang,
                                    srtContent = srt,
                                    existingMediaStoreUri = existingMediaStoreUri,
                                )
                                existingMediaStoreUri = saved.second
                            }
                        }
                    },
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (t is IllegalStateException && t.message?.startsWith("[") == true) throw t
                throw IllegalStateException("[음성 인식/디코딩] ${t.message ?: "오디오 처리 실패"}", t)
            }

            if (summary.skippedReason != null) {
                _uiState.value = PreTranslateUiState.Finished(
                    fileName = req.fileName,
                    message = summary.skippedReason,
                    isError = false,
                    isSkipped = true,
                )
                return
            }

            if (collectedCues.isEmpty()) {
                _uiState.value = PreTranslateUiState.Finished(
                    fileName = req.fileName,
                    message = "인식된 일·중·영 대사가 없어 자막 파일을 만들지 않았습니다.",
                    isError = false,
                    isSkipped = true,
                )
                return
            }

            val sorted = collectedCues
                .sortedBy { it.startMs }
                .mapIndexed { idx, cue -> cue.copy(index = idx + 1) }
            val srtText = SubtitleParser.toSrt(sorted, useTranslated = true)
            val saved = runCatching {
                saveOrUpdateSubtitleSrt(
                    appCtx = appCtx,
                    resolvedVideoPath = resolvedPath,
                    displayPath = req.displayPath,
                    fileName = req.fileName,
                    targetLang = targetLang,
                    srtContent = srtText,
                    existingMediaStoreUri = existingMediaStoreUri,
                )
            }.getOrElse { e ->
                throw IllegalStateException("[자막 저장] ${e.message ?: "파일 저장 실패"}", e)
            }

            _uiState.value = PreTranslateUiState.Finished(
                fileName = req.fileName,
                message = "${saved.first} 저장 완료 (${sorted.size}줄)",
                isError = false,
                isSkipped = false,
            )
        }

        private fun resolveFilePath(displayPath: String): String {
            if (displayPath.isBlank()) return ""
            if (displayPath.startsWith("/")) return displayPath
            return File(Environment.getExternalStorageDirectory(), displayPath).absolutePath
        }

        internal fun toRelativeMediaStoreDir(
            displayPath: String,
            externalRootPath: String = Environment.getExternalStorageDirectory().absolutePath,
        ): String {
            val fallback = "${Environment.DIRECTORY_MOVIES}/꺼벙이 다운로더"
            if (displayPath.isBlank()) return fallback
            val normPath = displayPath.replace('\\', '/')
            val normRoot = externalRootPath.replace('\\', '/').trimEnd('/')
            var rel = when {
                normRoot.isNotEmpty() && normPath.startsWith("$normRoot/") ->
                    normPath.removePrefix("$normRoot/")
                normPath.startsWith("/storage/emulated/0/") ->
                    normPath.removePrefix("/storage/emulated/0/")
                normPath.startsWith("/sdcard/") ->
                    normPath.removePrefix("/sdcard/")
                normPath.startsWith("/") ->
                    return fallback
                else -> normPath
            }
            rel = rel.substringBeforeLast('/', "").trim('/')
            if (rel.isEmpty()) return fallback
            return rel
        }

        private fun saveOrUpdateSubtitleSrt(
            appCtx: Context,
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
                val resolver = appCtx.contentResolver
                if (existingMediaStoreUri != null) {
                    val updated = runCatching {
                        resolver.openOutputStream(existingMediaStoreUri, "wt")?.use { out ->
                            out.write(bytes)
                            out.flush()
                        } != null
                    }.getOrDefault(false)
                    if (updated) return srtFileName to existingMediaStoreUri
                }

                val relDir = toRelativeMediaStoreDir(displayPath)
                val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                for (mime in listOf("application/x-subrip", "text/plain")) {
                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, srtFileName)
                        put(MediaStore.MediaColumns.MIME_TYPE, mime)
                        put(MediaStore.MediaColumns.RELATIVE_PATH, relDir)
                    }
                    val uri = runCatching { resolver.insert(collection, values) }.getOrNull()
                    if (uri != null) {
                        val wrote = runCatching {
                            resolver.openOutputStream(uri)?.use { out ->
                                out.write(bytes)
                                out.flush()
                            } != null
                        }.getOrDefault(false)
                        if (wrote) return srtFileName to uri
                        runCatching { resolver.delete(uri, null, null) }
                    }
                }
            }

            // 3순위: 앱 전용 외부 저장소 폴백 (번역 결과 유실 방지)
            val fallbackDir = appCtx.getExternalFilesDir("subtitles")
            if (fallbackDir != null && (fallbackDir.exists() || fallbackDir.mkdirs())) {
                val fallbackFile = File(fallbackDir, srtFileName)
                val wrote = runCatching {
                    fallbackFile.writeText(srtContent, Charsets.UTF_8)
                    true
                }.getOrDefault(false)
                if (wrote) return srtFileName to existingMediaStoreUri
            }

            error("자막 파일($srtFileName)을 저장할 권한이 없습니다.")
        }
    }
}
