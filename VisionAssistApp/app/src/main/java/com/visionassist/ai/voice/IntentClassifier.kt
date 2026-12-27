package com.visionassist.ai.voice

import com.visionassist.ai.core.VoiceLocaleConfig

/**
 * Pure Kotlin locale-aware intent classifier (FR-02, UC-01..UC-03, UC-09, TECH_SPEC Item 4).
 * Consumes keyword tables exclusively from VoiceLocaleConfig (zero hardcoded spoken strings).
 */
class IntentClassifier(
    val localeConfig: VoiceLocaleConfig = VoiceLocaleConfig.EN_US
) {

    fun extractVoskText(jsonOrRaw: String): String {
        val trimmed = jsonOrRaw.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.startsWith("{")) {
            val textMatch = VOSK_TEXT_REGEX.find(trimmed)
            if (textMatch != null) {
                return textMatch.groupValues[1].trim()
            }
            val partialMatch = VOSK_PARTIAL_REGEX.find(trimmed)
            if (partialMatch != null) {
                return partialMatch.groupValues[1].trim()
            }
        }
        return trimmed
    }

    fun normalize(raw: String): String {
        val extracted = extractVoskText(raw)
        if (extracted.isBlank()) return ""
        return extracted
            .lowercase(localeConfig.activeLocale)
            .replace(ARABIC_DIACRITICS_AND_TATWEEL_REGEX, "")
            .replace(ARABIC_ALEF_VARIANTS_REGEX, "ا")
            .replace('ة', 'ه')
            .replace('ى', 'ي')
            .replace(PUNCTUATION_REGEX, " ")
            .replace(WHITESPACE_REGEX, " ")
            .trim()
    }

    fun isUnknownOrBlank(raw: String): Boolean {
        val normalized = normalize(raw)
        if (normalized.isEmpty()) return true
        val cleaned = normalized
            .split(" ")
            .filter { it.isNotEmpty() && it != VoiceLocaleConfig.UNKNOWN_GRAMMAR_TOKEN }
        return cleaned.isEmpty()
    }

    fun isWakeWord(raw: String): Boolean {
        if (isUnknownOrBlank(raw)) return false
        val normalized = stripUnknownTokens(normalize(raw))
        val target = normalize(localeConfig.wakePhrase)
        if (target.isEmpty()) return false
        return normalized == target || containsPhrase(normalized, target)
    }

    /**
     * Classifies speech during UC-02 Destination Entry.
     * Supports Cancel/Stop (UC-02 Alt 4b), Repeat, or free-form Destination text.
     */
    fun classifyDestinationUtterance(raw: String): VoiceCommand? {
        if (isUnknownOrBlank(raw)) return null
        val normalized = stripUnknownTokens(normalize(raw))
        if (normalized.isEmpty()) return null

        if (matchesExactKeywordSet(normalized, localeConfig.stopNavigationKeywords)) {
            return VoiceCommand.StopNavigation
        }
        if (matchesExactKeywordSet(normalized, localeConfig.cancelKeywords)) {
            return VoiceCommand.Cancel
        }
        if (matchesExactKeywordSet(normalized, localeConfig.repeatKeywords)) {
            return VoiceCommand.Repeat
        }

        val cleanedOriginal = extractVoskText(raw)
            .replace(VoiceLocaleConfig.UNKNOWN_GRAMMAR_TOKEN, "")
            .replace(WHITESPACE_REGEX, " ")
            .trim()
        if (cleanedOriginal.isEmpty()) return null
        return VoiceCommand.Destination(cleanedOriginal)
    }

    /**
     * Classifies speech during UC-03 Verbal Confirmation ("Yes" / "No" / "Cancel" / "Repeat").
     */
    fun classifyConfirmation(raw: String): VoiceCommand? {
        if (isUnknownOrBlank(raw)) return null
        val normalized = stripUnknownTokens(normalize(raw))
        if (normalized.isEmpty()) return null

        if (matchesPhraseOrToken(normalized, localeConfig.stopNavigationKeywords)) {
            return VoiceCommand.StopNavigation
        }
        if (matchesPhraseOrToken(normalized, localeConfig.cancelKeywords)) {
            return VoiceCommand.Cancel
        }
        if (matchesPhraseOrToken(normalized, localeConfig.repeatKeywords)) {
            return VoiceCommand.Repeat
        }

        val hasConfirm = matchesPhraseOrToken(normalized, localeConfig.confirmKeywords)
        val hasReject = matchesPhraseOrToken(normalized, localeConfig.rejectKeywords)
        if (hasConfirm && !hasReject) {
            return VoiceCommand.Confirm
        }
        if (hasReject && !hasConfirm) {
            return VoiceCommand.Reject
        }
        return null
    }

    /**
     * Classifies commands during an Active Session (FR-14, UC-09).
     */
    fun classifyActiveSessionCommand(raw: String): VoiceCommand? {
        if (isUnknownOrBlank(raw)) return null
        val normalized = stripUnknownTokens(normalize(raw))
        if (normalized.isEmpty()) return null

        if (matchesPhraseOrToken(normalized, localeConfig.stopNavigationKeywords)) {
            return VoiceCommand.StopNavigation
        }
        if (matchesPhraseOrToken(normalized, localeConfig.cancelKeywords)) {
            return VoiceCommand.Cancel
        }
        if (matchesPhraseOrToken(normalized, localeConfig.retryKeywords)) {
            return VoiceCommand.Retry
        }
        if (matchesPhraseOrToken(normalized, localeConfig.repeatKeywords)) {
            return VoiceCommand.Repeat
        }
        return null
    }

    /**
     * Classifies recovery commands during UC-01 Exc 3a ("Retry" or "Exit").
     */
    fun classifyFaultRecovery(raw: String): VoiceCommand? {
        if (isUnknownOrBlank(raw)) return null
        val normalized = stripUnknownTokens(normalize(raw))
        if (normalized.isEmpty()) return null

        if (matchesPhraseOrToken(normalized, localeConfig.retryKeywords)) {
            return VoiceCommand.Retry
        }
        if (matchesPhraseOrToken(normalized, localeConfig.exitKeywords) ||
            matchesPhraseOrToken(normalized, localeConfig.cancelKeywords)
        ) {
            return VoiceCommand.Exit
        }
        return null
    }

    private fun stripUnknownTokens(normalized: String): String {
        return normalized
            .split(" ")
            .filter { it.isNotEmpty() && it != VoiceLocaleConfig.UNKNOWN_GRAMMAR_TOKEN }
            .joinToString(" ")
    }

    private fun matchesExactKeywordSet(normalized: String, keywords: Set<String>): Boolean {
        return keywords.any { kw -> normalize(kw) == normalized }
    }

    private fun matchesPhraseOrToken(normalized: String, keywords: Set<String>): Boolean {
        val tokens = normalized.split(" ").filter { it.isNotEmpty() }.toSet()
        return keywords.any { kw ->
            val normKw = normalize(kw)
            if (normKw.isEmpty()) {
                false
            } else if (normKw.contains(" ")) {
                containsPhrase(normalized, normKw)
            } else {
                normKw in tokens
            }
        }
    }

    private fun containsPhrase(haystack: String, phrase: String): Boolean {
        if (haystack == phrase) return true
        return " $haystack ".contains(" $phrase ")
    }

    companion object {
        private val VOSK_TEXT_REGEX = Regex("\"text\"\\s*:\\s*\"([^\"]*)\"")
        private val VOSK_PARTIAL_REGEX = Regex("\"partial\"\\s*:\\s*\"([^\"]*)\"")
        private val ARABIC_DIACRITICS_AND_TATWEEL_REGEX = Regex("[\\u064B-\\u065F\\u0670\\u0640]")
        private val ARABIC_ALEF_VARIANTS_REGEX = Regex("[أإآ]")
        private val PUNCTUATION_REGEX = Regex("[^\\p{L}\\p{N}\\s\\[\\]]")
        private val WHITESPACE_REGEX = Regex("\\s+")
    }
}
