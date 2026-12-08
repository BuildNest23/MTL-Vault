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
    val theme: String = "light", // "light", "sepia", "dark", "night"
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
    val apiKey: String = "", // optional for home servers; never saved in backups
    val apiModel: String = "", // "" = kokoro (openai) / gemini-3.8-flash-tts (gemini)
    val apiVoice: String = "", // narrator voice; "" = the API's default
    val phoneEngine: String = "", // package of the phone speech engine to use ("" = the system default)
    val edgeVoice: String = "",
    val edgeWifiOnly: Boolean = false, // download the whole chapter ahead only on Wi-Fi / unmetered networks
    val continueReading: Boolean = true,
    val replacementsEnabled: Boolean = true,
    val detailedLogging: Boolean = false,
    val splitLongParagraphs: String = "medium" // "off", "short", "medium", "long"
)
