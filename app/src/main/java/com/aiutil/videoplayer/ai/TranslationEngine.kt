package com.aiutil.videoplayer.ai

import android.util.Base64
import com.aiutil.videoplayer.model.TranslationEngineMode
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.roundToLong

/**
 * 동영상 자막 및 음성을 다국어 AI 번역하는 엔진.
 * - ML Kit 온디바이스 번역 (오프라인 지원)
 * - 온라인 자동 번역 폴백
 * - Gemini 멀티모달 AI (텍스트 문맥 번역 + 자막 없는 영상 오디오 전사/번역)
 */
class TranslationEngine {

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()

    private val json = Json { ignoreUnknownKeys = true }
    private val cache = ConcurrentHashMap<String, String>()
    private val translatorLock = Mutex()
    private val translators = HashMap<String, Translator>()
    private val translatorCallLocks = ConcurrentHashMap<String, Mutex>()
    private val languageIdentifier by lazy { LanguageIdentification.getClient() }
    private val parallelLimiter = Semaphore(4)
    internal val endpointCache = GeminiEndpointCache()

    data class TranscribedSubtitle(
        val startOffsetMs: Long,
        val endOffsetMs: Long,
        val originalText: String,
        val translatedText: String,
    )

    suspend fun translateText(
        text: String,
        targetLangCode: String,
        mode: TranslationEngineMode,
        geminiApiKey: String,
        sourceLangHint: String = "",
    ): String {
        val clean = text.trim()
        if (clean.isEmpty()) return ""
        val cacheKey = "${mode.name}:$targetLangCode:$clean"
        cache[cacheKey]?.let { return it }

        val normalizedHint = LanguageFilter.normalizeLangCode(sourceLangHint)
        val detectedLang = if (LanguageFilter.isAllowedSourceLanguage(normalizedHint)) {
            normalizedHint
        } else {
            detectLanguage(clean)
        }
        if (!LanguageFilter.isAllowedSourceLanguage(detectedLang) || detectedLang == targetLangCode.lowercase()) {
            cache[cacheKey] = clean
            return clean
        }

        val translated = when (mode) {
            TranslationEngineMode.GEMINI -> {
                if (geminiApiKey.isNotBlank()) {
                    translateWithGemini(listOf(clean), targetLangCode, geminiApiKey).firstOrNull()
                } else {
                    null
                } ?: translateWithWeb(clean, targetLangCode, detectedLang)
                    ?: translateWithMlKit(clean, detectedLang, targetLangCode)
            }

            TranslationEngineMode.ML_KIT -> {
                translateWithMlKit(clean, detectedLang, targetLangCode)
                    ?: translateWithWeb(clean, targetLangCode, detectedLang)
            }

            TranslationEngineMode.WEB -> {
                translateWithWeb(clean, targetLangCode, detectedLang)
                    ?: translateWithMlKit(clean, detectedLang, targetLangCode)
            }

            TranslationEngineMode.AUTO -> {
                if (geminiApiKey.isNotBlank()) {
                    translateWithGemini(listOf(clean), targetLangCode, geminiApiKey).firstOrNull()
                } else {
                    null
                } ?: translateWithWeb(clean, targetLangCode, detectedLang)
                    ?: translateWithMlKit(clean, detectedLang, targetLangCode)
            }
        }

        val finalResult = translated?.takeIf { it.isNotBlank() } ?: clean
        cache[cacheKey] = finalResult
        return finalResult
    }

    suspend fun translateBatch(
        texts: List<String>,
        targetLangCode: String,
        mode: TranslationEngineMode,
        geminiApiKey: String,
    ): List<String> = translateBatchWithHints(
        items = texts.map { it to "" },
        targetLangCode = targetLangCode,
        mode = mode,
        geminiApiKey = geminiApiKey,
    )

    suspend fun translateBatchWithHints(
        items: List<Pair<String, String>>,
        targetLangCode: String,
        mode: TranslationEngineMode,
        geminiApiKey: String,
    ): List<String> {
        if (items.isEmpty()) return emptyList()
        val texts = items.map { it.first }

        // Gemini API가 활성화되어 있고 429 쿨다운 중이 아니면 한 번의 요청으로 문맥을 살려 일괄 번역
        if ((mode == TranslationEngineMode.GEMINI || mode == TranslationEngineMode.AUTO) &&
            geminiApiKey.isNotBlank() &&
            !endpointCache.isInCooldown()
        ) {
            val uncachedIndices = ArrayList<Int>()
            val results = MutableList(texts.size) { "" }
            texts.forEachIndexed { index, raw ->
                val clean = raw.trim()
                val key = "${mode.name}:$targetLangCode:$clean"
                val hit = cache[key]
                if (clean.isEmpty()) {
                    results[index] = ""
                } else if (hit != null) {
                    results[index] = hit
                } else {
                    val detected = LanguageFilter.inferLangFromUnicode(clean)
                    if (detected.isNotEmpty() && !LanguageFilter.isAllowedSourceLanguage(detected)) {
                        results[index] = clean
                        cache[key] = clean
                    } else {
                        uncachedIndices.add(index)
                    }
                }
            }
            if (uncachedIndices.isNotEmpty()) {
                val batchInputs = uncachedIndices.map { texts[it].trim() }
                val geminiTranslated = translateWithGemini(batchInputs, targetLangCode, geminiApiKey)
                if (geminiTranslated.size == batchInputs.size) {
                    uncachedIndices.forEachIndexed { i, origIndex ->
                        val orig = texts[origIndex].trim()
                        val tr = geminiTranslated[i].ifBlank { orig }
                        cache["${mode.name}:$targetLangCode:$orig"] = tr
                        results[origIndex] = tr
                    }
                    return results
                }
            } else {
                return results
            }
        }

        // 2순위 (WEB 또는 AUTO 기본): 무료 구글 웹 배치 번역 우선 시도 (직역 감소) -> 실패 시 ML Kit 오프라인 폴백
        if (mode == TranslationEngineMode.WEB || mode == TranslationEngineMode.AUTO || mode == TranslationEngineMode.GEMINI) {
            val results = MutableList(items.size) { "" }
            val pending = ArrayList<Int>()
            val resolvedHints = ArrayList<String>(items.size)

            items.forEachIndexed { index, (raw, hint) ->
                val clean = raw.trim()
                val normHint = LanguageFilter.normalizeLangCode(hint)
                resolvedHints.add(normHint)
                val key = "${mode.name}:$targetLangCode:$clean"
                val hit = cache[key]
                if (clean.isEmpty()) {
                    results[index] = ""
                } else if (hit != null) {
                    results[index] = hit
                } else {
                    val uni = LanguageFilter.inferLangFromUnicode(clean)
                    val eff = if (LanguageFilter.isAllowedSourceLanguage(normHint)) normHint else uni
                    if (eff.isNotEmpty() && !LanguageFilter.isAllowedSourceLanguage(eff)) {
                        results[index] = clean
                        cache[key] = clean
                    } else {
                        pending.add(index)
                    }
                }
            }

            if (pending.isEmpty()) return results

            val remaining = ArrayList<Int>()
            for (chunk in pending.chunked(12)) {
                val chunkTexts = chunk.map { items[it].first.trim() }
                val chunkLang = chunk.firstNotNullOfOrNull { idx ->
                    resolvedHints[idx].takeIf { LanguageFilter.isAllowedSourceLanguage(it) }
                } ?: "auto"
                val webTranslated = translateBatchWithWeb(chunkTexts, chunkLang, targetLangCode)
                if (webTranslated.size == chunkTexts.size) {
                    chunk.forEachIndexed { i, origIndex ->
                        val orig = items[origIndex].first.trim()
                        val tr = webTranslated[i].ifBlank { orig }
                        cache["${mode.name}:$targetLangCode:$orig"] = tr
                        results[origIndex] = tr
                    }
                } else {
                    remaining.addAll(chunk)
                }
            }

            if (remaining.isEmpty()) return results

            // 웹 번역 실패분만 개별 폴백(웹 단건 -> ML Kit 오프라인)
            coroutineScope {
                remaining.map { origIndex ->
                    async(Dispatchers.IO) {
                        parallelLimiter.withPermit {
                            val (line, hint) = items[origIndex]
                            results[origIndex] = translateText(
                                text = line,
                                targetLangCode = targetLangCode,
                                mode = TranslationEngineMode.ML_KIT,
                                geminiApiKey = geminiApiKey,
                                sourceLangHint = hint,
                            )
                        }
                    }
                }.awaitAll()
            }
            return results
        }

        // ML_KIT 전용 모드: 온디바이스 ML Kit 병렬 처리
        return coroutineScope {
            items.map { (line, hint) ->
                async(Dispatchers.IO) {
                    parallelLimiter.withPermit {
                        translateText(line, targetLangCode, mode, geminiApiKey, sourceLangHint = hint)
                    }
                }
            }.awaitAll()
        }
    }

    /**
     * 자막이 없는 영상의 오디오 청크(WAV 또는 M4A)를 Gemini 멀티모달 모델로 음성 인식 + 번역한다.
     * 일본어(ja)·중국어(zh)·영어(en)만 번역 대상이며 기타 언어는 []를 반환한다.
     */
    suspend fun transcribeAndTranslateAudio(
        wavBytes: ByteArray,
        targetLangCode: String,
        geminiApiKey: String,
        mimeType: String = "audio/wav",
        durationHintMs: Long? = null,
    ): List<TranscribedSubtitle> = withContext(Dispatchers.IO) {
        if (geminiApiKey.isBlank() || wavBytes.size <= 44 || endpointCache.isInCooldown()) {
            return@withContext emptyList()
        }
        runCatching {
            val clipDurationMs = durationHintMs?.coerceAtLeast(1_000L)
                ?: ((wavBytes.size - 44).coerceAtLeast(0) / 32L).coerceAtLeast(1_000L)
            val base64Audio = Base64.encodeToString(wavBytes, Base64.NO_WRAP)
            val prompt = """
                Listen to this video audio segment (duration: ${clipDurationMs}ms).
                1. Only transcribe spoken dialogue if it is Japanese ("ja"), Chinese ("zh"), or English ("en").
                   If the speech is Korean or any other language, or if there is only silence/music, return [].
                2. Translate each dialogue line naturally into target language code "$targetLangCode".
                3. Return ONLY a JSON array of objects with fields:
                   "startMs" and "endMs" must be integer milliseconds between 0 and $clipDurationMs (NOT seconds),
                   "original" (string),
                   "translated" (string).
            """.trimIndent()

            val bodyJson = buildJsonObject {
                put("contents", buildJsonArray {
                    add(buildJsonObject {
                        put("role", "user")
                        put("parts", buildJsonArray {
                            add(buildJsonObject {
                                put("text", prompt)
                            })
                            add(buildJsonObject {
                                // Vertex AI 및 Generative Language API 공통 호환을 위해 카멜케이스 필드 사용
                                put("inlineData", buildJsonObject {
                                    put("mimeType", mimeType)
                                    put("data", base64Audio)
                                })
                            })
                        })
                    })
                })
                put("generationConfig", buildJsonObject {
                    put("responseMimeType", "application/json")
                    put("temperature", 0.2)
                })
            }.toString()

            val textPayload = callGeminiGenerateContent(bodyJson, geminiApiKey)
                ?: return@withContext emptyList()
            val cleanArrayText = extractJsonArray(textPayload) ?: return@withContext emptyList()
            parseTranscribedSubtitles(cleanArrayText, clipDurationMs)
        }.getOrDefault(emptyList())
    }

    /** 텍스트의 주 언어를 판별한다. 사전 번역 시 한국어 영상 스킵 여부 판단에도 사용한다. */
    suspend fun identifyLanguageCode(text: String): String = detectLanguage(text)

    private suspend fun detectLanguage(text: String): String {
        val sample = text.take(120)
        val mlDetected = runCatching {
            val tag = languageIdentifier.identifyLanguage(sample).await()
            LanguageFilter.normalizeLangCode(tag)
        }.getOrNull()?.takeIf { it.isNotEmpty() }
        if (mlDetected != null) return mlDetected

        return LanguageFilter.inferLangFromUnicode(sample).ifEmpty { "en" }
    }

    private suspend fun translateWithMlKit(
        text: String,
        sourceLangCode: String,
        targetLangCode: String,
    ): String? {
        val src = TranslateLanguage.fromLanguageTag(sourceLangCode) ?: TranslateLanguage.ENGLISH
        val dst = TranslateLanguage.fromLanguageTag(targetLangCode) ?: return null
        if (src == dst) return text

        val callMutex = translatorCallLocks.getOrPut("$src->$dst") { Mutex() }
        return callMutex.withLock {
            runCatching {
                val translator = getOrCreateTranslator(src, dst)
                val conditions = DownloadConditions.Builder().build()
                var downloaded = runCatching { translator.downloadModelIfNeeded(conditions).await() }.isSuccess
                if (!downloaded) {
                    downloaded = runCatching { translator.downloadModelIfNeeded(conditions).await() }.isSuccess
                }
                if (!downloaded) return@runCatching null
                translator.translate(text).await()
            }.getOrNull()
        }
    }

    private suspend fun getOrCreateTranslator(src: String, dst: String): Translator {
        val key = "$src->$dst"
        return translatorLock.withLock {
            translators.getOrPut(key) {
                val options = TranslatorOptions.Builder()
                    .setSourceLanguage(src)
                    .setTargetLanguage(dst)
                    .build()
                Translation.getClient(options)
            }
        }
    }

    private suspend fun translateBatchWithWeb(
        lines: List<String>,
        sourceLangCode: String,
        targetLangCode: String,
    ): List<String> {
        if (lines.isEmpty()) return emptyList()
        if (lines.size == 1) {
            val single = translateWithWeb(lines[0], targetLangCode, sourceLangCode)
            return if (single != null) listOf(single) else emptyList()
        }
        val delimiter = "\n§§§\n"
        val joined = lines.joinToString(delimiter)
        val translatedJoined = translateWithWeb(joined, targetLangCode, sourceLangCode)
            ?: return emptyList()
        val split = translatedJoined.split(Regex("""\s*§§§\s*"""))
        return if (split.size == lines.size) {
            split.map { it.trim() }
        } else {
            emptyList()
        }
    }

    private suspend fun translateWithWeb(
        text: String,
        targetLangCode: String,
        sourceLangCode: String = "auto",
    ): String? =
        withContext(Dispatchers.IO) {
            runCatching {
                val sl = when (LanguageFilter.normalizeLangCode(sourceLangCode)) {
                    "ja" -> "ja"
                    "zh" -> "zh-CN"
                    "en" -> "en"
                    else -> "auto"
                }
                val encoded = URLEncoder.encode(text, "UTF-8")
                val url =
                    "https://translate.googleapis.com/translate_a/single?client=gtx&sl=$sl&tl=${
                        URLEncoder.encode(targetLangCode, "UTF-8")
                    }&dt=t&q=$encoded"
                val request = Request.Builder()
                    .url(url)
                    .header("User-Agent", "Mozilla/5.0")
                    .get()
                    .build()
                httpClient.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) return@withContext null
                    val body = resp.body?.string() ?: return@withContext null
                    val root = JSONArray(body)
                    val segments = root.optJSONArray(0) ?: return@withContext null
                    buildString {
                        for (i in 0 until segments.length()) {
                            val part = segments.optJSONArray(i)?.optString(0).orEmpty()
                            append(part)
                        }
                    }.trim().ifBlank { null }
                }
            }.getOrNull()
        }

    private suspend fun translateWithGemini(
        lines: List<String>,
        targetLangCode: String,
        geminiApiKey: String,
    ): List<String> = withContext(Dispatchers.IO) {
        if (lines.isEmpty() || geminiApiKey.isBlank()) return@withContext emptyList()
        runCatching {
            val indexedInput = buildJsonArray {
                lines.forEach { add(JsonPrimitive(it)) }
            }.toString()

            val prompt = """
                Translate the following JSON array of video subtitle lines naturally into language code "$targetLangCode".
                Keep line breaks inside each subtitle if appropriate.
                Return ONLY a JSON array of translated strings with the exact same length (${lines.size}) and order.
                Input:
                $indexedInput
            """.trimIndent()

            val bodyJson = buildJsonObject {
                put("contents", buildJsonArray {
                    add(buildJsonObject {
                        put("role", "user")
                        put("parts", buildJsonArray {
                            add(buildJsonObject { put("text", prompt) })
                        })
                    })
                })
                put("generationConfig", buildJsonObject {
                    put("responseMimeType", "application/json")
                    put("temperature", 0.2)
                })
            }.toString()

            val textPayload = callGeminiGenerateContent(bodyJson, geminiApiKey)
                ?: return@withContext emptyList()
            val arrText = extractJsonArray(textPayload) ?: return@withContext emptyList()
            val arr = json.parseToJsonElement(arrText).jsonArray
            arr.map { it.jsonPrimitive.content }
        }.getOrDefault(emptyList())
    }

    /**
     * 설정된 우선순위에 따라 최신 Gemini 모델 및 엔드포인트를 호출하되,
     * 성공한 엔드포인트를 캐싱하고 403/404는 10분 스킵, 429는 60초 쿨다운한다.
     */
    private fun callGeminiGenerateContent(bodyJson: String, rawApiKey: String): String? {
        val cleanKey = rawApiKey.trim()
        if (cleanKey.isEmpty() || endpointCache.isInCooldown()) return null
        val endpoints = resolveGeminiEndpoints(cleanKey)
        val mediaType = "application/json; charset=utf-8".toMediaType()
        for (idx in endpointCache.orderedIndices(endpoints.size)) {
            val result = runCatching {
                val request = Request.Builder()
                    .url(endpoints[idx])
                    .header("x-goog-api-key", cleanKey)
                    .post(bodyJson.toRequestBody(mediaType))
                    .build()
                httpClient.newCall(request).execute().use { resp ->
                    if (resp.code == 429) {
                        endpointCache.markRateLimited()
                        return null
                    }
                    if (resp.code == 403 || resp.code == 404) {
                        endpointCache.markFailed(idx)
                        return@use null
                    }
                    if (!resp.isSuccessful) return@use null
                    val raw = resp.body?.string() ?: return@use null
                    extractGeminiText(raw)
                }
            }.getOrNull()
            if (!result.isNullOrBlank()) {
                endpointCache.markSuccess(idx)
                return result
            }
        }
        return null
    }

    private fun extractGeminiText(responseBody: String): String? {
        return runCatching {
            val root = json.parseToJsonElement(responseBody).jsonObject
            val candidates = root["candidates"] as? JsonArray ?: return null
            val first = candidates.firstOrNull() as? JsonObject ?: return null
            val content = first["content"] as? JsonObject ?: return null
            val parts = content["parts"] as? JsonArray ?: return null
            parts.firstOrNull()?.jsonObject?.get("text")?.jsonPrimitive?.content
        }.getOrNull()
    }

    private fun extractJsonArray(raw: String): String? {
        val start = raw.indexOf('[')
        val end = raw.lastIndexOf(']')
        if (start < 0 || end <= start) return null
        return raw.substring(start, end + 1)
    }

    fun close() {
        translators.values.forEach { runCatching { it.close() } }
        translators.clear()
        runCatching { languageIdentifier.close() }
    }
}

/**
 * Gemini 엔드포인트 성공 캐시 · 실패 스킵(10분) · 429 쿨다운(60초)을 관리한다.
 */
internal class GeminiEndpointCache(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    @Volatile
    private var preferredIndex: Int = 0

    @Volatile
    private var cooldownUntilMs: Long = 0L

    private val failedUntilMs = ConcurrentHashMap<Int, Long>()

    fun isInCooldown(): Boolean = clockMs() < cooldownUntilMs

    fun orderedIndices(count: Int): List<Int> {
        if (count <= 0) return emptyList()
        val now = clockMs()
        val candidates = ArrayList<Int>(count)
        val pref = preferredIndex.coerceIn(0, count - 1)
        if ((failedUntilMs[pref] ?: 0L) <= now) {
            candidates.add(pref)
        }
        for (i in 0 until count) {
            if (i != pref && (failedUntilMs[i] ?: 0L) <= now) {
                candidates.add(i)
            }
        }
        return candidates
    }

    fun markSuccess(index: Int) {
        preferredIndex = index
        failedUntilMs.remove(index)
    }

    fun markFailed(index: Int, ttlMs: Long = 600_000L) {
        failedUntilMs[index] = clockMs() + ttlMs
    }

    fun markRateLimited(cooldownMs: Long = 60_000L) {
        cooldownUntilMs = clockMs() + cooldownMs
    }
}

/**
 * Gemini API 호출용 엔드포인트 우선순위 목록을 반환한다.
 * - 신규 발급 키에서 deprecated 모델(gemini-2.5-flash) 404 오류를 피하기 위해
 *   최신 모델(`gemini-3.5-flash-lite`, `gemini-4-hydrogen`)을 우선 호출한다.
 * - AI Studio(`generativelanguage.googleapis.com`) 실패 시 기존 호환 및 Vertex AI Express Mode로 폴백한다.
 */
internal fun resolveGeminiEndpoints(apiKey: String): List<String> {
    val cleanKey = apiKey.trim()
    if (cleanKey.isEmpty()) return emptyList()
    val encodedKey = URLEncoder.encode(cleanKey, "UTF-8")
    return listOf(
        "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash-lite:generateContent?key=$encodedKey",
        "https://generativelanguage.googleapis.com/v1beta/models/gemini-4-hydrogen:generateContent?key=$encodedKey",
        "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent?key=$encodedKey",
        "https://aiplatform.googleapis.com/v1/publishers/google/models/gemini-3.5-flash-lite:generateContent?key=$encodedKey",
    )
}

/**
 * Gemini 오디오 전사·번역 응답 JSON 배열을 파싱한다.
 * 모델이 간혹 초(seconds) 단위로 `startMs`/`endMs`를 반환하는 경우 밀리초(ms)로 자동 보정한다.
 */
internal fun parseTranscribedSubtitles(
    rawJsonArrayText: String,
    clipDurationMs: Long = 8000L,
): List<TranslationEngine.TranscribedSubtitle> = runCatching {
    val parser = Json { ignoreUnknownKeys = true }
    val arr = parser.parseToJsonElement(rawJsonArrayText).jsonArray
    if (arr.isEmpty()) return@runCatching emptyList()

    data class RawSeg(
        val start: Double?,
        val end: Double?,
        val orig: String,
        val trans: String,
    )

    val rawList = arr.mapNotNull { el ->
        val obj = el.jsonObject
        val orig = obj["original"]?.jsonPrimitive?.content?.trim().orEmpty()
        val trans = obj["translated"]?.jsonPrimitive?.content?.trim().orEmpty()
        if (orig.isBlank() && trans.isBlank()) return@mapNotNull null
        val s = obj["startMs"]?.jsonPrimitive?.content?.toDoubleOrNull()
        val e = obj["endMs"]?.jsonPrimitive?.content?.toDoubleOrNull()
        RawSeg(start = s, end = e, orig = orig, trans = trans)
    }
    if (rawList.isEmpty()) return@runCatching emptyList()

    val maxEnd = rawList.mapNotNull { it.end ?: it.start }.maxOrNull() ?: 0.0
    val scale = if (maxEnd > 0.0 && maxEnd <= 30.0 && clipDurationMs >= 1000L) 1000.0 else 1.0
    val safeDuration = clipDurationMs.coerceAtLeast(1000L)

    rawList.map { seg ->
        val startMs = ((seg.start ?: 0.0) * scale).roundToLong().coerceIn(0L, safeDuration)
        val rawEndMs = seg.end?.let { (it * scale).roundToLong() } ?: (startMs + 2500L)
        val minEndMs = (startMs + 400L).coerceAtMost(safeDuration)
        val endMs = rawEndMs.coerceIn(minEndMs, safeDuration)
        TranslationEngine.TranscribedSubtitle(
            startOffsetMs = startMs,
            endOffsetMs = endMs,
            originalText = seg.orig.ifBlank { seg.trans },
            translatedText = seg.trans.ifBlank { seg.orig },
        )
    }
}.getOrDefault(emptyList())
