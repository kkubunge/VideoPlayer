package com.aiutil.videoplayer.ai

import android.content.Context
import com.aiutil.videoplayer.files.VideoScanner
import com.aiutil.videoplayer.model.PlayerSettings
import com.aiutil.videoplayer.model.SubtitleCue
import com.aiutil.videoplayer.model.TranslationEngineMode
import com.aiutil.videoplayer.model.VideoItem
import com.aiutil.videoplayer.util.SubtitleParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 동영상 자막 로딩, 점진 생성 자막 실시간 리로드, 무료 온디바이스/하이브리드 AI 번역 및 SRT 내보내기를 조율한다.
 */
class AiSubtitleController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val engine: TranslationEngine = TranslationEngine(),
) {

    companion object {
        private const val AUDIO_WINDOW_MS = 18_000L
        private const val PREFETCH_WINDOWS_AHEAD = 2
        private const val EXTERNAL_BATCH_SIZE = 40
        private const val COMPANION_POLL_MS = 3_000L
    }

    private val onDeviceStt by lazy { OnDeviceSttEngine(context.applicationContext) }

    private val _cues = MutableStateFlow<List<SubtitleCue>>(emptyList())
    val cues: StateFlow<List<SubtitleCue>> = _cues.asStateFlow()

    private val _activeCue = MutableStateFlow<SubtitleCue?>(null)
    val activeCue: StateFlow<SubtitleCue?> = _activeCue.asStateFlow()

    private val _statusText = MutableStateFlow("")
    val statusText: StateFlow<String> = _statusText.asStateFlow()

    private val _loadedSubtitleName = MutableStateFlow<String?>(null)
    val loadedSubtitleName: StateFlow<String?> = _loadedSubtitleName.asStateFlow()

    private val _syncOffsetMs = MutableStateFlow(0L)
    val syncOffsetMs: StateFlow<Long> = _syncOffsetMs.asStateFlow()

    private val _liveEmbeddedText = MutableStateFlow("")
    private val _liveEmbeddedTranslated = MutableStateFlow("")
    val liveEmbeddedOriginal: StateFlow<String> = _liveEmbeddedText.asStateFlow()
    val liveEmbeddedTranslated: StateFlow<String> = _liveEmbeddedTranslated.asStateFlow()

    private var currentVideo: VideoItem? = null
    private var translateJob: Job? = null
    private var transcribeJob: Job? = null
    private var companionWatchJob: Job? = null
    private val transcribedWindowStarts = HashSet<Long>()
    private var activeTranscribeWindowStart: Long? = null
    private var hasExternalSubtitleFile = false
    private var loadedSubtitleIsPreTranslatedKo = false
    private var latestPositionMs = 0L
    private var lastLiveTranslatedSource = ""

    fun loadForVideo(video: VideoItem, settings: PlayerSettings) {
        currentVideo = video
        translateJob?.cancel()
        transcribeJob?.cancel()
        companionWatchJob?.cancel()
        transcribedWindowStarts.clear()
        activeTranscribeWindowStart = null
        hasExternalSubtitleFile = false
        loadedSubtitleIsPreTranslatedKo = false
        latestPositionMs = 0L
        _cues.value = emptyList()
        _activeCue.value = null
        _syncOffsetMs.value = 0L
        _liveEmbeddedText.value = ""
        _liveEmbeddedTranslated.value = ""
        lastLiveTranslatedSource = ""

        scope.launch(Dispatchers.IO) {
            val fallbackSubDir = context.getExternalFilesDir("subtitles")
            val companion = VideoScanner.findCompanionSubtitles(video.path, fallbackSubDir).firstOrNull()
            if (companion != null) {
                loadSubtitleFile(companion, settings)
                startWatchingCompanionFile(video, companion, settings)
            } else {
                _loadedSubtitleName.value = null
                startWatchingForNewCompanionFile(video, settings)
                if (settings.aiTranslateEnabled && settings.autoTranscribeNoSubtitle) {
                    val hasOnDevice = OnDeviceModelManager.isInstalled(context)
                    if (hasOnDevice || settings.geminiApiKey.isNotBlank()) {
                        _statusText.value = if (hasOnDevice) {
                            "자막 없음 · 무료 온디바이스 AI 자막 대기"
                        } else {
                            "자막 없음 · Gemini AI 오디오 실시간 번역 대기"
                        }
                        withContext(Dispatchers.Main) {
                            maybeTranscribeWindow(
                                video = video,
                                windowStart = 0L,
                                settings = settings,
                                interruptIfDifferent = true,
                            )
                        }
                    } else {
                        _statusText.value = "무자막 번역: 설정(⚙️)에서 무료 모델 받기 또는 Gemini 키 입력"
                    }
                } else {
                    _statusText.value = ""
                }
            }
        }
    }

    /** 다운로더/사전 번역이 점진적으로 저장 중인 `.ko.srt` 파일이 늘어나면 자동으로 리로드한다. */
    private fun startWatchingCompanionFile(video: VideoItem, file: File, settings: PlayerSettings) {
        companionWatchJob?.cancel()
        companionWatchJob = scope.launch(Dispatchers.IO) {
            var lastStamp = "${file.length()}:${file.lastModified()}"
            repeat(120) {
                delay(COMPANION_POLL_MS)
                if (!isActive || currentVideo?.id != video.id) return@launch
                if (!file.exists()) return@repeat
                val stamp = "${file.length()}:${file.lastModified()}"
                if (stamp != lastStamp) {
                    lastStamp = stamp
                    loadSubtitleFile(file, settings)
                }
            }
        }
    }

    /** 재생 시작 시점에 아직 없던 동반 `.ko.srt` 파일이 백그라운드에서 생성되면 즉시 로드한다. */
    private fun startWatchingForNewCompanionFile(video: VideoItem, settings: PlayerSettings) {
        if (video.path.isBlank()) return
        companionWatchJob?.cancel()
        companionWatchJob = scope.launch(Dispatchers.IO) {
            val fallbackSubDir = context.getExternalFilesDir("subtitles")
            repeat(60) {
                delay(COMPANION_POLL_MS)
                if (!isActive || currentVideo?.id != video.id) return@launch
                val found = VideoScanner.findCompanionSubtitles(video.path, fallbackSubDir).firstOrNull()
                if (found != null && found.length() > 16L) {
                    transcribeJob?.cancel()
                    loadSubtitleFile(found, settings)
                    startWatchingCompanionFile(video, found, settings)
                    return@launch
                }
            }
        }
    }

    suspend fun loadSubtitleFile(file: File, settings: PlayerSettings) {
        val parsed = withContext(Dispatchers.IO) {
            runCatching {
                SubtitleParser.parseAuto(file.readText(Charsets.UTF_8), file.extension)
            }.getOrDefault(emptyList())
        }
        val isPreKo = LanguageFilter.isPreTranslatedKoreanSubtitleFile(file.name)
        hasExternalSubtitleFile = parsed.isNotEmpty()
        loadedSubtitleIsPreTranslatedKo = isPreKo
        _cues.value = parsed
        _activeCue.value = if (parsed.isNotEmpty()) {
            SubtitleParser.findActiveCue(parsed, latestPositionMs, _syncOffsetMs.value)
        } else null
        _loadedSubtitleName.value = file.name
        _statusText.value = when {
            parsed.isEmpty() -> "자막 파일을 읽을 수 없습니다."
            isPreKo -> "한국어 자막 로드됨 (${parsed.size}줄)"
            else -> "자막 로드됨 (${parsed.size}줄)"
        }
        if (parsed.isNotEmpty() && settings.aiTranslateEnabled && !isPreKo) {
            pretranslateAround(latestPositionMs, settings)
        }
    }

    fun adjustSync(deltaMs: Long) {
        _syncOffsetMs.value += deltaMs
    }

    fun resetSync() {
        _syncOffsetMs.value = 0L
    }

    /** ExoPlayer 내장 자막(MKV/MP4 내부 트랙 등)이 들어올 때 호출된다. */
    fun onEmbeddedCueText(rawText: String, settings: PlayerSettings) {
        val clean = rawText.trim()
        if (clean == _liveEmbeddedText.value) return
        _liveEmbeddedText.value = clean
        if (clean.isEmpty()) {
            _liveEmbeddedTranslated.value = ""
            return
        }
        if (!settings.aiTranslateEnabled) {
            _liveEmbeddedTranslated.value = ""
            return
        }
        if (clean == lastLiveTranslatedSource) return
        lastLiveTranslatedSource = clean
        scope.launch {
            val tr = engine.translateText(
                text = clean,
                targetLangCode = settings.targetLangCode,
                mode = settings.translationEngine,
                geminiApiKey = settings.geminiApiKey,
            )
            if (_liveEmbeddedText.value == clean) {
                _liveEmbeddedTranslated.value = tr
            }
        }
    }

    fun onPlaybackPosition(positionMs: Long, isPlaying: Boolean, settings: PlayerSettings) {
        latestPositionMs = positionMs.coerceAtLeast(0L)
        val list = _cues.value
        val active = if (list.isNotEmpty()) {
            SubtitleParser.findActiveCue(list, latestPositionMs, _syncOffsetMs.value)
        } else {
            null
        }
        _activeCue.value = active

        // 외부 자막 파일(.srt/.vtt/.ass)이 있을 때는 기존 자막 줄 배치 번역만 수행
        if (hasExternalSubtitleFile) {
            if (!loadedSubtitleIsPreTranslatedKo &&
                settings.aiTranslateEnabled &&
                active != null &&
                active.translatedText.isNullOrBlank() &&
                translateJob?.isActive != true
            ) {
                pretranslateAround(latestPositionMs, settings)
            }
            return
        }

        val video = currentVideo ?: return
        if (!settings.aiTranslateEnabled ||
            !settings.autoTranscribeNoSubtitle ||
            _liveEmbeddedText.value.isNotBlank()
        ) {
            return
        }

        val hasOnDevice = OnDeviceModelManager.isInstalled(context)
        if (!hasOnDevice && settings.geminiApiKey.isBlank()) {
            _statusText.value = "무자막 번역: 설정(⚙️)에서 무료 모델 받기 또는 Gemini 키 입력"
            return
        }

        val currentWindow = (latestPositionMs / AUDIO_WINDOW_MS) * AUDIO_WINDOW_MS
        if (!transcribedWindowStarts.contains(currentWindow)) {
            maybeTranscribeWindow(
                video = video,
                windowStart = currentWindow,
                settings = settings,
                interruptIfDifferent = true,
            )
        } else if (isPlaying) {
            for (ahead in 1..PREFETCH_WINDOWS_AHEAD) {
                val nextWindow = currentWindow + AUDIO_WINDOW_MS * ahead
                if (!transcribedWindowStarts.contains(nextWindow) &&
                    (video.durationMs <= 0L || nextWindow < video.durationMs)
                ) {
                    maybeTranscribeWindow(
                        video = video,
                        windowStart = nextWindow,
                        settings = settings,
                        interruptIfDifferent = false,
                    )
                    break
                }
            }
        }
    }

    fun pretranslateAround(positionMs: Long, settings: PlayerSettings) {
        if (!settings.aiTranslateEnabled || loadedSubtitleIsPreTranslatedKo) return
        val currentList = _cues.value
        if (currentList.isEmpty()) return

        translateJob?.cancel()
        translateJob = scope.launch {
            _statusText.value = "AI 번역 중..."
            val startIdx = currentList.indexOfFirst { it.endMs >= positionMs - 2_000L }
                .coerceAtLeast(0)
            val endIdx = (startIdx + EXTERNAL_BATCH_SIZE).coerceAtMost(currentList.size)
            val targets = (startIdx until endIdx).filter { currentList[it].translatedText.isNullOrBlank() }

            if (targets.isNotEmpty()) {
                val texts = targets.map { currentList[it].originalText }
                val translated = engine.translateBatch(
                    texts = texts,
                    targetLangCode = settings.targetLangCode,
                    mode = settings.translationEngine,
                    geminiApiKey = settings.geminiApiKey,
                )
                val updated = _cues.value.toMutableList()
                targets.forEachIndexed { i, cueIndex ->
                    if (cueIndex < updated.size && i < translated.size) {
                        updated[cueIndex] = updated[cueIndex].copy(translatedText = translated[i])
                    }
                }
                _cues.value = updated
                _activeCue.value = SubtitleParser.findActiveCue(updated, positionMs, _syncOffsetMs.value)
            }
            _statusText.value = "AI 번역 활성 (${settings.targetLangCode})"
        }
    }

    private fun maybeTranscribeWindow(
        video: VideoItem,
        windowStart: Long,
        settings: PlayerSettings,
        interruptIfDifferent: Boolean,
    ) {
        val normalizedStart = (windowStart.coerceAtLeast(0L) / AUDIO_WINDOW_MS) * AUDIO_WINDOW_MS
        if (video.durationMs in 1L..normalizedStart) return
        if (transcribedWindowStarts.contains(normalizedStart)) return

        if (transcribeJob?.isActive == true) {
            if (!interruptIfDifferent || activeTranscribeWindowStart == normalizedStart) return
            transcribeJob?.cancel()
        }

        transcribedWindowStarts.add(normalizedStart)
        activeTranscribeWindowStart = normalizedStart
        transcribeJob = scope.launch {
            try {
                val rangeLabel = "${formatWindowTime(normalizedStart)}~${formatWindowTime(normalizedStart + AUDIO_WINDOW_MS)}"
                val hasOnDevice = OnDeviceModelManager.isInstalled(context)
                val newCues: List<SubtitleCue> = if (hasOnDevice) {
                    _statusText.value = "$rangeLabel 무료 AI 자막 생성 중..."
                    val samples = AudioChunkExtractor.extractFloatPcmChunk(
                        context = context,
                        uriString = video.uri,
                        filePath = video.path,
                        startMs = normalizedStart,
                        durationMs = AUDIO_WINDOW_MS,
                    )
                    if (samples == null) {
                        _statusText.value = "오디오 추출 불가"
                        return@launch
                    }
                    val speechSegs = onDeviceStt.transcribeChunk(samples, normalizedStart)
                    if (speechSegs.isEmpty()) {
                        emptyList()
                    } else {
                        val trMode = if (settings.geminiApiKey.isNotBlank() &&
                            settings.translationEngine != TranslationEngineMode.ML_KIT
                        ) {
                            TranslationEngineMode.AUTO
                        } else {
                            TranslationEngineMode.ML_KIT
                        }
                        val translated = engine.translateBatchWithHints(
                            items = speechSegs.map { it.text to it.langCode },
                            targetLangCode = settings.targetLangCode,
                            mode = trMode,
                            geminiApiKey = settings.geminiApiKey,
                        )
                        val baseIdx = _cues.value.size + 1
                        speechSegs.mapIndexed { idx, seg ->
                            SubtitleCue(
                                index = baseIdx + idx,
                                startMs = seg.startMs,
                                endMs = seg.endMs,
                                originalText = seg.text,
                                translatedText = translated.getOrNull(idx)?.ifBlank { seg.text } ?: seg.text,
                            )
                        }
                    }
                } else {
                    _statusText.value = "$rangeLabel Gemini AI 번역 중..."
                    val m4a = AudioChunkExtractor.extractM4aChunk(
                        context = context,
                        uriString = video.uri,
                        filePath = video.path,
                        startMs = normalizedStart,
                        durationMs = AUDIO_WINDOW_MS,
                    )
                    val (audioBytes, mime) = if (m4a != null) {
                        m4a to "audio/mp4"
                    } else {
                        val wav = AudioChunkExtractor.extractWavChunk(
                            context = context,
                            uriString = video.uri,
                            filePath = video.path,
                            startMs = normalizedStart,
                            durationMs = AUDIO_WINDOW_MS,
                            maxDurationMs = AUDIO_WINDOW_MS,
                            maxDecodeWallMs = 10_000L,
                        )
                        if (wav == null) {
                            _statusText.value = "오디오 추출 불가"
                            return@launch
                        }
                        wav to "audio/wav"
                    }
                    val segments = engine.transcribeAndTranslateAudio(
                        wavBytes = audioBytes,
                        targetLangCode = settings.targetLangCode,
                        geminiApiKey = settings.geminiApiKey,
                        mimeType = mime,
                        durationHintMs = AUDIO_WINDOW_MS,
                    )
                    val baseIdx = _cues.value.size + 1
                    segments.mapIndexed { idx, seg ->
                        SubtitleCue(
                            index = baseIdx + idx,
                            startMs = normalizedStart + seg.startOffsetMs,
                            endMs = normalizedStart + seg.endOffsetMs,
                            originalText = seg.originalText,
                            translatedText = seg.translatedText,
                        )
                    }
                }

                if (newCues.isNotEmpty()) {
                    val merged = (_cues.value + newCues).sortedBy { it.startMs }
                    _cues.value = merged
                    _activeCue.value = SubtitleParser.findActiveCue(merged, latestPositionMs, _syncOffsetMs.value)
                    _statusText.value = "AI 음성 자막 활성 (${merged.size}줄)"
                } else {
                    _statusText.value = "AI 음성 인식 대기 중"
                }

                // 현재 위치 기준 최대 PREFETCH_WINDOWS_AHEAD(36초 앞)까지 선행 전사
                val nextWindow = normalizedStart + AUDIO_WINDOW_MS
                if (currentVideo?.id == video.id &&
                    !hasExternalSubtitleFile &&
                    settings.aiTranslateEnabled &&
                    settings.autoTranscribeNoSubtitle &&
                    (hasOnDevice || settings.geminiApiKey.isNotBlank()) &&
                    nextWindow <= latestPositionMs + AUDIO_WINDOW_MS * PREFETCH_WINDOWS_AHEAD &&
                    !transcribedWindowStarts.contains(nextWindow) &&
                    (video.durationMs <= 0L || nextWindow < video.durationMs)
                ) {
                    activeTranscribeWindowStart = null
                    transcribeJob = null
                    maybeTranscribeWindow(
                        video = video,
                        windowStart = nextWindow,
                        settings = settings,
                        interruptIfDifferent = false,
                    )
                }
            } catch (ce: CancellationException) {
                transcribedWindowStarts.remove(normalizedStart)
                throw ce
            } finally {
                if (activeTranscribeWindowStart == normalizedStart) {
                    activeTranscribeWindowStart = null
                }
            }
        }
    }

    suspend fun exportTranslatedSrt(targetLangCode: String): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val video = currentVideo ?: error("재생 중인 동영상이 없습니다.")
            val list = _cues.value
            require(list.isNotEmpty()) { "저장할 자막 데이터가 없습니다." }
            val videoFile = File(video.path)
            val dir = videoFile.parentFile ?: context.getExternalFilesDir(null)
                ?: error("저장할 폴더를 찾을 수 없습니다.")
            val baseName = videoFile.nameWithoutExtension.ifBlank { "subtitle" }
            val outFile = File(dir, "$baseName.$targetLangCode.srt")
            outFile.writeText(SubtitleParser.toSrt(list, useTranslated = true), Charsets.UTF_8)
            outFile
        }
    }

    private fun formatWindowTime(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val min = totalSec / 60L
        val sec = totalSec % 60L
        return String.format(java.util.Locale.US, "%02d:%02d", min, sec)
    }

    fun release() {
        translateJob?.cancel()
        transcribeJob?.cancel()
        companionWatchJob?.cancel()
        engine.close()
        onDeviceStt.release()
    }
}
