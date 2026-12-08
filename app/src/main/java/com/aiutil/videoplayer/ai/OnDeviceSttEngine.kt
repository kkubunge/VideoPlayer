package com.aiutil.videoplayer.ai

import android.content.Context
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Silero VAD + SenseVoice int8 기반 온디바이스 음성 인식 엔진.
 * 일본어(ja)·중국어(zh)·영어(en) 발화만 추출한다.
 */
class OnDeviceSttEngine(private val context: Context) {

    data class SpeechSegmentResult(
        val startMs: Long,
        val endMs: Long,
        val text: String,
        val langCode: String,
    )

    data class StreamSummary(
        val segments: List<SpeechSegmentResult>,
        val skippedReason: String? = null,
    )

    private val initMutex = Mutex()
    private var recognizer: OfflineRecognizer? = null
    private var vadPathCache: String? = null

    private suspend fun ensureRecognizer(): Pair<OfflineRecognizer, String> = initMutex.withLock {
        val paths = OnDeviceModelManager.ensureModelsReady(context)
        val existing = recognizer
        if (existing != null && vadPathCache == paths.vadPath) {
            return@withLock existing to paths.vadPath
        }
        val threads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)
        val config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(
                sampleRate = AudioChunkExtractor.TARGET_SAMPLE_RATE,
                featureDim = 80,
            ),
            modelConfig = OfflineModelConfig(
                senseVoice = OfflineSenseVoiceModelConfig(
                    model = paths.senseVoiceModelPath,
                    language = "auto",
                    useInverseTextNormalization = true,
                ),
                tokens = paths.tokensPath,
                numThreads = threads,
                debug = false,
                provider = "cpu",
            ),
            decodingMethod = "greedy_search",
        )
        val created = OfflineRecognizer(assetManager = null, config = config)
        recognizer = created
        vadPathCache = paths.vadPath
        created to paths.vadPath
    }

    /** 단일 구간(실시간 플레이어 청크 등)의 16kHz 모노 Float PCM을 VAD+SenseVoice로 전사한다. */
    suspend fun transcribeChunk(
        floatSamples: FloatArray,
        chunkStartMs: Long,
    ): List<SpeechSegmentResult> = withContext(Dispatchers.IO) {
        if (floatSamples.size < 1600) return@withContext emptyList()
        val (rec, vadPath) = ensureRecognizer()
        val vad = createVad(vadPath)
        val results = ArrayList<SpeechSegmentResult>()
        try {
            feedSamplesToVad(vad, floatSamples)
            vad.flush()
            while (!vad.empty()) {
                val seg = vad.front()
                vad.pop()
                if (seg.samples.size < 1600) continue
                val decoded = decodeSingleSegment(rec, seg.samples) ?: continue
                if (!LanguageFilter.isAllowedSourceLanguage(decoded.second)) continue
                val startOffsetMs = (seg.start * 1000L) / AudioChunkExtractor.TARGET_SAMPLE_RATE
                val durMs = (seg.samples.size * 1000L) / AudioChunkExtractor.TARGET_SAMPLE_RATE
                results.add(
                    SpeechSegmentResult(
                        startMs = chunkStartMs + startOffsetMs,
                        endMs = chunkStartMs + startOffsetMs + durMs.coerceAtLeast(450L),
                        text = decoded.first,
                        langCode = decoded.second,
                    )
                )
            }
        } finally {
            runCatching { vad.release() }
        }
        results
    }

    /** 전체 영상 오디오를 1회 스트리밍 디코딩하며 배치 콜백으로 결과를 전달한다. */
    suspend fun transcribeFullVideoStream(
        uriString: String,
        filePath: String,
        onProgress: (Float) -> Unit = {},
        onBatchReady: suspend (List<SpeechSegmentResult>) -> Unit,
    ): StreamSummary = withContext(Dispatchers.IO) {
        val (rec, vadPath) = ensureRecognizer()
        val vad = createVad(vadPath)

        val pendingBatch = ArrayList<SpeechSegmentResult>()
        val allSegments = ArrayList<SpeechSegmentResult>()
        val langSamples = ArrayList<String>()
        var languageConfirmed = false
        var skippedEarly = false

        fun drainVad() {
            while (!vad.empty()) {
                val seg = vad.front()
                vad.pop()
                if (seg.samples.size < 1600) continue
                val decoded = decodeSingleSegment(rec, seg.samples) ?: continue
                val (cleanText, lang) = decoded
                val substantiveLen = cleanText.count { !it.isWhitespace() }
                if (lang.isNotEmpty() && substantiveLen >= 4) langSamples.add(lang)

                if (!languageConfirmed) {
                    if (LanguageFilter.shouldSkipVideoEarly(langSamples, minSamples = 8)) {
                        skippedEarly = true
                        return
                    }
                    if (LanguageFilter.isAllowedSourceLanguage(lang) && substantiveLen >= 4) {
                        languageConfirmed = true
                    }
                }
                if (!LanguageFilter.isAllowedSourceLanguage(lang)) continue

                val startMs = (seg.start * 1000L) / AudioChunkExtractor.TARGET_SAMPLE_RATE
                val durMs = (seg.samples.size * 1000L) / AudioChunkExtractor.TARGET_SAMPLE_RATE
                val item = SpeechSegmentResult(
                    startMs = startMs,
                    endMs = startMs + durMs.coerceAtLeast(450L),
                    text = cleanText,
                    langCode = lang,
                )
                pendingBatch.add(item)
                allSegments.add(item)
            }
        }

        try {
            var vadPos = 0
            val vadWindow = FloatArray(VAD_WINDOW_SAMPLES)

            AudioChunkExtractor.decodeFullAudioStream(
                context = context,
                uriString = uriString,
                filePath = filePath,
                onChunk = { chunk ->
                    if (skippedEarly) throw EarlySkipException()
                    var off = 0
                    while (off < chunk.size) {
                        val copyLen = minOf(vadWindow.size - vadPos, chunk.size - off)
                        System.arraycopy(chunk, off, vadWindow, vadPos, copyLen)
                        vadPos += copyLen
                        off += copyLen
                        if (vadPos == vadWindow.size) {
                            vad.acceptWaveform(vadWindow)
                            vadPos = 0
                            drainVad()
                            if (skippedEarly) throw EarlySkipException()
                            if (pendingBatch.size >= 10) {
                                val batch = pendingBatch.toList()
                                pendingBatch.clear()
                                onBatchReady(batch)
                            }
                        }
                    }
                },
                onProgress = onProgress,
            )

            vad.flush()
            drainVad()
            if (skippedEarly) {
                return@withContext StreamSummary(emptyList(), "한국어 또는 미지원 언어 영상으로 판단되어 스킵됨")
            }
            if (pendingBatch.isNotEmpty()) {
                val batch = pendingBatch.toList()
                pendingBatch.clear()
                onBatchReady(batch)
            }
            StreamSummary(allSegments, null)
        } catch (_: EarlySkipException) {
            StreamSummary(emptyList(), "한국어 또는 미지원 언어 영상으로 판단되어 스킵됨")
        } finally {
            runCatching { vad.release() }
        }
    }

    private fun createVad(vadPath: String): Vad {
        val vadConfig = VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = vadPath,
                threshold = 0.5f,
                minSilenceDuration = 0.35f,
                minSpeechDuration = 0.25f,
                windowSize = VAD_WINDOW_SAMPLES,
                maxSpeechDuration = 12.0f,
            ),
            sampleRate = AudioChunkExtractor.TARGET_SAMPLE_RATE,
            numThreads = 1,
            provider = "cpu",
            debug = false,
        )
        return Vad(assetManager = null, config = vadConfig)
    }

    private fun feedSamplesToVad(vad: Vad, samples: FloatArray) {
        var offset = 0
        val window = FloatArray(VAD_WINDOW_SAMPLES)
        while (offset + VAD_WINDOW_SAMPLES <= samples.size) {
            System.arraycopy(samples, offset, window, 0, VAD_WINDOW_SAMPLES)
            vad.acceptWaveform(window)
            offset += VAD_WINDOW_SAMPLES
        }
    }

    private fun decodeSingleSegment(rec: OfflineRecognizer, samples: FloatArray): Pair<String, String>? {
        val stream = rec.createStream()
        val result = try {
            stream.acceptWaveform(samples, AudioChunkExtractor.TARGET_SAMPLE_RATE)
            rec.decode(stream)
            rec.getResult(stream)
        } finally {
            stream.release()
        }
        val cleanText = LanguageFilter.stripSenseVoiceTags(result.text)
        if (cleanText.isBlank()) return null
        val lang = LanguageFilter.parseSenseVoiceLang(result.lang, result.text)
        return cleanText to lang
    }

    fun release() {
        runCatching { recognizer?.release() }
        recognizer = null
    }

    private class EarlySkipException : Exception()

    companion object {
        private const val VAD_WINDOW_SAMPLES = 512
    }
}
