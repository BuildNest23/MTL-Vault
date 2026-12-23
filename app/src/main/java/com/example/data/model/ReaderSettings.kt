package com.example.data.model

enum class ParagraphSplitMode(val maxChars: Int, val label: String) {
    OFF(Int.MAX_VALUE, "Off"),
    SHORT(250, "Short"),
    MEDIUM(450, "Medium"),
    LONG(700, "Long");

    companion object {
        fun fromString(value: String?): ParagraphSplitMode {
            return entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: MEDIUM
        }
    }
}

data class ReaderSettings(
    val theme: String = "light", // "light", "sage", "mist", "eink", "sepia", "dark", "amber", "night"
    val fontSize: Int = 18,
    val lineHeight: Float = 1.75f,
    val fontFamily: String = "serif", // "serif" or "sans"
    val maxWidth: Int = 720,
    val ttsRate: Float = 1.0f,
    val ttsPitch: Float = 1.0f,
    val ttsVoice: String = "",
    val ttsEngine: String = "", // "" = phone voice, "edge" = Edge neural voices, "api" = online voice API
    val apiType: String = "openai", // "openai" (Kokoro and other OpenAI-style servers) or "gemini"
    val apiUrl: String = "", // server address for "openai", e.g. http://192.168.1.50:8880
    val apiKey: String = "", // active provider's key (kept for compatibility; never saved in backups)
    val apiModel: String = "", // active provider's model
    val apiVoice: String = "", // active provider's narrator voice; "" = the API's default
    val openaiApiKey: String = "", // optional for home servers; never saved in backups
    val openaiModel: String = "", // "" = kokoro
    val openaiVoice: String = "", // narrator voice for OpenAI-compatible servers
    val geminiApiKey: String = "", // Gemini API key; never saved in backups
    val geminiModel: String = "", // "" = gemini-2.5-flash-preview-tts
    val geminiVoice: String = "", // narrator voice for Gemini
    val phoneEngine: String = "", // package of the phone speech engine to use ("" = the system default)
    val edgeVoice: String = "",
    val edgeWifiOnly: Boolean = false, // download the whole chapter ahead only on Wi-Fi / unmetered networks
    val continueReading: Boolean = true,
    val replacementsEnabled: Boolean = true,
    val detailedLogging: Boolean = false,
    val splitLongParagraphs: String = "medium", // "off", "short", "medium", "long"
    val readerWarmth: Float = 0f, // 0f..0.30f subtle warm amber eye-comfort tint over reader
    val ttsSpotlight: Boolean = true // gently dim inactive paragraphs while TTS speaks
) {
    /** True when the online voice API engine is selected (including legacy "gemini" value). */
    val isApiEngine: Boolean
        get() = ttsEngine == "api" || ttsEngine == "gemini"

    /** Normalized online API provider: "gemini" or "openai". */
    val effectiveApiType: String
        get() = if (ttsEngine == "gemini" || apiType == "gemini") "gemini" else "openai"

    fun activeApiKey(): String = if (effectiveApiType == "gemini") {
        geminiApiKey.ifBlank { if (apiType == "gemini" || ttsEngine == "gemini") apiKey else "" }
    } else {
        openaiApiKey.ifBlank { if (apiType != "gemini") apiKey else "" }
    }

    fun activeApiModel(): String = if (effectiveApiType == "gemini") {
        geminiModel.ifBlank { if (apiType == "gemini" || ttsEngine == "gemini") apiModel else "" }
    } else {
        openaiModel.ifBlank { if (apiType != "gemini") apiModel else "" }
    }

    fun activeApiVoice(): String = if (effectiveApiType == "gemini") {
        geminiVoice.ifBlank { if (apiType == "gemini" || ttsEngine == "gemini") apiVoice else "" }
    } else {
        openaiVoice.ifBlank { if (apiType != "gemini") apiVoice else "" }
    }

    fun isActiveApiConfigured(): Boolean = if (effectiveApiType == "gemini") {
        activeApiKey().isNotBlank()
    } else {
        apiUrl.isNotBlank()
    }
}
