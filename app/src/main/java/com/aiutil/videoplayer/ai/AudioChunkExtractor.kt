package com.aiutil.videoplayer.ai

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * 동영상 오디오 트랙을 16kHz 모노 PCM(WAV/FloatArray) 또는 무손실 AAC(.m4a)로 추출한다.
 */
object AudioChunkExtractor {

    const val TARGET_SAMPLE_RATE = 16_000
    private const val MAX_DECODE_WALL_MS = 4_500L
    private const val VAD_WINDOW_SAMPLES = 512

    suspend fun extractWavChunk(
        context: Context,
        uriString: String,
        filePath: String,
        startMs: Long,
        durationMs: Long = 10_000L,
        maxDurationMs: Long = 15_000L,
        maxDecodeWallMs: Long = MAX_DECODE_WALL_MS,
    ): ByteArray? = withContext(Dispatchers.IO) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null

        try {
            if (!setExtractorDataSource(extractor, context, filePath, uriString)) {
                return@withContext null
            }

            var audioTrackIndex = -1
            var audioFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    audioFormat = fmt
                    break
                }
            }
            if (audioTrackIndex < 0 || audioFormat == null) return@withContext null

            val mime = audioFormat.getString(MediaFormat.KEY_MIME) ?: return@withContext null
            extractor.selectTrack(audioTrackIndex)
            val startUs = startMs.coerceAtLeast(0L) * 1_000L
            val endUs = startUs + durationMs.coerceIn(2_000L, maxDurationMs) * 1_000L
            // 구간 시작점 대사가 잘리지 않도록 직전 동기 프레임으로 이동
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            var inputSampleRate = if (audioFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                audioFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else {
                44_100
            }
            var channelCount = if (audioFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                audioFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else {
                2
            }
            var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT

            codec = createAudioDecoder(mime, audioFormat)

            val pcmMono16k = ByteArrayOutputStream()
            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            val wallStart = System.currentTimeMillis()

            while (!outputDone && (System.currentTimeMillis() - wallStart) < maxDecodeWallMs) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            val sampleTimeUs = extractor.sampleTime
                            if (sampleSize < 0 || sampleTimeUs > endUs) {
                                codec.queueInputBuffer(
                                    inIdx,
                                    0,
                                    0,
                                    0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(
                                    inIdx,
                                    0,
                                    sampleSize,
                                    sampleTimeUs,
                                    0
                                )
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(bufferInfo, 10_000L)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFmt = codec.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            inputSampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channelCount = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                            pcmEncoding = outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        }
                    }

                    outIdx >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && bufferInfo.size > 0 && bufferInfo.presentationTimeUs >= startUs) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            downsampleToMono16k(
                                pcmBuffer = outBuf,
                                byteCount = bufferInfo.size,
                                sampleRate = inputSampleRate,
                                channels = channelCount.coerceAtLeast(1),
                                pcmEncoding = pcmEncoding,
                                out = pcmMono16k,
                            )
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                }
            }

            val pcmData = pcmMono16k.toByteArray()
            if (pcmData.size < 1600) return@withContext null
            wrapAsWav(pcmData, TARGET_SAMPLE_RATE, 1, 16)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    /** 온디바이스 SenseVoice/VAD 입력용 16kHz 모노 Float PCM(-1f..1f) 구간 추출. */
    suspend fun extractFloatPcmChunk(
        context: Context,
        uriString: String,
        filePath: String,
        startMs: Long,
        durationMs: Long = 18_000L,
        maxDurationMs: Long = 30_000L,
        maxDecodeWallMs: Long = 12_000L,
    ): FloatArray? {
        val wav = extractWavChunk(
            context = context,
            uriString = uriString,
            filePath = filePath,
            startMs = startMs,
            durationMs = durationMs,
            maxDurationMs = maxDurationMs,
            maxDecodeWallMs = maxDecodeWallMs,
        ) ?: return null
        if (wav.size <= 44) return null
        val sampleCount = (wav.size - 44) / 2
        val buf = ByteBuffer.wrap(wav, 44, sampleCount * 2).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return FloatArray(sampleCount) { i ->
            (buf.get(i).toFloat() / 32768f).coerceIn(-1f, 1f)
        }
    }

    /** 전체 오디오 트랙을 단 1회만 열어 16kHz 모노 Float PCM 청크로 스트리밍 디코딩한다. */
    suspend fun decodeFullAudioStream(
        context: Context,
        uriString: String,
        filePath: String,
        onChunk: suspend (FloatArray) -> Unit,
        onProgress: (Float) -> Unit = {},
    ): Long = withContext(Dispatchers.IO) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var totalSamples = 0L
        try {
            if (!setExtractorDataSource(extractor, context, filePath, uriString)) {
                return@withContext 0L
            }

            var audioTrackIndex = -1
            var audioFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    audioFormat = fmt
                    break
                }
            }
            if (audioTrackIndex < 0 || audioFormat == null) return@withContext 0L

            val mime = audioFormat.getString(MediaFormat.KEY_MIME) ?: return@withContext 0L
            val durationUs = if (audioFormat.containsKey(MediaFormat.KEY_DURATION)) {
                audioFormat.getLong(MediaFormat.KEY_DURATION)
            } else 0L

            extractor.selectTrack(audioTrackIndex)
            var inputSampleRate = if (audioFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                audioFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else 44_100
            var channelCount = if (audioFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                audioFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
            } else 2
            var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT

            codec = createAudioDecoder(mime, audioFormat)

            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var tryAgainAfterEos = 0
            val emitBatchSize = VAD_WINDOW_SAMPLES * 32
            val accBuffer = FloatArray(emitBatchSize)
            var accPos = 0
            var lastProgressPtsUs = 0L

            while (!outputDone) {
                currentCoroutineContext().ensureActive()
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            val sampleTimeUs = extractor.sampleTime
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(inIdx, 0, sampleSize, sampleTimeUs, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(bufferInfo, 10_000L)
                when {
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (inputDone) {
                            tryAgainAfterEos++
                            if (tryAgainAfterEos >= 80) {
                                outputDone = true
                            }
                        }
                    }

                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        tryAgainAfterEos = 0
                        val outFmt = codec.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            inputSampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channelCount = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                            pcmEncoding = outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        }
                    }

                    outIdx >= 0 -> {
                        tryAgainAfterEos = 0
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && bufferInfo.size > 0) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            val resampled = downsampleToMono16kFloat(
                                pcmBuffer = outBuf,
                                byteCount = bufferInfo.size,
                                sampleRate = inputSampleRate,
                                channels = channelCount,
                                pcmEncoding = pcmEncoding,
                            )
                            var srcOff = 0
                            while (srcOff < resampled.size) {
                                val space = emitBatchSize - accPos
                                val copyLen = minOf(space, resampled.size - srcOff)
                                System.arraycopy(resampled, srcOff, accBuffer, accPos, copyLen)
                                accPos += copyLen
                                srcOff += copyLen
                                if (accPos == emitBatchSize) {
                                    onChunk(accBuffer.copyOf())
                                    totalSamples += emitBatchSize
                                    accPos = 0
                                }
                            }
                            if (durationUs > 0L && bufferInfo.presentationTimeUs - lastProgressPtsUs >= 1_000_000L) {
                                lastProgressPtsUs = bufferInfo.presentationTimeUs
                                onProgress((bufferInfo.presentationTimeUs.toFloat() / durationUs).coerceIn(0f, 1f))
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                }
            }

            if (accPos > 0) {
                onChunk(accBuffer.copyOf(accPos))
                totalSamples += accPos
            }
            onProgress(1f)
            totalSamples
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    /**
     * 디코딩 없이 MediaExtractor + MediaMuxer로 오디오 트랙을 무손실 `.m4a` 청크로 복사한다.
     * Gemini 클라우드 폴백 시 WAV 대비 용량을 약 1/10로 줄여 네트워크 전송 속도를 높인다.
     */
    suspend fun extractM4aChunk(
        context: Context,
        uriString: String,
        filePath: String,
        startMs: Long,
        durationMs: Long = 18_000L,
    ): ByteArray? = withContext(Dispatchers.IO) {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        val tempFile = File.createTempFile("chunk_audio_", ".m4a", context.cacheDir)
        try {
            if (!setExtractorDataSource(extractor, context, filePath, uriString)) {
                return@withContext null
            }

            var audioTrackIndex = -1
            var audioFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    audioFormat = fmt
                    break
                }
            }
            if (audioTrackIndex < 0 || audioFormat == null) return@withContext null
            val mime = audioFormat.getString(MediaFormat.KEY_MIME).orEmpty()
            if (!mime.contains("mp4a", ignoreCase = true) && !mime.contains("aac", ignoreCase = true)) {
                return@withContext null
            }

            extractor.selectTrack(audioTrackIndex)
            val startUs = startMs.coerceAtLeast(0L) * 1_000L
            val endUs = startUs + durationMs.coerceAtLeast(2_000L) * 1_000L
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            muxer = MediaMuxer(tempFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val muxTrack = muxer.addTrack(audioFormat)
            muxer.start()

            val maxBuf = if (audioFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                audioFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE).coerceAtLeast(64 * 1024)
            } else 256 * 1024
            val buffer = ByteBuffer.allocate(maxBuf)
            val info = MediaCodec.BufferInfo()
            var basePtsUs = -1L
            var sampleCount = 0

            while (true) {
                val size = extractor.readSampleData(buffer, 0)
                val ptsUs = extractor.sampleTime
                if (size < 0 || ptsUs > endUs) break
                if (ptsUs >= startUs) {
                    if (basePtsUs < 0L) basePtsUs = ptsUs
                    info.offset = 0
                    info.size = size
                    info.presentationTimeUs = (ptsUs - basePtsUs).coerceAtLeast(0L)
                    info.flags = extractor.sampleFlags
                    muxer.writeSampleData(muxTrack, buffer, info)
                    sampleCount++
                }
                extractor.advance()
            }

            runCatching { muxer.stop() }
            runCatching { muxer.release() }
            muxer = null

            if (sampleCount == 0 || !tempFile.exists() || tempFile.length() < 512L) {
                null
            } else {
                tempFile.readBytes()
            }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { muxer?.release() }
            runCatching { extractor.release() }
            tempFile.delete()
        }
    }

    private fun downsampleToMono16kFloat(
        pcmBuffer: ByteBuffer,
        byteCount: Int,
        sampleRate: Int,
        channels: Int,
        pcmEncoding: Int,
    ): FloatArray {
        val ordered = pcmBuffer.order(ByteOrder.LITTLE_ENDIAN)
        val mono: FloatArray = if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
            val floatBuf = ordered.asFloatBuffer()
            val count = minOf(byteCount / (4 * channels), floatBuf.remaining() / channels)
            if (count <= 0) return FloatArray(0)
            FloatArray(count) { i ->
                var sum = 0f
                for (ch in 0 until channels) sum += floatBuf.get(i * channels + ch)
                (sum / channels).coerceIn(-1f, 1f)
            }
        } else {
            val shortBuf = ordered.asShortBuffer()
            val count = minOf(byteCount / (2 * channels), shortBuf.remaining() / channels)
            if (count <= 0) return FloatArray(0)
            FloatArray(count) { i ->
                var sum = 0f
                for (ch in 0 until channels) sum += shortBuf.get(i * channels + ch).toFloat() / 32768f
                (sum / channels).coerceIn(-1f, 1f)
            }
        }

        if (sampleRate == TARGET_SAMPLE_RATE || mono.isEmpty()) return mono
        val ratio = sampleRate.toDouble() / TARGET_SAMPLE_RATE.toDouble()
        val outLen = (mono.size / ratio).toInt().coerceAtLeast(1)
        if (ratio > 1.0) {
            // 박스 평균(로우패스) 다운샘플링으로 48kHz/44.1kHz -> 16kHz 변환 시 고주파 앨리어싱 잡음 제거
            return FloatArray(outLen) { i ->
                val start = (i * ratio).toInt().coerceIn(0, mono.size - 1)
                val end = (((i + 1) * ratio).toInt()).coerceIn(start + 1, mono.size)
                var sum = 0f
                for (k in start until end) sum += mono[k]
                sum / (end - start)
            }
        }
        return FloatArray(outLen) { i ->
            val pos = i * ratio
            val idx = pos.toInt().coerceIn(0, mono.size - 1)
            val nextIdx = (idx + 1).coerceAtMost(mono.size - 1)
            val frac = (pos - idx).toFloat()
            mono[idx] * (1f - frac) + mono[nextIdx] * frac
        }
    }

    private fun downsampleToMono16k(
        pcmBuffer: ByteBuffer,
        byteCount: Int,
        sampleRate: Int,
        channels: Int,
        pcmEncoding: Int,
        out: ByteArrayOutputStream,
    ) {
        val ordered = pcmBuffer.order(ByteOrder.LITTLE_ENDIAN)
        val monoSamples: ShortArray = if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
            val floatBuf = ordered.asFloatBuffer()
            val sampleCountTotal = minOf(byteCount / (4 * channels), floatBuf.remaining() / channels)
            if (sampleCountTotal <= 0) return
            ShortArray(sampleCountTotal) { i ->
                var sum = 0f
                for (ch in 0 until channels) {
                    sum += floatBuf.get(i * channels + ch)
                }
                val normalized = (sum / channels).coerceIn(-1f, 1f)
                (normalized * 32767f).roundToInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    .toShort()
            }
        } else {
            val shortBuf = ordered.asShortBuffer()
            val sampleCountTotal = minOf(byteCount / (2 * channels), shortBuf.remaining() / channels)
            if (sampleCountTotal <= 0) return
            ShortArray(sampleCountTotal) { i ->
                var sum = 0
                for (ch in 0 until channels) {
                    sum += shortBuf.get(i * channels + ch).toInt()
                }
                (sum / channels).toShort()
            }
        }
        val sampleCountTotal = monoSamples.size

        if (sampleRate == TARGET_SAMPLE_RATE) {
            writeShortsLittleEndian(monoSamples, sampleCountTotal, out)
            return
        }

        val ratio = sampleRate.toDouble() / TARGET_SAMPLE_RATE.toDouble()
        val outLen = (sampleCountTotal / ratio).roundToInt().coerceAtLeast(1)
        val resampled = ShortArray(outLen)
        for (i in 0 until outLen) {
            val srcIdx = (i * ratio).toInt().coerceIn(0, sampleCountTotal - 1)
            resampled[i] = monoSamples[srcIdx]
        }
        writeShortsLittleEndian(resampled, outLen, out)
    }

    private fun writeShortsLittleEndian(samples: ShortArray, count: Int, out: ByteArrayOutputStream) {
        val bytes = ByteArray(count * 2)
        for (i in 0 until count) {
            val v = samples[i].toInt()
            bytes[i * 2] = (v and 0xFF).toByte()
            bytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        out.write(bytes)
    }

    private fun wrapAsWav(
        pcmData: ByteArray,
        sampleRate: Int,
        channels: Int,
        bitsPerSample: Int,
    ): ByteArray {
        val totalDataLen = pcmData.size + 36
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(totalDataLen)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16) // PCM fmt chunk size
            putShort(1) // PCM format
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(byteRate)
            putShort((channels * bitsPerSample / 8).toShort())
            putShort(bitsPerSample.toShort())
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(pcmData.size)
        }.array()
        return header + pcmData
    }

    private fun setExtractorDataSource(
        extractor: MediaExtractor,
        context: Context,
        filePath: String,
        uriString: String,
    ): Boolean {
        if (filePath.isNotBlank() && File(filePath).canRead()) {
            val ok = runCatching {
                extractor.setDataSource(filePath)
                true
            }.getOrDefault(false)
            if (ok) return true
        }
        if (uriString.isNotBlank()) {
            return runCatching {
                extractor.setDataSource(context, Uri.parse(uriString), null)
                true
            }.getOrDefault(false)
        }
        return false
    }

    private fun createAudioDecoder(mime: String, format: MediaFormat): MediaCodec {
        runCatching {
            return MediaCodec.createDecoderByType(mime).apply {
                configure(format, null, null, 0)
                start()
            }
        }
        val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        for (info in infos) {
            if (info.isEncoder) continue
            if (!info.supportedTypes.any { it.equals(mime, ignoreCase = true) }) continue
            val created = runCatching {
                MediaCodec.createByCodecName(info.name).apply {
                    configure(format, null, null, 0)
                    start()
                }
            }.getOrNull()
            if (created != null) return created
        }
        error("오디오 디코더($mime)를 초기화할 수 없습니다.")
    }
}
