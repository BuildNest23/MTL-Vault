package com.example.ui.screens.replacements

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.database.entities.NovelEntity
import com.example.data.repository.NovelRepository
import com.example.replacement.ReplacementEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed class ReplacementsEvent {
    data class ShowToast(val message: String) : ReplacementsEvent()
    object Saved : ReplacementsEvent()
}

class ReplacementsViewModel(
    val novelId: String,
    private val repository: NovelRepository
) : ViewModel() {

    private val _novel = MutableStateFlow<NovelEntity?>(null)
    val novel: StateFlow<NovelEntity?> = _novel.asStateFlow()

    private val _rulesText = MutableStateFlow("")
    val rulesText: StateFlow<String> = _rulesText.asStateFlow()

    private val _enabled = MutableStateFlow(true)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _sampleText = MutableStateFlow("")
    val sampleText: StateFlow<String> = _sampleText.asStateFlow()

    private val _previewResult = MutableStateFlow("")
    val previewResult: StateFlow<String> = _previewResult.asStateFlow()

    private val _ruleCount = MutableStateFlow(0)
    val ruleCount: StateFlow<Int> = _ruleCount.asStateFlow()

    private val _hasUnsavedChanges = MutableStateFlow(false)
    val hasUnsavedChanges: StateFlow<Boolean> = _hasUnsavedChanges.asStateFlow()

    private val _events = Channel<ReplacementsEvent>(Channel.BUFFERED)
    val events: Flow<ReplacementsEvent> = _events.receiveAsFlow()

    private var savedRulesText: String = ""
    private var savedEnabled: Boolean = true
    private var previewJob: Job? = null

    init {
        viewModelScope.launch {
            val n = repository.getNovelByIdSync(novelId)
            _novel.value = n
            if (n != null) {
                savedRulesText = n.replacements
                savedEnabled = n.replacementsEnabled
                _rulesText.value = n.replacements
                _enabled.value = n.replacementsEnabled
                _hasUnsavedChanges.value = false
                schedulePreviewUpdate(immediate = true)
            }
        }
    }

    private fun updateDirtyState() {
        _hasUnsavedChanges.value = _rulesText.value != savedRulesText || _enabled.value != savedEnabled
    }

    fun onRulesTextChange(text: String) {
        _rulesText.value = text
        updateDirtyState()
        schedulePreviewUpdate()
    }

    fun onEnabledChange(newEnabled: Boolean) {
        _enabled.value = newEnabled
        updateDirtyState()
    }

    fun addRule(find: String, replace: String, caseSensitive: Boolean, partialMatch: Boolean) {
        val trimmedFind = find.replace('\r', ' ').replace('\n', ' ').trim()
        if (trimmedFind.isEmpty()) return
        val trimmedReplace = replace.replace('\r', ' ').replace('\n', ' ').trim()

        val flags = buildString {
            if (caseSensitive) append("[cs] ")
            if (partialMatch) append("[nww] ")
        }
        val newRuleLine = "$flags$trimmedFind = $trimmedReplace"

        val updated = if (_rulesText.value.isBlank()) {
            newRuleLine
        } else {
            "${_rulesText.value.trimEnd()}\n$newRuleLine"
        }
        _rulesText.value = updated
        schedulePreviewUpdate(immediate = true)

        viewModelScope.launch {
            val enabledNow = _enabled.value
            repository.updateReplacements(novelId, updated, enabledNow)
            savedRulesText = updated
            savedEnabled = enabledNow
            updateDirtyState()
            _events.send(ReplacementsEvent.ShowToast("Added: $trimmedFind ➔ $trimmedReplace"))
        }
    }

    fun onSampleTextChange(sample: String) {
        _sampleText.value = sample
        schedulePreviewUpdate()
    }

    private fun schedulePreviewUpdate(immediate: Boolean = false) {
        previewJob?.cancel()
        val rulesRaw = _rulesText.value
        val sampleRaw = _sampleText.value
        previewJob = viewModelScope.launch {
            if (!immediate) delay(200)
            val (count, preview) = withContext(Dispatchers.Default) {
                val parsed = ReplacementEngine.parseRules(rulesRaw)
                val rendered = if (sampleRaw.isBlank()) "" else ReplacementEngine.applyRules(sampleRaw, parsed)
                parsed.size to rendered
            }
            _ruleCount.value = count
            _previewResult.value = preview
        }
    }

    fun loadSampleFromChapter() {
        viewModelScope.launch {
            val novel = repository.getNovelByIdSync(novelId)
            val chapter = (novel?.lastChapterId?.let { repository.getChapterByIdSync(it) })
                ?: repository.getFirstChapterForNovelSync(novelId)

            if (chapter != null && chapter.content.isNotBlank()) {
                _sampleText.value = chapter.content.take(1500)
                schedulePreviewUpdate(immediate = true)
            } else {
                _events.send(ReplacementsEvent.ShowToast("No chapter content to sample from."))
            }
        }
    }

    fun loadExampleRules() {
        val example = """
            # Example rules — edit or delete freely.
            # Basic (case-insensitive, whole-word):
            Elder = Senior
            Sect Master = Sect Leader

            # Case-sensitive only:
            [cs] Lord = Lord God

            # Match inside words too (substring):
            [nww] mana = Mana

            # Both flags:
            [cs,nww] qi = Qi
        """.trimIndent()
        _rulesText.value = example
        updateDirtyState()
        schedulePreviewUpdate(immediate = true)
    }

    fun clearRules() {
        _rulesText.value = ""
        updateDirtyState()
        schedulePreviewUpdate(immediate = true)
    }

    fun saveRules() {
        viewModelScope.launch {
            val textToSave = _rulesText.value
            val enabledToSave = _enabled.value
            repository.updateReplacements(novelId, textToSave, enabledToSave)
            savedRulesText = textToSave
            savedEnabled = enabledToSave
            _hasUnsavedChanges.value = false
            _events.send(ReplacementsEvent.ShowToast("Replacements saved."))
            _events.send(ReplacementsEvent.Saved)
        }
    }
}
