package com.example.tts.gemini

/** A prebuilt Gemini voice: the name sent to the API and a short description of how it sounds. */
data class GeminiVoice(val name: String, val trait: String)

object GeminiVoices {
    const val DEFAULT = "Kore"

    const val MODEL_FLASH = "gemini-3.8-flash-tts"
    const val MODEL_FLASH_LITE = "gemini-3.8-flash-lite-tts"

    /** Google's prebuilt voice names. Add more here if Google adds some. */
    val all: List<GeminiVoice> = listOf(
        GeminiVoice("Kore", "firm"),
        GeminiVoice("Puck", "upbeat"),
        GeminiVoice("Charon", "informative"),
        GeminiVoice("Fenrir", "excitable"),
        GeminiVoice("Leda", "youthful"),
        GeminiVoice("Orus", "firm"),
        GeminiVoice("Aoede", "breezy"),
        GeminiVoice("Callirrhoe", "easy-going"),
        GeminiVoice("Autonoe", "bright"),
        GeminiVoice("Enceladus", "breathy"),
        GeminiVoice("Iapetus", "clear"),
        GeminiVoice("Umbriel", "easy-going"),
        GeminiVoice("Algieba", "smooth"),
        GeminiVoice("Despina", "smooth"),
        GeminiVoice("Erinome", "clear"),
        GeminiVoice("Algenib", "gravelly"),
        GeminiVoice("Rasalgethi", "informative"),
        GeminiVoice("Laomedeia", "upbeat"),
        GeminiVoice("Achernar", "soft"),
        GeminiVoice("Alnilam", "firm"),
        GeminiVoice("Schedar", "even"),
        GeminiVoice("Gacrux", "mature"),
        GeminiVoice("Pulcherrima", "forward"),
        GeminiVoice("Achird", "friendly"),
        GeminiVoice("Zubenelgenubi", "casual"),
        GeminiVoice("Vindemiatrix", "gentle"),
        GeminiVoice("Sadachbia", "lively"),
        GeminiVoice("Sadaltager", "knowledgeable"),
        GeminiVoice("Sulafat", "warm"),
        GeminiVoice("Zephyr", "bright")
    )

    fun labelFor(name: String): String {
        val n = name.ifBlank { DEFAULT }
        val v = all.firstOrNull { it.name == n } ?: return n
        return v.name + " (" + v.trait + ")"
    }

    fun modelLabel(model: String): String =
        if (model == MODEL_FLASH_LITE) "Flash-Lite (cheaper, faster)" else "Flash (best quality)"

    /** The voice id used inside the app can carry a delivery style: "Kore~whispering". */
    const val STYLE_SEPARATOR = '~'
    const val THOUGHT_STYLE = "quiet and inward, as if thinking to oneself"
}
