package com.example.ui.screens.audiobooks

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.audio.AudioFileReader
import com.example.audio.AudioPlayerController
import com.example.audio.AudioPlayerSettings
import com.example.audio.AudioPlayerUiState
import com.example.audio.ChapterNavigator
import com.example.audio.ChapterSpan
import com.example.data.database.entities.AudioBookEntity
import com.example.data.database.entities.AudioBookmarkEntity
import com.example.data.repository.AudioRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The link between the full player screen and the audiobook player.
 *
 * It opens the book when the screen appears, supplies the chapter and bookmark lists, and
 * passes the buttons the user taps on to [AudioPlayerController]. The screen never talks to
 * the player or the database directly.
 *
 * @param autoPlay start playing as soon as the book is open. True when the user tapped a book
 *        on the shelf, false when they opened the player from the mini-player.
 */
class AudioPlayerViewModel(
    private val bookId: String,
    autoPlay: Boolean,
    private val repository: AudioRepository,
    private val controller: AudioPlayerController,
    context: Context
) : ViewModel() {

    private val appContext = context.applicationContext

    // ------------------------------------------------------------------ What the screen shows

    /** The player's state, but only while it is this screen's book. Until then it is an empty state. */
    val player: StateFlow<AudioPlayerUiState> = controller.state
        .map { if (it.bookId == bookId) it else AudioPlayerUiState() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AudioPlayerUiState())

    val settings: StateFlow<AudioPlayerSettings> = controller.settings

    val book: StateFlow<AudioBookEntity?> = repository.observeBook(bookId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val chapters: StateFlow<List<ChapterSpan>> = combine(
        repository.observeChapters(bookId),
        repository.observeFiles(bookId)
    ) { chapterRows, fileRows -> ChapterNavigator.spansOf(chapterRows, fileRows) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val bookmarks: StateFlow<List<AudioBookmarkEntity>> = repository.observeBookmarks(bookId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 4)

    /** Short notes for the screen to show, for example "Chapter added". */
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    init {
        viewModelScope.launch { controller.open(bookId, play = autoPlay) }
    }

    private fun say(text: String) {
        _messages.tryEmit(text)
    }

    // ------------------------------------------------------------------ Playback

    /**
     * True while the controller has this screen's book loaded. It turns false when the book is
     * closed from outside (the X on the notification) while this screen is still open.
     */
    private fun isBookLoaded(): Boolean = controller.state.value.bookId == bookId

    /** Loads the book again if it was closed behind this screen's back, then runs [action]. */
    private fun withBook(action: () -> Unit) {
        if (isBookLoaded()) {
            action()
        } else {
            viewModelScope.launch {
                controller.open(bookId, play = false)
                if (isBookLoaded()) action()
            }
        }
    }

    /** Suspend variant of [withBook] for actions that also talk to the database. */
    private fun withBookSuspend(action: suspend () -> Unit) {
        viewModelScope.launch {
            if (!isBookLoaded()) {
                controller.open(bookId, play = false)
            }
            if (isBookLoaded()) action()
        }
    }

    fun playPause() {
        if (isBookLoaded()) {
            controller.toggle()
        } else {
            // Closed from the notification: load it again and start playing.
            viewModelScope.launch { controller.open(bookId, play = true) }
        }
    }

    fun skipBack() = withBook { controller.skipBack() }
    fun skipForward() = withBook { controller.skipForward() }
    fun nextChapter() = withBook { controller.nextChapter() }
    fun previousChapter() = withBook { controller.previousChapter() }
    fun playChapter(index: Int) = withBook { controller.playChapter(index) }
    fun seekInChapter(elapsedMs: Long) = withBook { controller.seekInChapter(elapsedMs) }
    fun setSpeed(speed: Float) = withBook { controller.setSpeed(speed) }

    // ------------------------------------------------------------------ Sleep timer

    fun startSleepTimer(minutes: Int) = withBook { controller.startSleepTimer(minutes) }
    fun startSleepAtChapterEnd() = withBook { controller.startSleepAtChapterEnd() }
    fun cancelSleepTimer() = withBook { controller.cancelSleepTimer() }

    // ------------------------------------------------------------------ Bookmarks

    fun addBookmarkHere(note: String) = withBook {
        if (controller.addBookmarkHere(note)) {
            say("Bookmark saved")
        }
    }

    fun openBookmark(bookmark: AudioBookmarkEntity) = withBook {
        controller.seekToFilePosition(bookmark.fileIndex, bookmark.positionMs)
    }

    fun editBookmarkNote(bookmarkId: String, note: String) {
        viewModelScope.launch { repository.updateBookmarkNote(bookmarkId, note) }
    }

    fun deleteBookmark(bookmarkId: String) {
        viewModelScope.launch { repository.deleteBookmark(bookmarkId) }
    }

    fun bookmarkToChapter(bookmarkId: String) {
        viewModelScope.launch {
            val bookmark = bookmarks.value.firstOrNull { it.id == bookmarkId }
                ?: repository.getBookmarks(bookId).firstOrNull { it.id == bookmarkId }
            val title = bookmark?.note?.trim().orEmpty().ifBlank { "Chapter ${chapters.value.size + 1}" }
            val made = repository.bookmarkToChapter(bookmarkId, title)
            say(if (made) "Chapter added" else "Too close to the edge of another chapter")
        }
    }

    // ------------------------------------------------------------------ Chapters

    fun addChapterHere(title: String) = withBookSuspend {
        val made = controller.addChapterHere(title)
        say(if (made) "Chapter added" else "Too close to the edge of another chapter")
    }

    fun renameChapter(chapterId: String, title: String) {
        viewModelScope.launch { repository.renameChapter(chapterId, title) }
    }

    fun removeChapter(chapterId: String) {
        viewModelScope.launch {
            val removed = repository.removeChapter(book.value?.id ?: bookId, chapterId)
            if (!removed) say("This chapter can't be removed")
        }
    }

    // ------------------------------------------------------------------ The book itself

    fun markFinished(finished: Boolean) {
        viewModelScope.launch {
            repository.setFinished(bookId, finished)
            say(if (finished) "Marked as finished" else "Marked as not finished")
        }
    }

    fun restartBook() = withBookSuspend {
        repository.restart(bookId)
        controller.resetCurrentBookToStart(bookId)
        say("Back at the start")
    }

    /**
     * Points the file that could not be played at a new location the user picked (Re-link).
     * Android's read permission for the new file is kept so it still works after a restart,
     * and the replaced file's individual permission is released when no other book uses it.
     */
    fun relinkMissingFile(newUri: Uri, targetFileIndex: Int = player.value.fileIndex) {
        viewModelScope.launch {
            val currentBook = repository.getBook(bookId)
            val file = repository.getFiles(bookId).firstOrNull { it.orderIndex == targetFileIndex } ?: return@launch
            val oldUri = file.uri
            val newUriStr = newUri.toString()
            val size = withContext(Dispatchers.IO) {
                try {
                    appContext.contentResolver.takePersistableUriPermission(
                        newUri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                } catch (e: Exception) {
                    // Some providers don't offer lasting access. The file works until the next restart.
                }
                AudioFileReader(appContext).queryInfo(newUri).sizeBytes
            }
            repository.relinkFile(file.id, newUriStr, size)

            if (currentBook?.sourceUri == null && oldUri != newUriStr) {
                withContext(Dispatchers.IO) {
                    val stillUsed = repository.getAllBooks().any { other ->
                        other.sourceUri == oldUri ||
                            repository.getFiles(other.id).any { it.uri == oldUri }
                    }
                    if (!stillUsed) {
                        try {
                            appContext.contentResolver.releasePersistableUriPermission(
                                Uri.parse(oldUri), Intent.FLAG_GRANT_READ_URI_PERMISSION
                            )
                        } catch (_: Exception) {
                            // Permission was already gone or not persisted.
                        }
                    }
                }
            }

            controller.reload()
            say("File re-linked")
        }
    }

    // ------------------------------------------------------------------ Settings

    fun updateSettings(newSettings: AudioPlayerSettings) = controller.updateSettings(newSettings)
}
