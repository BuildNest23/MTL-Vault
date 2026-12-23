package com.example.data.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.data.model.ReaderSettings
import com.example.tts.gemini.GeminiVoices
import com.example.ui.theme.AppAppearance
import com.example.ui.theme.AppFontPreset
import com.example.ui.theme.AppThemeMode
import com.example.ui.theme.LightPalette
import com.example.ui.theme.MattePalette
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.io.IOException

val Context.dataStore: DataStore<Preferences> by preferencesDataStore(
    name = "mtl_vault_settings",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() }
)

class SettingsDataStore(private val context: Context) {

    private object PreferencesKeys {
        val THEME = stringPreferencesKey("reader_theme")
        val FONT_SIZE = intPreferencesKey("font_size")
        val LINE_HEIGHT = floatPreferencesKey("line_height")
        val FONT_FAMILY = stringPreferencesKey("font_family")
        val MAX_WIDTH = intPreferencesKey("max_width")
        val TTS_RATE = floatPreferencesKey("tts_rate")
        val TTS_PITCH = floatPreferencesKey("tts_pitch")
        val TTS_VOICE = stringPreferencesKey("tts_voice")
        val TTS_ENGINE = stringPreferencesKey("tts_engine")
        val PHONE_ENGINE = stringPreferencesKey("phone_engine")
        val EDGE_VOICE = stringPreferencesKey("edge_voice")
        val API_TYPE = stringPreferencesKey("api_type")
        val API_URL = stringPreferencesKey("api_url")
        val API_KEY = stringPreferencesKey("api_key")
        val API_MODEL = stringPreferencesKey("api_model")
        val API_VOICE = stringPreferencesKey("api_voice")
        val OPENAI_API_KEY = stringPreferencesKey("openai_api_key")
        val OPENAI_API_MODEL = stringPreferencesKey("openai_api_model")
        val OPENAI_API_VOICE = stringPreferencesKey("openai_api_voice")
        val GEMINI_API_KEY = stringPreferencesKey("gemini_api_key")
        val GEMINI_API_MODEL = stringPreferencesKey("gemini_api_model")
        val GEMINI_API_VOICE = stringPreferencesKey("gemini_api_voice")
        val EDGE_WIFI_ONLY = booleanPreferencesKey("edge_wifi_only")
        val CONTINUE_READING = booleanPreferencesKey("continue_reading")
        val REPLACEMENTS_ENABLED = booleanPreferencesKey("replacements_enabled")
        val DETAILED_LOGGING = booleanPreferencesKey("detailed_logging")
        val SPLIT_LONG_PARAGRAPHS = stringPreferencesKey("split_long_paragraphs")
        val READER_WARMTH = floatPreferencesKey("reader_warmth")
        val TTS_SPOTLIGHT = booleanPreferencesKey("tts_spotlight")
        val HIDE_READ_CHAPTERS = booleanPreferencesKey("hide_read_chapters")
        val DYNAMIC_COLOR = booleanPreferencesKey("dynamic_color")
        val LIBRARY_GRID_COLUMNS = intPreferencesKey("library_grid_columns")
        val APP_THEME_MODE = stringPreferencesKey("app_theme_mode")
        val APP_MATTE_PALETTE = stringPreferencesKey("app_matte_palette")
        val APP_LIGHT_PALETTE = stringPreferencesKey("app_light_palette")
        val APP_FONT_PRESET = stringPreferencesKey("app_font_preset")
    }

    val settingsFlow: Flow<ReaderSettings> = context.dataStore.data
        .catch { exception ->
            if (exception is IOException) {
                emit(emptyPreferences())
            } else {
                throw exception
            }
        }
        .map { preferences ->
            val rawEngine = preferences[PreferencesKeys.TTS_ENGINE] ?: ""
            val storedApiType = preferences[PreferencesKeys.API_TYPE]
            val effectiveType = when {
                storedApiType == "gemini" -> "gemini"
                storedApiType == "openai" -> "openai"
                rawEngine == "gemini" -> "gemini"
                else -> "openai"
            }
            val legacyKey = preferences[PreferencesKeys.API_KEY] ?: ""
            val legacyModel = preferences[PreferencesKeys.API_MODEL] ?: ""
            val legacyVoice = preferences[PreferencesKeys.API_VOICE] ?: ""

            val openaiKey = preferences[PreferencesKeys.OPENAI_API_KEY]
                ?: if (effectiveType == "openai") legacyKey else ""
            val openaiModel = preferences[PreferencesKeys.OPENAI_API_MODEL]
                ?: if (effectiveType == "openai") legacyModel else ""
            val openaiVoice = preferences[PreferencesKeys.OPENAI_API_VOICE]
                ?: if (effectiveType == "openai") legacyVoice else ""

            val geminiKey = preferences[PreferencesKeys.GEMINI_API_KEY]
                ?: if (effectiveType == "gemini") legacyKey else ""
            val rawGeminiModel = preferences[PreferencesKeys.GEMINI_API_MODEL]
                ?: if (effectiveType == "gemini") legacyModel else ""
            val geminiModel = if (rawGeminiModel.isBlank()) "" else GeminiVoices.normalizeModel(rawGeminiModel)
            val geminiVoice = preferences[PreferencesKeys.GEMINI_API_VOICE]
                ?: if (effectiveType == "gemini") legacyVoice else ""

            val activeKey = if (effectiveType == "gemini") geminiKey else openaiKey
            val activeModel = if (effectiveType == "gemini") geminiModel else openaiModel
            val activeVoice = if (effectiveType == "gemini") geminiVoice else openaiVoice

            ReaderSettings(
                theme = preferences[PreferencesKeys.THEME] ?: "light",
                fontSize = preferences[PreferencesKeys.FONT_SIZE] ?: 18,
                lineHeight = preferences[PreferencesKeys.LINE_HEIGHT] ?: 1.75f,
                fontFamily = preferences[PreferencesKeys.FONT_FAMILY] ?: "serif",
                maxWidth = preferences[PreferencesKeys.MAX_WIDTH] ?: 720,
                ttsRate = preferences[PreferencesKeys.TTS_RATE] ?: 1.0f,
                ttsPitch = preferences[PreferencesKeys.TTS_PITCH] ?: 1.0f,
                ttsVoice = preferences[PreferencesKeys.TTS_VOICE] ?: "",
                ttsEngine = if (rawEngine == "gemini") "api" else rawEngine,
                phoneEngine = preferences[PreferencesKeys.PHONE_ENGINE] ?: "",
                edgeVoice = preferences[PreferencesKeys.EDGE_VOICE] ?: "",
                apiType = effectiveType,
                apiUrl = preferences[PreferencesKeys.API_URL] ?: "",
                apiKey = activeKey,
                apiModel = activeModel,
                apiVoice = activeVoice,
                openaiApiKey = openaiKey,
                openaiModel = openaiModel,
                openaiVoice = openaiVoice,
                geminiApiKey = geminiKey,
                geminiModel = geminiModel,
                geminiVoice = geminiVoice,
                edgeWifiOnly = preferences[PreferencesKeys.EDGE_WIFI_ONLY] ?: false,
                continueReading = preferences[PreferencesKeys.CONTINUE_READING] ?: true,
                replacementsEnabled = preferences[PreferencesKeys.REPLACEMENTS_ENABLED] ?: true,
                detailedLogging = preferences[PreferencesKeys.DETAILED_LOGGING] ?: false,
                splitLongParagraphs = preferences[PreferencesKeys.SPLIT_LONG_PARAGRAPHS] ?: "medium",
                readerWarmth = (preferences[PreferencesKeys.READER_WARMTH] ?: 0f).coerceIn(0f, 0.30f),
                ttsSpotlight = preferences[PreferencesKeys.TTS_SPOTLIGHT] ?: true
            )
        }
        .distinctUntilChanged()

    val hideReadChaptersFlow: Flow<Boolean> = context.dataStore.data
        .catch { exception ->
            if (exception is IOException) {
                emit(emptyPreferences())
            } else {
                throw exception
            }
        }
        .map { preferences ->
            preferences[PreferencesKeys.HIDE_READ_CHAPTERS] ?: false
        }
        .distinctUntilChanged()

    val dynamicColorFlow: Flow<Boolean> = context.dataStore.data
        .catch { exception ->
            if (exception is IOException) {
                emit(emptyPreferences())
            } else {
                throw exception
            }
        }
        .map { preferences ->
            preferences[PreferencesKeys.DYNAMIC_COLOR] ?: false
        }
        .distinctUntilChanged()

    val libraryGridColumnsFlow: Flow<Int> = context.dataStore.data
        .catch { exception ->
            if (exception is IOException) {
                emit(emptyPreferences())
            } else {
                throw exception
            }
        }
        .map { preferences ->
            (preferences[PreferencesKeys.LIBRARY_GRID_COLUMNS] ?: 2).coerceIn(2, 3)
        }
        .distinctUntilChanged()

    val appAppearanceFlow: Flow<AppAppearance> = context.dataStore.data
        .catch { exception ->
            if (exception is IOException) {
                emit(emptyPreferences())
            } else {
                throw exception
            }
        }
        .map { preferences ->
            AppAppearance(
                themeMode = AppThemeMode.fromKey(preferences[PreferencesKeys.APP_THEME_MODE]),
                mattePalette = MattePalette.fromKey(preferences[PreferencesKeys.APP_MATTE_PALETTE]),
                fontPreset = AppFontPreset.fromKey(preferences[PreferencesKeys.APP_FONT_PRESET]),
                dynamicColor = preferences[PreferencesKeys.DYNAMIC_COLOR] ?: false,
                lightPalette = LightPalette.fromKey(preferences[PreferencesKeys.APP_LIGHT_PALETTE])
            )
        }
        .distinctUntilChanged()

    suspend fun updateDynamicColor(enabled: Boolean) {
        context.dataStore.edit { it[PreferencesKeys.DYNAMIC_COLOR] = enabled }
    }

    suspend fun updateAppThemeMode(mode: AppThemeMode) {
        context.dataStore.edit { it[PreferencesKeys.APP_THEME_MODE] = mode.key }
    }

    suspend fun updateMattePalette(palette: MattePalette) {
        context.dataStore.edit { prefs ->
            prefs[PreferencesKeys.APP_MATTE_PALETTE] = palette.key
            // Turning off Material You lets the chosen matte palette take effect immediately
            prefs[PreferencesKeys.DYNAMIC_COLOR] = false
            // If the user explicitly forced Light mode, switch to Matte Dark so their choice is visible right away
            if (prefs[PreferencesKeys.APP_THEME_MODE] == AppThemeMode.LIGHT.key) {
                prefs[PreferencesKeys.APP_THEME_MODE] = AppThemeMode.DARK.key
            }
        }
    }

    suspend fun updateLightPalette(palette: LightPalette) {
        context.dataStore.edit { prefs ->
            prefs[PreferencesKeys.APP_LIGHT_PALETTE] = palette.key
            // Turning off Material You lets the chosen daylight palette take effect immediately
            prefs[PreferencesKeys.DYNAMIC_COLOR] = false
            // If the user explicitly forced Dark mode, switch to Light so their choice is visible right away
            if (prefs[PreferencesKeys.APP_THEME_MODE] == AppThemeMode.DARK.key) {
                prefs[PreferencesKeys.APP_THEME_MODE] = AppThemeMode.LIGHT.key
            }
        }
    }

    suspend fun updateAppFontPreset(preset: AppFontPreset) {
        context.dataStore.edit { it[PreferencesKeys.APP_FONT_PRESET] = preset.key }
    }

    suspend fun updateLibraryGridColumns(columns: Int) {
        context.dataStore.edit { it[PreferencesKeys.LIBRARY_GRID_COLUMNS] = columns.coerceIn(2, 3) }
    }

    suspend fun updateTheme(theme: String) {
        context.dataStore.edit { it[PreferencesKeys.THEME] = theme }
    }

    suspend fun updateFontSize(size: Int) {
        context.dataStore.edit { it[PreferencesKeys.FONT_SIZE] = size.coerceIn(10, 48) }
    }

    suspend fun updateLineHeight(lineHeight: Float) {
        val safe = if (lineHeight.isFinite()) lineHeight.coerceIn(1.0f, 3.0f) else 1.75f
        context.dataStore.edit { it[PreferencesKeys.LINE_HEIGHT] = safe }
    }

    suspend fun updateFontFamily(fontFamily: String) {
        context.dataStore.edit { it[PreferencesKeys.FONT_FAMILY] = fontFamily }
    }

    suspend fun updateMaxWidth(maxWidth: Int) {
        context.dataStore.edit { it[PreferencesKeys.MAX_WIDTH] = maxWidth.coerceIn(400, 1600) }
    }

    suspend fun updateReaderWarmth(warmth: Float) {
        val safe = if (warmth.isFinite()) warmth.coerceIn(0f, 0.30f) else 0f
        context.dataStore.edit { it[PreferencesKeys.READER_WARMTH] = safe }
    }

    suspend fun updateTtsSpotlight(enabled: Boolean) {
        context.dataStore.edit { it[PreferencesKeys.TTS_SPOTLIGHT] = enabled }
    }

    suspend fun updateSplitLongParagraphs(enabled: Boolean) {
        context.dataStore.edit {
            it[PreferencesKeys.SPLIT_LONG_PARAGRAPHS] = if (enabled) "medium" else "off"
        }
    }

    suspend fun updateSplitLongParagraphs(mode: String) {
        val normalized = mode.trim().lowercase().let {
            if (it in setOf("off", "short", "medium", "long")) it else "medium"
        }
        context.dataStore.edit {
            it[PreferencesKeys.SPLIT_LONG_PARAGRAPHS] = normalized
        }
    }

    suspend fun restoreAppAppearance(
        appearance: AppAppearance,
        libraryGridColumns: Int?,
        hideReadChapters: Boolean?
    ) {
        context.dataStore.edit { prefs ->
            prefs[PreferencesKeys.APP_THEME_MODE] = appearance.themeMode.key
            prefs[PreferencesKeys.APP_MATTE_PALETTE] = appearance.mattePalette.key
            prefs[PreferencesKeys.APP_LIGHT_PALETTE] = appearance.lightPalette.key
            prefs[PreferencesKeys.APP_FONT_PRESET] = appearance.fontPreset.key
            prefs[PreferencesKeys.DYNAMIC_COLOR] = appearance.dynamicColor
            if (libraryGridColumns != null) {
                prefs[PreferencesKeys.LIBRARY_GRID_COLUMNS] = libraryGridColumns.coerceIn(2, 3)
            }
            if (hideReadChapters != null) {
                prefs[PreferencesKeys.HIDE_READ_CHAPTERS] = hideReadChapters
            }
        }
    }

    suspend fun updateTtsRate(rate: Float) {
        val safe = if (rate.isFinite()) rate.coerceIn(0.25f, 4.0f) else 1.0f
        context.dataStore.edit { it[PreferencesKeys.TTS_RATE] = safe }
    }

    suspend fun updateTtsPitch(pitch: Float) {
        val safe = if (pitch.isFinite()) pitch.coerceIn(0.25f, 2.5f) else 1.0f
        context.dataStore.edit { it[PreferencesKeys.TTS_PITCH] = safe }
    }

    suspend fun updateTtsVoice(voice: String) {
        context.dataStore.edit { it[PreferencesKeys.TTS_VOICE] = voice }
    }

    suspend fun updateTtsEngine(engine: String) {
        context.dataStore.edit { prefs ->
            if (engine == "gemini") {
                migrateLegacyApiKeys(prefs)
                prefs[PreferencesKeys.TTS_ENGINE] = "api"
                prefs[PreferencesKeys.API_TYPE] = "gemini"
            } else {
                prefs[PreferencesKeys.TTS_ENGINE] = engine
            }
        }
    }

    suspend fun updatePhoneEngine(packageName: String) {
        context.dataStore.edit {
            it[PreferencesKeys.PHONE_ENGINE] = packageName
            // A voice name belongs to one engine, so forget the old one
            it[PreferencesKeys.TTS_VOICE] = ""
        }
    }

    suspend fun updateEdgeVoice(voice: String) {
        context.dataStore.edit { it[PreferencesKeys.EDGE_VOICE] = voice }
    }

    suspend fun updateApiType(type: String) {
        val normalized = if (type == "gemini") "gemini" else "openai"
        context.dataStore.edit { prefs ->
            migrateLegacyApiKeys(prefs)
            prefs[PreferencesKeys.API_TYPE] = normalized
            if (prefs[PreferencesKeys.TTS_ENGINE] == "gemini") {
                prefs[PreferencesKeys.TTS_ENGINE] = "api"
            }
        }
    }

    suspend fun updateApiUrl(url: String) {
        context.dataStore.edit { it[PreferencesKeys.API_URL] = url.trim() }
    }

    suspend fun updateOpenAiApiKey(key: String) {
        context.dataStore.edit { it[PreferencesKeys.OPENAI_API_KEY] = key.trim() }
    }

    suspend fun updateOpenAiModel(model: String) {
        context.dataStore.edit { it[PreferencesKeys.OPENAI_API_MODEL] = model.trim() }
    }

    suspend fun updateOpenAiVoice(voice: String) {
        context.dataStore.edit { it[PreferencesKeys.OPENAI_API_VOICE] = voice.trim() }
    }

    suspend fun updateGeminiApiKey(key: String) {
        context.dataStore.edit { it[PreferencesKeys.GEMINI_API_KEY] = key.trim() }
    }

    suspend fun updateGeminiModel(model: String) {
        val trimmed = model.trim()
        context.dataStore.edit {
            it[PreferencesKeys.GEMINI_API_MODEL] = if (trimmed.isBlank()) "" else GeminiVoices.normalizeModel(trimmed)
        }
    }

    suspend fun updateGeminiVoice(voice: String) {
        context.dataStore.edit { it[PreferencesKeys.GEMINI_API_VOICE] = voice.trim() }
    }

    suspend fun updateApiKey(key: String) {
        val trimmed = key.trim()
        context.dataStore.edit { prefs ->
            if (isGeminiSelected(prefs)) {
                prefs[PreferencesKeys.GEMINI_API_KEY] = trimmed
            } else {
                prefs[PreferencesKeys.OPENAI_API_KEY] = trimmed
            }
        }
    }

    suspend fun updateApiModel(model: String) {
        val trimmed = model.trim()
        context.dataStore.edit { prefs ->
            if (isGeminiSelected(prefs)) {
                prefs[PreferencesKeys.GEMINI_API_MODEL] = if (trimmed.isBlank()) "" else GeminiVoices.normalizeModel(trimmed)
            } else {
                prefs[PreferencesKeys.OPENAI_API_MODEL] = trimmed
            }
        }
    }

    suspend fun updateApiVoice(voice: String) {
        val trimmed = voice.trim()
        context.dataStore.edit { prefs ->
            if (isGeminiSelected(prefs)) {
                prefs[PreferencesKeys.GEMINI_API_VOICE] = trimmed
            } else {
                prefs[PreferencesKeys.OPENAI_API_VOICE] = trimmed
            }
        }
    }

    private fun isGeminiSelected(prefs: Preferences): Boolean {
        val stored = prefs[PreferencesKeys.API_TYPE]
        return stored == "gemini" || (stored == null && prefs[PreferencesKeys.TTS_ENGINE] == "gemini")
    }

    /**
     * Moves any legacy shared API_KEY/API_MODEL/API_VOICE entries into the previously active
     * provider's dedicated keys and deletes the legacy entries so switching providers can never
     * leak one provider's key or settings to another.
     */
    private fun migrateLegacyApiKeys(prefs: MutablePreferences) {
        val hasLegacy = prefs.contains(PreferencesKeys.API_KEY) ||
            prefs.contains(PreferencesKeys.API_MODEL) ||
            prefs.contains(PreferencesKeys.API_VOICE)
        if (!hasLegacy) return

        val previouslyGemini = isGeminiSelected(prefs)
        val legacyKey = prefs[PreferencesKeys.API_KEY]
        val legacyModel = prefs[PreferencesKeys.API_MODEL]
        val legacyVoice = prefs[PreferencesKeys.API_VOICE]

        if (previouslyGemini) {
            if (legacyKey != null && !prefs.contains(PreferencesKeys.GEMINI_API_KEY)) {
                prefs[PreferencesKeys.GEMINI_API_KEY] = legacyKey
            }
            if (legacyModel != null && !prefs.contains(PreferencesKeys.GEMINI_API_MODEL)) {
                prefs[PreferencesKeys.GEMINI_API_MODEL] =
                    if (legacyModel.isBlank()) "" else GeminiVoices.normalizeModel(legacyModel)
            }
            if (legacyVoice != null && !prefs.contains(PreferencesKeys.GEMINI_API_VOICE)) {
                prefs[PreferencesKeys.GEMINI_API_VOICE] = legacyVoice
            }
        } else {
            if (legacyKey != null && !prefs.contains(PreferencesKeys.OPENAI_API_KEY)) {
                prefs[PreferencesKeys.OPENAI_API_KEY] = legacyKey
            }
            if (legacyModel != null && !prefs.contains(PreferencesKeys.OPENAI_API_MODEL)) {
                prefs[PreferencesKeys.OPENAI_API_MODEL] = legacyModel
            }
            if (legacyVoice != null && !prefs.contains(PreferencesKeys.OPENAI_API_VOICE)) {
                prefs[PreferencesKeys.OPENAI_API_VOICE] = legacyVoice
            }
        }

        prefs.remove(PreferencesKeys.API_KEY)
        prefs.remove(PreferencesKeys.API_MODEL)
        prefs.remove(PreferencesKeys.API_VOICE)
    }

    suspend fun updateEdgeWifiOnly(enabled: Boolean) {
        context.dataStore.edit { it[PreferencesKeys.EDGE_WIFI_ONLY] = enabled }
    }

    suspend fun updateContinueReading(enabled: Boolean) {
        context.dataStore.edit { it[PreferencesKeys.CONTINUE_READING] = enabled }
    }

    suspend fun updateReplacementsEnabled(enabled: Boolean) {
        com.example.replacement.ReplacementEngine.invalidateCache()
        context.dataStore.edit { it[PreferencesKeys.REPLACEMENTS_ENABLED] = enabled }
    }

    suspend fun updateDetailedLogging(enabled: Boolean) {
        context.dataStore.edit { it[PreferencesKeys.DETAILED_LOGGING] = enabled }
    }

    suspend fun updateHideReadChapters(hide: Boolean) {
        context.dataStore.edit { it[PreferencesKeys.HIDE_READ_CHAPTERS] = hide }
    }

    suspend fun saveAllSettings(settings: ReaderSettings) {
        val safeFontSize = settings.fontSize.coerceIn(10, 48)
        val safeLineHeight = if (settings.lineHeight.isFinite()) settings.lineHeight.coerceIn(1.0f, 3.0f) else 1.75f
        val safeMaxWidth = settings.maxWidth.coerceIn(400, 1600)
        val safeTtsRate = if (settings.ttsRate.isFinite()) settings.ttsRate.coerceIn(0.25f, 4.0f) else 1.0f
        val safeTtsPitch = if (settings.ttsPitch.isFinite()) settings.ttsPitch.coerceIn(0.25f, 2.5f) else 1.0f
        val safeWarmth = if (settings.readerWarmth.isFinite()) settings.readerWarmth.coerceIn(0f, 0.30f) else 0f
        val normalizedEngine = if (settings.ttsEngine == "gemini") "api" else settings.ttsEngine
        val normalizedApiType = if (settings.ttsEngine == "gemini" || settings.apiType == "gemini") "gemini" else "openai"
        val rawGeminiModel = settings.geminiModel.trim()
        val normalizedGeminiModel = if (rawGeminiModel.isBlank()) "" else GeminiVoices.normalizeModel(rawGeminiModel)

        context.dataStore.edit { prefs ->
            migrateLegacyApiKeys(prefs)
            prefs[PreferencesKeys.THEME] = settings.theme
            prefs[PreferencesKeys.FONT_SIZE] = safeFontSize
            prefs[PreferencesKeys.LINE_HEIGHT] = safeLineHeight
            prefs[PreferencesKeys.FONT_FAMILY] = settings.fontFamily
            prefs[PreferencesKeys.MAX_WIDTH] = safeMaxWidth
            prefs[PreferencesKeys.TTS_RATE] = safeTtsRate
            prefs[PreferencesKeys.TTS_PITCH] = safeTtsPitch
            prefs[PreferencesKeys.TTS_VOICE] = settings.ttsVoice
            prefs[PreferencesKeys.TTS_ENGINE] = normalizedEngine
            prefs[PreferencesKeys.PHONE_ENGINE] = settings.phoneEngine
            prefs[PreferencesKeys.EDGE_VOICE] = settings.edgeVoice
            prefs[PreferencesKeys.API_TYPE] = normalizedApiType
            prefs[PreferencesKeys.API_URL] = settings.apiUrl.trim()
            prefs[PreferencesKeys.OPENAI_API_MODEL] = settings.openaiModel.trim()
            prefs[PreferencesKeys.OPENAI_API_VOICE] = settings.openaiVoice.trim()
            prefs[PreferencesKeys.GEMINI_API_MODEL] = normalizedGeminiModel
            prefs[PreferencesKeys.GEMINI_API_VOICE] = settings.geminiVoice.trim()
            prefs[PreferencesKeys.EDGE_WIFI_ONLY] = settings.edgeWifiOnly
            prefs[PreferencesKeys.CONTINUE_READING] = settings.continueReading
            prefs[PreferencesKeys.REPLACEMENTS_ENABLED] = settings.replacementsEnabled
            prefs[PreferencesKeys.DETAILED_LOGGING] = settings.detailedLogging
            prefs[PreferencesKeys.SPLIT_LONG_PARAGRAPHS] = settings.splitLongParagraphs
            prefs[PreferencesKeys.READER_WARMTH] = safeWarmth
            prefs[PreferencesKeys.TTS_SPOTLIGHT] = settings.ttsSpotlight
        }
    }
}
