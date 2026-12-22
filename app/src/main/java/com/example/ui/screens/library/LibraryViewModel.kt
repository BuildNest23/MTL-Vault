package com.example.ui.screens.library

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.CoverStorage
import com.example.data.database.entities.NovelShelfCrossRef
import com.example.data.database.entities.ShelfEntity
import com.example.data.model.NovelSearchHit
import com.example.data.model.NovelSummary
import com.example.data.preferences.SettingsDataStore
import com.example.data.remote.AniListClient
import com.example.data.repository.NovelRepository
import com.example.importexport.ChapterSplitter
import com.example.importexport.EpubParser
import com.example.importexport.TextFileDecoder
import com.example.tts.TtsManager
import com.example.tts.TtsState
import com.example.tts.VoiceCastStore
import com.example.ui.components.evictNovelCoverCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

sealed class LibraryEvent {
    data class ShowToast(val message: String) : LibraryEvent()
    data class OpenNovel(val novelId: String) : LibraryEvent()
}

class LibraryViewModel(
    private val repository: NovelRepository,
    private val settingsDataStore: SettingsDataStore? = null,
    private val ttsManager: TtsManager? = null
) : ViewModel() {

    val novels: StateFlow<List<NovelSummary>> = repository.getNovelSummaries()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    private val localGridColumns = MutableStateFlow(2)

    val gridColumns: StateFlow<Int> = (settingsDataStore?.libraryGridColumnsFlow ?: localGridColumns)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = 2
        )

    private val _events = Channel<LibraryEvent>(Channel.BUFFERED)
    val events: Flow<LibraryEvent> = _events.receiveAsFlow()

    val shelves: StateFlow<List<ShelfEntity>> = repository.observeShelves()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    val shelfMemberships: StateFlow<List<NovelShelfCrossRef>> = repository.observeShelfMemberships()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _searchInsideChapters = MutableStateFlow(false)
    val searchInsideChapters: StateFlow<Boolean> = _searchInsideChapters.asStateFlow()

    private val _chapterSearchResults = MutableStateFlow<List<NovelSearchHit>>(emptyList())
    val chapterSearchResults: StateFlow<List<NovelSearchHit>> = _chapterSearchResults.asStateFlow()

    private val _isSearchingChapters = MutableStateFlow(false)
    val isSearchingChapters: StateFlow<Boolean> = _isSearchingChapters.asStateFlow()

    private var chapterSearchJob: Job? = null

    private val _pendingImportText = MutableStateFlow<String?>(null)
    val pendingImportText: StateFlow<String?> = _pendingImportText.asStateFlow()

    private val _pendingImportWordCount = MutableStateFlow(0)
    val pendingImportWordCount: StateFlow<Int> = _pendingImportWordCount.asStateFlow()

    private var importWordCountJob: Job? = null

    private val _targetNovelId = MutableStateFlow<String?>(null)

    init {
        viewModelScope.launch {
            repository.ensureSampleDataIfEmpty()
        }
    }

    fun updateSearchQuery(query: String) {
        _searchQuery.value = query
        if (_searchInsideChapters.value) {
            triggerChapterSearch(query)
        }
    }

    fun setSearchInsideChapters(enabled: Boolean) {
        _searchInsideChapters.value = enabled
        if (enabled) {
            triggerChapterSearch(_searchQuery.value)
        } else {
            chapterSearchJob?.cancel()
            _isSearchingChapters.value = false
            _chapterSearchResults.value = emptyList()
        }
    }

    fun clearSearch() {
        chapterSearchJob?.cancel()
        _searchQuery.value = ""
        _searchInsideChapters.value = false
        _isSearchingChapters.value = false
        _chapterSearchResults.value = emptyList()
    }

    private fun triggerChapterSearch(rawQuery: String) {
        chapterSearchJob?.cancel()
        val trimmed = rawQuery.trim()
        if (trimmed.length < 2) {
            _isSearchingChapters.value = false
            _chapterSearchResults.value = emptyList()
            return
        }
        chapterSearchJob = viewModelScope.launch {
            _isSearchingChapters.value = true
            delay(250)
            try {
                _chapterSearchResults.value = repository.searchChaptersGlobal(trimmed)
            } finally {
                _isSearchingChapters.value = false
            }
        }
    }

    fun createShelf(name: String) {
        viewModelScope.launch {
            val created = repository.createShelf(name)
            if (created != null) {
                _events.send(LibraryEvent.ShowToast("Shelf \"${created.name}\" created."))
            }
        }
    }

    fun createShelfAndAssign(novelId: String, name: String) {
        viewModelScope.launch {
            val created = repository.createShelf(name)
            if (created != null) {
                repository.toggleNovelShelf(novelId, created.id)
                _events.send(LibraryEvent.ShowToast("Added to \"${created.name}\"."))
            }
        }
    }

    fun renameShelf(shelfId: String, newName: String) {
        viewModelScope.launch {
            repository.renameShelf(shelfId, newName)
            _events.send(LibraryEvent.ShowToast("Shelf renamed."))
        }
    }

    fun deleteShelf(shelfId: String) {
        viewModelScope.launch {
            repository.deleteShelf(shelfId)
            _events.send(LibraryEvent.ShowToast("Shelf removed."))
        }
    }

    fun toggleNovelShelf(novelId: String, shelfId: String) {
        viewModelScope.launch {
            repository.toggleNovelShelf(novelId, shelfId)
        }
    }

    fun toggleGridColumns() {
        val next = if (gridColumns.value == 2) 3 else 2
        localGridColumns.value = next
        if (settingsDataStore != null) {
            viewModelScope.launch {
                settingsDataStore.updateLibraryGridColumns(next)
            }
        }
    }

    fun loadSampleNovel() {
        viewModelScope.launch {
            val novelId = repository.createSampleNovel()
            _events.send(LibraryEvent.ShowToast("Sample novel added!"))
            _events.send(LibraryEvent.OpenNovel(novelId))
        }
    }

    fun createNovel(title: String) {
        if (title.isBlank()) return
        viewModelScope.launch {
            val novelId = repository.createNovel(title = title.trim())
            _events.send(LibraryEvent.ShowToast("Novel created."))
            _events.send(LibraryEvent.OpenNovel(novelId))
        }
    }

    private var fetchRunning = false

    /**
     * Looks up AniList for every novel that has no cover or no description and fills in
     * whatever is missing. Existing covers/descriptions/authors are never overwritten.
     */
    fun fetchMissingInfo(context: Context) {
        if (fetchRunning) return
        val targets = novels.value.filter { it.coverUri.isNullOrBlank() || it.description.isBlank() }
        if (targets.isEmpty()) {
            viewModelScope.launch { _events.send(LibraryEvent.ShowToast("All novels already have a cover and description.")) }
            return
        }
        fetchRunning = true
        val appContext = context.applicationContext
        viewModelScope.launch {
            var updated = 0
            try {
                _events.send(LibraryEvent.ShowToast("Fetching info for ${targets.size} novel(s)..."))
                for ((index, novel) in targets.withIndex()) {
                    val meta = AniListClient.search(novel.title)
                    if (meta != null) {
                        var coverUri = novel.coverUri
                        if (coverUri.isNullOrBlank() && meta.coverUrl != null) {
                            val safeId = novel.id.replace(Regex("[^A-Za-z0-9_-]"), "_")
                            val file = File(appContext.filesDir, "covers/${safeId}_${System.currentTimeMillis()}.jpg")
                            if (AniListClient.downloadImage(meta.coverUrl, file)) {
                                coverUri = Uri.fromFile(file).toString()
                            }
                        }
                        val description = novel.description.ifBlank { meta.description }
                        val author = novel.author.ifBlank { meta.author }
                        if (coverUri != novel.coverUri || description != novel.description || author != novel.author) {
                            repository.updateNovelMetadata(novel.id, description, coverUri, author)
                            updated++
                        }
                    }
                    if (index < targets.lastIndex) delay(800) // stay under AniList rate limit
                }
                _events.send(LibraryEvent.ShowToast(
                    if (updated > 0) "Updated $updated novel(s)." else "No matches found online."
                ))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _events.send(LibraryEvent.ShowToast(
                    if (updated > 0) "Updated $updated novel(s), then stopped: ${e.localizedMessage}"
                    else "Fetch failed: ${e.localizedMessage}"
                ))
            } finally {
                fetchRunning = false
            }
        }
    }

    // ------------------------------------------------------------ Long-press menu actions

    /**
     * Finds the chapter to continue reading: the one you stopped at, else the first unread one,
     * else the first chapter. Calls [onResult] with its id, or null when the novel has no chapters.
     */
    fun continueReading(novel: NovelSummary, onResult: (chapterId: String?) -> Unit) {
        viewModelScope.launch {
            val chapters = repository.getChapterSummaries(novel.id).first()
            val chapterId = novel.lastChapterId?.takeIf { last -> chapters.any { it.id == last } }
                ?: chapters.firstOrNull { !it.read }?.id
                ?: chapters.firstOrNull()?.id
            if (chapterId == null) {
                _events.send(LibraryEvent.ShowToast("This novel has no chapters yet."))
            }
            onResult(chapterId)
        }
    }

    /** Marks every chapter of a novel read or unread. */
    fun setAllChaptersRead(novel: NovelSummary, read: Boolean) {
        viewModelScope.launch {
            repository.setAllChaptersRead(novel.id, read)
            _events.send(
                LibraryEvent.ShowToast(
                    if (read) "\"${novel.title}\": all chapters marked as read."
                    else "\"${novel.title}\": all chapters marked as unread."
                )
            )
        }
    }

    /** Deletes a novel with all its chapters, its saved cover file, and its saved voice cast. */
    fun deleteNovel(context: Context, novel: NovelSummary) {
        val appContext = context.applicationContext
        viewModelScope.launch {
            val ttsInfo = ttsManager?.playbackInfo?.value
            if (ttsInfo != null && ttsInfo.novelId == novel.id &&
                (ttsInfo.state == TtsState.PLAYING || ttsInfo.state == TtsState.PAUSED)
            ) {
                ttsManager.stop()
            }
            repository.deleteNovel(novel.id)
            withContext(Dispatchers.IO) {
                CoverStorage.deleteOwnCover(appContext, novel.coverUri)
                VoiceCastStore.deleteAllForNovel(appContext, novel.id)
            }
            evictNovelCoverCache(novel.coverUri)
            _events.send(LibraryEvent.ShowToast("\"${novel.title}\" deleted."))
        }
    }

    /**
     * Saves the Edit novel window opened from the long-press menu. Same behaviour as on the novel
     * page: a chosen cover is copied into the app and shrunk to at most 1000 pixels, and the old
     * saved cover is deleted. If the image can't be read, the text changes are still saved.
     */
    fun saveNovelDetails(
        context: Context,
        novelId: String,
        title: String,
        author: String,
        translator: String,
        description: String,
        newCover: Uri?,
        removeCover: Boolean
    ) {
        val appContext = context.applicationContext
        viewModelScope.launch {
            val current = repository.getNovelByIdSync(novelId) ?: return@launch
            var coverUri = current.coverUri
            var coverProblem = false

            if (newCover != null) {
                val saved = withContext(Dispatchers.IO) {
                    CoverStorage.copyCoverIntoApp(appContext, novelId, newCover)
                }
                if (saved != null) {
                    withContext(Dispatchers.IO) { CoverStorage.deleteOwnCover(appContext, current.coverUri) }
                    evictNovelCoverCache(current.coverUri)
                    coverUri = saved
                } else {
                    coverProblem = true
                }
            } else if (removeCover) {
                withContext(Dispatchers.IO) { CoverStorage.deleteOwnCover(appContext, current.coverUri) }
                evictNovelCoverCache(current.coverUri)
                coverUri = null
            }

            repository.updateNovel(
                current.copy(
                    title = title.trim().ifBlank { "Untitled" },
                    author = author.trim(),
                    translator = translator.trim(),
                    description = description.trim(),
                    coverUri = coverUri
                )
            )
            _events.send(
                LibraryEvent.ShowToast(
                    if (coverProblem) "Saved, but that image couldn't be read." else "Novel updated."
                )
            )
        }
    }

    private fun setPendingImportText(novelId: String?, text: String) {
        _targetNovelId.value = novelId
        _pendingImportText.value = text
        _pendingImportWordCount.value = 0
        importWordCountJob?.cancel()
        importWordCountJob = viewModelScope.launch {
            val count = withContext(Dispatchers.Default) {
                ChapterSplitter.countWords(text)
            }
            _pendingImportWordCount.value = count
        }
    }

    fun startTextImport(novelId: String?, text: String) {
        setPendingImportText(novelId, text)
    }

    fun startFileImport(context: Context, novelId: String?, uri: Uri) {
        viewModelScope.launch {
            try {
                val fileName = withContext(Dispatchers.IO) { getFileName(context, uri) }

                if (EpubParser.isEpubFile(fileName)) {
                    // EPUB Import Flow: Extracts metadata & chapters automatically!
                    val epub = withContext(Dispatchers.IO) {
                        EpubParser.parseEpub(context, uri)
                    }

                    if (epub.chapters.isEmpty()) {
                        _events.send(LibraryEvent.ShowToast("No readable chapters found in EPUB."))
                        return@launch
                    }

                    val effectiveNovelId = if (novelId != null) {
                        novelId
                    } else {
                        repository.createNovel(
                            title = epub.title,
                            author = epub.author,
                            description = epub.description
                        )
                    }

                    val count = repository.importChapters(effectiveNovelId, epub.chapters)
                    _events.send(LibraryEvent.ShowToast("Imported \"${epub.title}\" with $count chapters."))
                    _events.send(LibraryEvent.OpenNovel(effectiveNovelId))
                } else {
                    // Plain text / TXT Import Flow with 25 MB cap to avoid OOM
                    val (tooLarge, boundedBytes) = withContext(Dispatchers.IO) {
                        val input = context.contentResolver.openInputStream(uri)
                            ?: return@withContext Pair(false, ByteArray(0))
                        val bytes = input.use {
                            TextFileDecoder.readBoundedBytes(it, TextFileDecoder.MAX_TEXT_FILE_BYTES)
                        }
                        Pair(bytes == null, bytes ?: ByteArray(0))
                    }
                    if (tooLarge) {
                        _events.send(LibraryEvent.ShowToast("File is too large to import as text (max 25 MB)."))
                        return@launch
                    }
                    val content = withContext(Dispatchers.Default) {
                        TextFileDecoder.decode(boundedBytes).removePrefix("\uFEFF")
                    }

                    if (content.isBlank()) {
                        _events.send(LibraryEvent.ShowToast("The selected file is empty."))
                        return@launch
                    }

                    setPendingImportText(novelId, content)
                }
            } catch (_: OutOfMemoryError) {
                _events.send(LibraryEvent.ShowToast("File is too large for available memory."))
            } catch (e: Exception) {
                _events.send(LibraryEvent.ShowToast("Failed to read file: ${e.localizedMessage}"))
            }
        }
    }

    private var importRunning = false

    fun completeImport(mode: ChapterSplitter.SplitMode, customMarker: String) {
        val text = _pendingImportText.value ?: return
        val targetId = _targetNovelId.value
        if (importRunning) return // ignore double taps
        importRunning = true

        viewModelScope.launch {
            try {
                // Split first (off the main thread) so a failed split never leaves an empty novel behind
                val chunks = withContext(Dispatchers.Default) {
                    ChapterSplitter.splitText(
                        text = text,
                        mode = mode,
                        customMarker = customMarker
                    )
                }

                if (chunks.isEmpty()) {
                    _events.send(LibraryEvent.ShowToast("No chapters detected. Try a different marker or split mode."))
                    return@launch
                }

                val effectiveNovelId = if (targetId != null) {
                    targetId
                } else {
                    val firstLine = text.lineSequence().firstOrNull { it.isNotBlank() } ?: "Imported Novel"
                    repository.createNovel(title = firstLine.take(40))
                }

                val importedCount = repository.importChapters(effectiveNovelId, chunks)
                _events.send(LibraryEvent.ShowToast("Imported $importedCount chapter(s)."))
                cancelImport()
                _events.send(LibraryEvent.OpenNovel(effectiveNovelId))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                cancelImport()
                _events.send(LibraryEvent.ShowToast("Import failed: ${e.localizedMessage}"))
            } finally {
                importRunning = false
            }
        }
    }

    fun cancelImport() {
        importWordCountJob?.cancel()
        _pendingImportText.value = null
        _pendingImportWordCount.value = 0
        _targetNovelId.value = null
    }

    private fun getFileName(context: Context, uri: Uri): String {
        var name = "file.txt"
        if (uri.scheme == "content") {
            try {
                context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (index >= 0) {
                            name = cursor.getString(index)
                        }
                    }
                }
            } catch (e: Exception) {
                // Fallback
            }
        }
        if (name == "file.txt") {
            name = uri.path?.substringAfterLast('/') ?: "file.txt"
        }
        return name
    }
}
