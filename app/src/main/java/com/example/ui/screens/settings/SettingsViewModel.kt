package com.example.ui.screens.settings

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.model.ReaderSettings
import com.example.data.preferences.SettingsDataStore
import com.example.data.repository.AudioRepository
import com.example.data.repository.NovelRepository
import com.example.ui.theme.AppAppearance
import com.example.ui.theme.AppFontPreset
import com.example.ui.theme.AppThemeMode
import com.example.ui.theme.MattePalette
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import com.example.data.CoverStorage
import com.example.tts.TtsManager
import com.example.tts.VoiceCastStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

import com.example.logging.AppLogger

sealed class SettingsEvent {
    data class ShowToast(val message: String) : SettingsEvent()
}

data class ApiTestStatus(
    val testing: Boolean = false,
    val success: Boolean? = null,
    val message: String? = null
)

class SettingsViewModel(
    private val repository: NovelRepository,
    private val settingsDataStore: SettingsDataStore,
    private val ttsManager: TtsManager? = null,
    private val audioRepository: AudioRepository? = null
) : ViewModel() {

    val settings: StateFlow<ReaderSettings> = settingsDataStore.settingsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), ReaderSettings())

    val dynamicColor: StateFlow<Boolean> = settingsDataStore.dynamicColorFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val appAppearance: StateFlow<AppAppearance> = settingsDataStore.appAppearanceFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), AppAppearance())

    fun updateDynamicColor(enabled: Boolean) {
        viewModelScope.launch {
            settingsDataStore.updateDynamicColor(enabled)
        }
    }

    fun updateAppThemeMode(mode: AppThemeMode) {
        viewModelScope.launch {
            settingsDataStore.updateAppThemeMode(mode)
        }
    }

    fun updateMattePalette(palette: MattePalette) {
        viewModelScope.launch {
            settingsDataStore.updateMattePalette(palette)
        }
    }

    fun updateAppFontPreset(preset: AppFontPreset) {
        viewModelScope.launch {
            settingsDataStore.updateAppFontPreset(preset)
        }
    }

    private val _logSizeText = MutableStateFlow("0 KB")
    val logSizeText: StateFlow<String> = _logSizeText.asStateFlow()

    private val _apiTestStatus = MutableStateFlow(ApiTestStatus())
    val apiTestStatus: StateFlow<ApiTestStatus> = _apiTestStatus.asStateFlow()

    private val _events = MutableSharedFlow<SettingsEvent>()
    val events: SharedFlow<SettingsEvent> = _events.asSharedFlow()

    fun refreshLogSize(context: Context) {
        val appContext = context.applicationContext
        viewModelScope.launch {
            _logSizeText.value = withContext(Dispatchers.IO) {
                AppLogger.getFormattedLogSize(appContext)
            }
        }
    }

    fun updateTheme(theme: String) {
        viewModelScope.launch {
            settingsDataStore.updateTheme(theme)
        }
    }

    fun updateFontSize(size: Int) {
        viewModelScope.launch {
            settingsDataStore.updateFontSize(size)
        }
    }

    fun updateFontFamily(family: String) {
        viewModelScope.launch {
            settingsDataStore.updateFontFamily(family)
        }
    }

    fun updateTtsRate(rate: Float) {
        ttsManager?.setSpeechRate(rate)
        viewModelScope.launch {
            settingsDataStore.updateTtsRate(rate)
        }
    }

    fun updateTtsPitch(pitch: Float) {
        ttsManager?.setSpeechPitch(pitch)
        viewModelScope.launch {
            settingsDataStore.updateTtsPitch(pitch)
        }
    }

    /** Picks the phone speech engine (package name, "" = system default). Clears the old voice. */
    fun updatePhoneEngine(packageName: String) {
        viewModelScope.launch {
            settingsDataStore.updatePhoneEngine(packageName)
        }
    }

    fun phoneEngines(): List<TtsManager.PhoneEngineInfo> = ttsManager?.getPhoneEngines() ?: emptyList()

    fun phoneVoices(): List<TtsManager.PhoneVoiceInfo> = ttsManager?.getPhoneVoices() ?: emptyList()

    fun previewPhoneVoice() {
        ttsManager?.previewPhoneVoice("The quick brown fox jumps over the lazy dog. This is how I sound.")
    }

    fun updateTtsVoice(voice: String) {
        ttsManager?.setVoice(voice)
        viewModelScope.launch {
            settingsDataStore.updateTtsVoice(voice)
        }
    }

    /** [useEdge] true = Edge neural voices (online), false = the phone's own voice. */
    fun updateUseEdgeVoices(useEdge: Boolean) {
        viewModelScope.launch {
            settingsDataStore.updateTtsEngine(if (useEdge) "edge" else "")
        }
    }

    fun updateEdgeVoice(voice: String) {
        viewModelScope.launch {
            settingsDataStore.updateEdgeVoice(voice)
        }
    }

    /** Turns the online voice API on (engine "api") or off (back to the phone voice). */
    fun updateUseApiVoices(use: Boolean) {
        viewModelScope.launch {
            settingsDataStore.updateTtsEngine(if (use) "api" else "")
        }
    }

    fun updateApiType(type: String) {
        _apiTestStatus.value = ApiTestStatus()
        viewModelScope.launch { settingsDataStore.updateApiType(type) }
    }
    fun updateApiUrl(url: String) { viewModelScope.launch { settingsDataStore.updateApiUrl(url) } }
    fun updateApiKey(key: String) { viewModelScope.launch { settingsDataStore.updateApiKey(key) } }
    fun updateApiModel(model: String) { viewModelScope.launch { settingsDataStore.updateApiModel(model) } }
    fun updateApiVoice(voice: String) { viewModelScope.launch { settingsDataStore.updateApiVoice(voice) } }

    fun updateOpenAiApiKey(key: String) { viewModelScope.launch { settingsDataStore.updateOpenAiApiKey(key) } }
    fun updateOpenAiModel(model: String) { viewModelScope.launch { settingsDataStore.updateOpenAiModel(model) } }
    fun updateOpenAiVoice(voice: String) { viewModelScope.launch { settingsDataStore.updateOpenAiVoice(voice) } }
    fun updateGeminiApiKey(key: String) { viewModelScope.launch { settingsDataStore.updateGeminiApiKey(key) } }
    fun updateGeminiModel(model: String) { viewModelScope.launch { settingsDataStore.updateGeminiModel(model) } }
    fun updateGeminiVoice(voice: String) { viewModelScope.launch { settingsDataStore.updateGeminiVoice(voice) } }

    fun clearApiTestStatus() {
        _apiTestStatus.value = ApiTestStatus()
    }

    /** Voices the API offers (asks the server for OpenAI-style APIs). */
    suspend fun apiVoices(
        type: String = settings.value.effectiveApiType,
        urlOverride: String? = null,
        keyOverride: String? = null
    ): List<String> = ttsManager?.apiVoices(type, urlOverride, keyOverride) ?: emptyList()

    /** Tests the active Online Voice API provider, saving any unsaved edits and playing a short sample. */
    fun testApiConnection(
        type: String,
        url: String,
        key: String,
        model: String,
        voice: String
    ) {
        if (_apiTestStatus.value.testing) return
        val normalizedType = if (type == "gemini") "gemini" else "openai"
        viewModelScope.launch {
            _apiTestStatus.value = ApiTestStatus(testing = true, message = "Connecting and generating sample...")
            // Persist current edits so the tested configuration is immediately ready for reading
            if (normalizedType == "gemini") {
                settingsDataStore.updateGeminiApiKey(key)
                if (model.isNotBlank()) settingsDataStore.updateGeminiModel(model)
                settingsDataStore.updateGeminiVoice(voice)
            } else {
                settingsDataStore.updateApiUrl(url)
                settingsDataStore.updateOpenAiApiKey(key)
                settingsDataStore.updateOpenAiModel(model)
                settingsDataStore.updateOpenAiVoice(voice)
            }
            val manager = ttsManager
            if (manager == null) {
                _apiTestStatus.value = ApiTestStatus(testing = false, success = false, message = "Speech manager unavailable.")
                return@launch
            }
            val result = manager.testApiConnection(
                type = normalizedType,
                url = url.trim(),
                key = key.trim(),
                model = model.trim(),
                voice = voice.trim()
            )
            result.fold(
                onSuccess = { summary ->
                    _apiTestStatus.value = ApiTestStatus(testing = false, success = true, message = summary)
                    _events.emit(SettingsEvent.ShowToast("Online voice test succeeded!"))
                },
                onFailure = { err ->
                    val errMsg = err.message?.take(180) ?: "Connection failed."
                    _apiTestStatus.value = ApiTestStatus(testing = false, success = false, message = errMsg)
                    _events.emit(SettingsEvent.ShowToast("Voice test failed: $errMsg"))
                }
            )
        }
    }

    fun clearEdgeCache() {
        ttsManager?.clearEdgeCache()
    }

    fun updateContinueReading(enabled: Boolean) {
        viewModelScope.launch {
            settingsDataStore.updateContinueReading(enabled)
        }
    }

    fun updateReplacementsEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsDataStore.updateReplacementsEnabled(enabled)
            _events.emit(SettingsEvent.ShowToast(if (enabled) "Replacements enabled." else "Replacements disabled."))
        }
    }

    fun updateDetailedLogging(enabled: Boolean) {
        viewModelScope.launch {
            settingsDataStore.updateDetailedLogging(enabled)
            AppLogger.isDetailedLogging = enabled
            AppLogger.i("Settings", "Detailed logging updated: $enabled")
        }
    }

    fun exportBackup(context: Context) {
        viewModelScope.launch {
            val startTime = System.currentTimeMillis()
            AppLogger.i("Backup", "exportBackup started")
            try {
                val dateStr = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
                val coversDir = File(context.filesDir, "covers")
                val file = withContext(Dispatchers.IO) {
                    val dir = File(context.cacheDir, "exports")
                    if (!dir.exists()) dir.mkdirs()
                    val f = File(dir, "mtl_vault_backup_$dateStr.json")
                    // Written straight to the file, one novel at a time, so big libraries fit in memory
                    f.outputStream().buffered().use { out ->
                        repository.writeBackup(out) { coverUri -> readOwnCover(coversDir, coverUri) }
                    }
                    f
                }

                val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "application/json"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_TITLE, "MTL Vault Backup")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val chooser = Intent.createChooser(intent, "Export Backup JSON")
                chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(chooser)
                val duration = System.currentTimeMillis() - startTime
                AppLogger.i("Backup", "exportBackup completed in ${duration}ms, size=${file.length()} bytes")
                _events.emit(SettingsEvent.ShowToast("Backup generated."))
            } catch (e: Exception) {
                AppLogger.e("Backup", "exportBackup failed", e)
                _events.emit(SettingsEvent.ShowToast("Export failed: ${e.localizedMessage}"))
            }
        }
    }

    fun importBackup(context: Context, uri: Uri) {
        viewModelScope.launch {
            val startTime = System.currentTimeMillis()
            AppLogger.i("Backup", "importBackup started with uri=$uri")
            try {
                val coversDir = File(context.filesDir, "covers")
                val input = withContext(Dispatchers.IO) { context.contentResolver.openInputStream(uri) }
                if (input == null) {
                    AppLogger.w("Backup", "importBackup failed: could not open the backup file")
                    _events.emit(SettingsEvent.ShowToast("Couldn't open the backup file."))
                    return@launch
                }
                input.use { stream ->
                    repository.restoreFromBackup(stream) { novelId, bytes -> saveRestoredCover(coversDir, novelId, bytes) }
                }
                withContext(Dispatchers.IO) {
                    repository.pruneOrphanedStats()
                    audioRepository?.pruneOrphanedListeningStats()
                }
                val duration = System.currentTimeMillis() - startTime
                AppLogger.i("Backup", "importBackup completed successfully in ${duration}ms")
                _events.emit(SettingsEvent.ShowToast("Backup restored successfully!"))
            } catch (e: Exception) {
                AppLogger.e("Backup", "importBackup failed", e)
                _events.emit(SettingsEvent.ShowToast("Import failed: ${e.localizedMessage}"))
            }
        }
    }

    /** Reads a cover file the app saved itself (inside the covers folder), or null for anything else. */
    private fun readOwnCover(coversDir: File, coverUri: String): ByteArray? {
        return try {
            val uri = Uri.parse(coverUri)
            if (uri.scheme != "file") return null
            val file = File(uri.path ?: return null)
            if (!file.isFile || file.parentFile?.canonicalPath != coversDir.canonicalPath) return null
            if (file.length() > 6L * 1024 * 1024) return null
            file.readBytes()
        } catch (e: Exception) {
            null
        }
    }

    /** Saves a cover picture found inside a backup into the covers folder and returns its address. */
    private fun saveRestoredCover(coversDir: File, novelId: String, bytes: ByteArray): String? {
        return try {
            coversDir.mkdirs()
            val safeId = novelId.replace(Regex("[^A-Za-z0-9_-]"), "_")
            val file = File(coversDir, "${safeId}_${System.currentTimeMillis()}.jpg")
            file.writeBytes(bytes)
            Uri.fromFile(file).toString()
        } catch (e: Exception) {
            null
        }
    }

    fun shareLog(context: Context) {
        viewModelScope.launch {
            try {
                AppLogger.i("Diagnostics", "Building log file to share")
                val logFile = withContext(Dispatchers.IO) {
                    AppLogger.buildExportFile(context, settings.value)
                }
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", logFile)
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_TITLE, "MTL Vault Diagnostic Log")
                    putExtra(Intent.EXTRA_SUBJECT, "MTL Vault Diagnostic Log")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val chooser = Intent.createChooser(intent, "Share Diagnostic Log")
                chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(chooser)
                AppLogger.i("Diagnostics", "Share log intent launched")
            } catch (e: Exception) {
                AppLogger.e("Diagnostics", "Failed to share log", e)
                _events.emit(SettingsEvent.ShowToast("Failed to share log: ${e.localizedMessage}"))
            }
        }
    }

    fun saveLogToUri(context: Context, uri: Uri) {
        viewModelScope.launch {
            try {
                AppLogger.i("Diagnostics", "Saving diagnostic log to selected file")
                withContext(Dispatchers.IO) {
                    val fullText = AppLogger.buildFullExportText(context, settings.value)
                    context.contentResolver.openOutputStream(uri)?.use { os ->
                        os.write(fullText.toByteArray(Charsets.UTF_8))
                        os.flush()
                    }
                }
                AppLogger.i("Diagnostics", "Diagnostic log saved successfully")
                _events.emit(SettingsEvent.ShowToast("Log saved successfully."))
            } catch (e: Exception) {
                AppLogger.e("Diagnostics", "Failed to save log to URI", e)
                _events.emit(SettingsEvent.ShowToast("Failed to save log: ${e.localizedMessage}"))
            }
        }
    }

    fun clearLogs(context: Context) {
        val appContext = context.applicationContext
        viewModelScope.launch {
            val cleared = withContext(Dispatchers.IO) {
                AppLogger.clearLogs(appContext)
            }
            _logSizeText.value = withContext(Dispatchers.IO) {
                AppLogger.getFormattedLogSize(appContext)
            }
            if (cleared) {
                _events.emit(SettingsEvent.ShowToast("Diagnostic logs cleared."))
            } else {
                _events.emit(SettingsEvent.ShowToast("Failed to clear logs."))
            }
        }
    }

    fun resetAllData(context: Context? = null) {
        val appContext = context?.applicationContext
        viewModelScope.launch {
            AppLogger.w("Settings", "resetAllData initiated by user")
            ttsManager?.stop()
            repository.resetAllData()
            if (appContext != null) {
                withContext(Dispatchers.IO) {
                    CoverStorage.deleteAllCovers(appContext)
                    VoiceCastStore.clearAllProviders(appContext)
                }
            }
            AppLogger.i("Settings", "resetAllData finished")
            _events.emit(SettingsEvent.ShowToast("All data erased and reset."))
        }
    }
}
