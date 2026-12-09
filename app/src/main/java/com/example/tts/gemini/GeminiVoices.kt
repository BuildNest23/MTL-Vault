package com.example.tts.gemini

/** A prebuilt Gemini voice: the name sent to the API and a short description of how it sounds. */
data class GeminiVoice(val name: String, val trait: String)

object GeminiVoices {
    const val DEFAULT = "Kore"

    const val MODEL_FLASH = "gemini-2.5-flash-preview-tts"
    const val MODEL_PRO = "gemini-2.5-pro-preview-tts"

    /** Supported selectable Gemini 2.5 TTS models in order. */
    val models: List<String> = listOf(MODEL_FLASH, MODEL_PRO)

    /** Normalizes blank or legacy/invalid model names (such as old gemini-3.8-* values) to a valid model. */
    fun normalizeModel(model: String?): String {
        val trimmed = model?.trim().orEmpty()
        return when (trimmed) {
            MODEL_PRO -> MODEL_PRO
            MODEL_FLASH -> MODEL_FLASH
            else -> MODEL_FLASH
        }
    }

    /** Google's prebuilt voice names. */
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
        val clean = name.substringBefore(STYLE_SEPARATOR).ifBlank { DEFAULT }
        val v = all.firstOrNull { it.name == clean } ?: return clean
        return v.name + " (" + v.trait + ")"
    }

    fun modelLabel(model: String): String =
        if (normalizeModel(model) == MODEL_PRO) "Gemini 2.5 Pro (studio quality)"
        else "Gemini 2.5 Flash (fast, low cost)"

    /** The voice id used inside the app can carry a delivery style: "Kore~quiet and inward...". */
    const val STYLE_SEPARATOR = '~'
    const val THOUGHT_STYLE = "quiet, soft, and inward, as if thinking to oneself"
}
