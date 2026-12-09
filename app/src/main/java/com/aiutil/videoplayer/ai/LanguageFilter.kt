package com.aiutil.videoplayer.ai

import java.util.Locale

/**
 * AI 번역 대상 언어 정책:
 * 일본어(ja), 중국어(zh), 영어(en)만 번역하고 한국어 및 기타 언어는 모두 스킵한다.
 */
object LanguageFilter {

    val ALLOWED_SOURCE_LANGS: Set<String> = setOf("ja", "zh", "en")

    private val SENSE_VOICE_TAG_REGEX = Regex("""<\|[^|>]+\|>""")
    private val SENSE_VOICE_LANG_REGEX = Regex("""<\|(ja|zh|en|ko|yue|nospeech)\|>""", RegexOption.IGNORE_CASE)

    fun normalizeLangCode(code: String?): String {
        val raw = code.orEmpty()
            .trim()
            .removePrefix("<|")
            .removeSuffix("|>")
            .lowercase(Locale.US)
        if (raw.isBlank() || raw == "und" || raw == "auto" || raw == "nospeech") return ""
        val base = raw.substringBefore('-').substringBefore('_')
        return when (base) {
            "yue", "cmn", "wuu", "zho" -> "zh"
            "jpn" -> "ja"
            "eng" -> "en"
            "kor" -> "ko"
            else -> base
        }
    }

    fun isAllowedSourceLanguage(langCode: String?): Boolean =
        normalizeLangCode(langCode) in ALLOWED_SOURCE_LANGS

    fun stripSenseVoiceTags(rawText: String): String {
        return SENSE_VOICE_TAG_REGEX.replace(rawText, " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    fun parseSenseVoiceLang(rawLang: String?, rawText: String): String {
        val clean = stripSenseVoiceTags(rawText)
        val byUnicode = inferLangFromUnicode(clean)
        val fromField = normalizeLangCode(rawLang).takeIf { it.isNotEmpty() && it != "nospeech" }
        val fromTag = SENSE_VOICE_LANG_REGEX.find(rawText)?.let {
            normalizeLangCode(it.groupValues[1]).takeIf { c -> c.isNotEmpty() && c != "nospeech" }
        }
        val modelLang = fromField ?: fromTag ?: ""

        // SenseVoice가 짧은 일본어·영어 발화에 <|ko|>를 오태그하는 경우가 잦아 문자 분포를 최우선 신뢰
        if (byUnicode == "ja" || byUnicode == "ko" || byUnicode == "en") {
            return byUnicode
        }
        if (byUnicode == "zh") {
            return if (modelLang == "ja") "ja" else "zh"
        }
        return modelLang
    }

    fun inferLangFromUnicode(text: String): String {
        val letters = text.filter { it.isLetter() }
        if (letters.isEmpty()) return ""
        val total = letters.length.toFloat()

        val hangul = letters.count { it in '\uAC00'..'\uD7A3' || it in '\u1100'..'\u11FF' || it in '\u3130'..'\u318F' }
        if (hangul / total >= 0.30f) return "ko"

        val kana = letters.count { it in '\u3040'..'\u309F' || it in '\u30A0'..'\u30FF' || it in '\u31F0'..'\u31FF' }
        if (kana / total >= 0.12f) return "ja"

        val cjk = letters.count { it in '\u4E00'..'\u9FFF' || it in '\u3400'..'\u4DBF' }
        if (cjk / total >= 0.30f) return "zh"

        val latin = letters.count { it in 'a'..'z' || it in 'A'..'Z' }
        if (latin / total >= 0.60f) return "en"

        return ""
    }

    fun shouldSkipVideoEarly(detectedLangs: List<String>, minSamples: Int = 8): Boolean {
        val valid = detectedLangs.map(::normalizeLangCode).filter { it.isNotEmpty() }
        if (valid.size < minSamples) return false
        return valid.none { it in ALLOWED_SOURCE_LANGS }
    }

    /** 이미 한국어로 번역 완료된 동반 자막 파일(`.ko.srt` 등)인지 확인한다. */
    fun isPreTranslatedKoreanSubtitleFile(fileName: String): Boolean {
        val lower = fileName.lowercase(Locale.US)
        return lower.endsWith(".ko.srt") || lower.endsWith(".ko.vtt") || lower.endsWith(".ko.ass")
    }
}
