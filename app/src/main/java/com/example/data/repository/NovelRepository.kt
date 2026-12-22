package com.example.data.repository

import com.example.data.database.AnnotationDao
import com.example.data.database.ChapterDao
import com.example.data.database.NovelDao
import com.example.data.database.ShelfDao
import com.example.data.database.entities.ChapterEntity
import com.example.data.database.entities.NovelAnnotationEntity
import com.example.data.database.entities.NovelEntity
import com.example.data.database.entities.NovelShelfCrossRef
import com.example.data.database.entities.ShelfEntity
import com.example.data.model.ChapterSummary
import com.example.data.model.NovelSearchEngine
import com.example.data.model.NovelSearchHit
import com.example.data.model.NovelSummary
import com.example.data.preferences.SettingsDataStore
import com.example.importexport.BackupRestoreManager
import com.example.tts.SpeakerTags
import com.example.importexport.ChapterSplitter
import com.example.importexport.SplitChapterResult
import com.example.replacement.ReplacementEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import androidx.room.withTransaction
import com.example.data.database.AppDatabase
import kotlinx.coroutines.withContext
import java.util.UUID

class NovelRepository(
    private val novelDao: NovelDao,
    private val chapterDao: ChapterDao,
    private val settingsDataStore: SettingsDataStore,
    private val database: AppDatabase? = null,
    private val annotationDao: AnnotationDao? = null,
    private val shelfDao: ShelfDao? = null
) {

    /** Runs [block] in one database transaction when a database is available. */
    private suspend fun <T> inTransaction(block: suspend () -> T): T =
        if (database != null) database.withTransaction { block() } else block()

    fun getNovelSummaries(): Flow<List<NovelSummary>> {
        return novelDao.getNovelSummaries()
    }

    fun getNovelById(novelId: String): Flow<NovelEntity?> = novelDao.getNovelById(novelId)

    suspend fun getNovelByIdSync(novelId: String): NovelEntity? = novelDao.getNovelByIdSync(novelId)

    fun getChapterSummaries(novelId: String): Flow<List<ChapterSummary>> = chapterDao.getChapterSummaries(novelId)

    suspend fun getChaptersForNovelSync(novelId: String): List<ChapterEntity> = chapterDao.getChaptersForNovelSync(novelId)

    suspend fun getFirstChapterForNovelSync(novelId: String): ChapterEntity? = chapterDao.getFirstChapterForNovelSync(novelId)

    fun getChapterById(chapterId: String): Flow<ChapterEntity?> = chapterDao.getChapterById(chapterId)

    suspend fun getChapterByIdSync(chapterId: String): ChapterEntity? = chapterDao.getChapterByIdSync(chapterId)

    suspend fun getNextChapter(novelId: String, currentOrder: Int): ChapterEntity? =
        chapterDao.getNextChapter(novelId, currentOrder)

    suspend fun getPrevChapter(novelId: String, currentOrder: Int): ChapterEntity? =
        chapterDao.getPrevChapter(novelId, currentOrder)

    suspend fun createNovel(
        title: String,
        author: String = "",
        translator: String = "",
        description: String = ""
    ): String = withContext(Dispatchers.IO) {
        val id = "n_" + System.currentTimeMillis() + "_" + UUID.randomUUID().toString().take(4)
        val novel = NovelEntity(
            id = id,
            title = title.trim(),
            author = author.trim(),
            translator = translator.trim(),
            description = description.trim(),
            createdAt = System.currentTimeMillis(),
            updatedAt = System.currentTimeMillis()
        )
        novelDao.insertNovel(novel)
        id
    }

    suspend fun createSampleNovel(): String = withContext(Dispatchers.IO) {
        val novelId = createNovel(
            title = com.example.data.sample.SampleDataGenerator.getSampleNovelTitle(),
            author = com.example.data.sample.SampleDataGenerator.getSampleNovelAuthor(),
            description = com.example.data.sample.SampleDataGenerator.getSampleNovelDescription()
        )
        val chapters = com.example.data.sample.SampleDataGenerator.generateSampleChapters()
        importChapters(novelId, chapters)
        novelId
    }

    suspend fun ensureSampleDataIfEmpty() = withContext(Dispatchers.IO) {
        if (novelDao.getNovelCountSync() == 0) {
            createSampleNovel()
        }
    }

    suspend fun updateNovel(novel: NovelEntity) = withContext(Dispatchers.IO) {
        novelDao.updateNovel(novel.copy(updatedAt = System.currentTimeMillis()))
    }

    suspend fun updateNovelMetadata(novelId: String, description: String, coverUri: String?, author: String) =
        withContext(Dispatchers.IO) {
            novelDao.updateMetadata(novelId, description, coverUri, author)
        }

    suspend fun deleteNovel(novelId: String) = withContext(Dispatchers.IO) {
        val runBlock: suspend () -> Unit = {
            chapterDao.deleteChaptersForNovel(novelId)
            novelDao.deleteNovelById(novelId)
            // Forget the cached text without loading every chapter of the novel into memory first
            ReplacementEngine.invalidateCache()
        }
        if (database != null) {
            database.withTransaction { runBlock() }
        } else {
            runBlock()
        }
    }

    suspend fun addChapter(novelId: String, title: String, content: String): String = withContext(Dispatchers.IO) { inTransaction {
        val maxOrder = chapterDao.getMaxOrderIndex(novelId) ?: -1
        val newOrder = maxOrder + 1
        val id = "c_" + System.currentTimeMillis() + "_" + UUID.randomUUID().toString().take(8)
        val wc = ChapterSplitter.countWords(content)
        val chapter = ChapterEntity(
            id = id,
            novelId = novelId,
            orderIndex = newOrder,
            title = title.ifBlank { "Chapter ${newOrder + 1}" },
            content = content,
            wordCount = wc,
            createdAt = System.currentTimeMillis(),
            updatedAt = System.currentTimeMillis()
        )
        chapterDao.insertChapter(chapter)
        touchNovelKeepingProgress(novelId, id)
        id
    } }

    /** Characters (key -> name as written) and how many tagged lines each has in the whole novel. */
    suspend fun findSpeakers(novelId: String): Pair<Map<String, String>, Map<String, Int>> = withContext(Dispatchers.IO) {
        val names = LinkedHashMap<String, String>()
        val counts = HashMap<String, Int>()
        chapterDao.getTaggedChapterContents(novelId).forEach { SpeakerTags.findNames(it, names, counts) }
        names to counts
    }

    /** Saves an edited title and text without touching read state or reading position. */
    suspend fun updateChapterText(chapter: ChapterEntity, title: String, content: String) = withContext(Dispatchers.IO) {
        inTransaction {
            chapterDao.updateChapterText(
                chapterId = chapter.id,
                title = title,
                content = content,
                wordCount = ChapterSplitter.countWords(content),
                updatedAt = System.currentTimeMillis()
            )
            touchNovelKeepingProgress(chapter.novelId, chapter.id)
        }
        ReplacementEngine.invalidateChapter(chapter.id)
    }

    /**
     * Bumps the novel's updatedAt without moving the "continue reading" pointer.
     * Only sets lastChapterId when the novel has none yet.
     */
    private suspend fun touchNovelKeepingProgress(novelId: String, fallbackChapterId: String?) {
        val existing = novelDao.getNovelByIdSync(novelId)?.lastChapterId
        novelDao.updateLastChapter(novelId, existing ?: fallbackChapterId, System.currentTimeMillis())
    }

    suspend fun deleteChapter(novelId: String, chapterId: String) = withContext(Dispatchers.IO) {
        val runBlock: suspend () -> Unit = {
            val deletedOrder = chapterDao.getChapterByIdSync(chapterId)?.orderIndex
            chapterDao.deleteChapterById(chapterId)
            ReplacementEngine.invalidateChapter(chapterId)
            val novel = novelDao.getNovelByIdSync(novelId)
            if (novel?.lastChapterId == chapterId) {
                // Nearest following chapter, else the last remaining one (no chapter text is loaded)
                val fallbackChapterId =
                    (if (deletedOrder != null) chapterDao.getFirstChapterIdFrom(novelId, deletedOrder) else null)
                        ?: chapterDao.getLastChapterId(novelId)
                novelDao.updateLastChapter(novelId, fallbackChapterId, System.currentTimeMillis())
            }
        }
        if (database != null) {
            database.withTransaction { runBlock() }
        } else {
            runBlock()
        }
    }

    suspend fun deleteChapters(novelId: String, ids: List<String>) = withContext(Dispatchers.IO) {
        if (ids.isEmpty()) return@withContext
        inTransaction {
            val idSet = ids.toSet()
            // Read novel.lastChapterId and its exact orderIndex BEFORE deleting any rows
            val novel = novelDao.getNovelByIdSync(novelId)
            val lastChapterId = novel?.lastChapterId
            val lastChapterWasDeleted = lastChapterId != null && idSet.contains(lastChapterId)
            val deletedLastOrder = if (lastChapterWasDeleted) {
                chapterDao.getChapterByIdSync(lastChapterId!!)?.orderIndex
            } else {
                null
            }

            // Delete in chunks of 500 ids to avoid SQLite variable limit
            ids.chunked(500).forEach { chunk ->
                chapterDao.deleteChaptersByIds(chunk)
            }

            // Set novel.lastChapterId to the nearest following chapter (else the last one) if it was deleted
            if (lastChapterWasDeleted) {
                val fallbackChapterId =
                    (if (deletedLastOrder != null) chapterDao.getFirstChapterIdFrom(novelId, deletedLastOrder) else null)
                        ?: chapterDao.getLastChapterId(novelId)
                novelDao.updateLastChapter(novelId, fallbackChapterId)
            }

            // Invalidate ReplacementEngine cache for each deleted chapter
            ids.forEach { id ->
                ReplacementEngine.invalidateChapter(id)
            }
        }
    }

    suspend fun toggleChapterRead(chapterId: String) = withContext(Dispatchers.IO) {
        val chapter = chapterDao.getChapterByIdSync(chapterId) ?: return@withContext
        val newRead = !chapter.read
        chapterDao.updateReadStatus(chapterId, newRead, if (newRead) System.currentTimeMillis() else null)
    }

    suspend fun setChapterRead(chapterId: String, read: Boolean) = withContext(Dispatchers.IO) {
        chapterDao.updateReadStatus(chapterId, read, if (read) System.currentTimeMillis() else null)
    }

    /** Marks every chapter of a novel as read (true) or unread (false). */
    suspend fun setAllChaptersRead(novelId: String, read: Boolean) = withContext(Dispatchers.IO) {
        chapterDao.updateReadStatusForNovel(novelId, read, if (read) System.currentTimeMillis() else null)
    }

    suspend fun updateReadingPosition(chapterId: String, paragraphIndex: Int, scrollY: Int = 0) = withContext(Dispatchers.IO) {
        chapterDao.updateReadingPosition(chapterId, paragraphIndex, scrollY)
    }

    suspend fun updateLastChapter(novelId: String, chapterId: String) = withContext(Dispatchers.IO) {
        novelDao.updateLastChapter(novelId, chapterId, System.currentTimeMillis())
    }

    suspend fun updateReplacements(novelId: String, rules: String, enabled: Boolean) = withContext(Dispatchers.IO) {
        com.example.replacement.ReplacementEngine.invalidateCache()
        novelDao.updateReplacements(novelId, rules, enabled, System.currentTimeMillis())
    }

    suspend fun importChapters(novelId: String, chapters: List<SplitChapterResult>): Int = withContext(Dispatchers.IO) {
        val startTime = System.currentTimeMillis()
        com.example.logging.AppLogger.i("Import", "importChapters started: novelId=$novelId, count=${chapters.size}")
        try {
            val entities = inTransaction {
            val currentMaxOrder = chapterDao.getMaxOrderIndex(novelId) ?: -1
            var nextOrder = currentMaxOrder + 1
            val built = chapters.map { ch ->
                ChapterEntity(
                    id = "c_" + System.currentTimeMillis() + "_" + UUID.randomUUID().toString().take(12),
                    novelId = novelId,
                    orderIndex = nextOrder++,
                    title = ch.title,
                    content = ch.content,
                    wordCount = ch.wordCount,
                    createdAt = System.currentTimeMillis(),
                    updatedAt = System.currentTimeMillis()
                )
            }
            built.chunked(500).forEach { chapterDao.insertChapters(it) }
            touchNovelKeepingProgress(novelId, built.firstOrNull()?.id)
            built
            }
            val duration = System.currentTimeMillis() - startTime
            com.example.logging.AppLogger.i("Import", "importChapters finished: inserted=${entities.size} in ${duration}ms")
            entities.size
        } catch (e: Exception) {
            com.example.logging.AppLogger.e("Import", "importChapters failed for novelId=$novelId", e)
            throw e
        }
    }

    suspend fun getRenderedChapterContent(novelId: String, chapter: ChapterEntity): String = withContext(Dispatchers.Default) {
        val novel = novelDao.getNovelByIdSync(novelId)
        val settings = settingsDataStore.settingsFlow.first()
        val rulesActive = novel != null && novel.replacementsEnabled && settings.replacementsEnabled && novel.replacements.isNotBlank()
        val rulesHash = if (rulesActive) novel!!.replacements.hashCode() else 0
        val contentHash = chapter.content.hashCode()

        val cached = com.example.replacement.ReplacementEngine.getCachedRenderedContent(chapter.id, rulesHash, contentHash)
        if (cached != null) {
            return@withContext cached
        }

        val normalized = com.example.replacement.ReplacementEngine.normalizeText(chapter.content)
        val result = if (rulesActive) {
            val rules = com.example.replacement.ReplacementEngine.parseRules(novel!!.replacements)
            com.example.replacement.ReplacementEngine.applyRules(normalized, rules)
        } else {
            normalized
        }

        com.example.replacement.ReplacementEngine.cacheRenderedContent(chapter.id, rulesHash, contentHash, result)
        result
    }

    /** Same normalisation the reader uses, then the replacement rules (if any). */
    private fun renderForExport(raw: String, rules: List<com.example.replacement.ReplacementRule>): String {
        val normalized = ReplacementEngine.normalizeText(raw)
        return if (rules.isNotEmpty()) ReplacementEngine.applyRules(normalized, rules) else normalized
    }

    suspend fun getRenderedChapters(novelId: String, chapterIds: List<String>? = null): List<ChapterEntity> = withContext(Dispatchers.Default) {
        val novel = novelDao.getNovelByIdSync(novelId) ?: return@withContext emptyList()
        val rawChapters = if (chapterIds == null) {
            chapterDao.getChaptersForNovelSync(novelId)
        } else {
            chapterIds.chunked(900).flatMap { chunk ->
                chapterDao.getChaptersByIdsSync(chunk)
            }.sortedBy { it.orderIndex }
        }
        val settings = settingsDataStore.settingsFlow.first()
        val rules = if (novel.replacementsEnabled && settings.replacementsEnabled && novel.replacements.isNotBlank()) {
            ReplacementEngine.parseRules(novel.replacements)
        } else {
            emptyList()
        }
        rawChapters.map { ch -> ch.copy(content = renderForExport(ch.content, rules)) }
    }

    suspend fun getNextDefaultChapterTitle(novelId: String): String = withContext(Dispatchers.IO) {
        // Titles only: avoids loading the full text of every chapter just to pick a number
        val titles = chapterDao.getChapterTitles(novelId)
        if (titles.isEmpty()) {
            return@withContext "Chapter 1"
        }

        var highestNumber: Int? = null

        for (title in titles) {
            val chapterMatch = CHAPTER_NUMBER_PATTERN.find(title)
            val num = if (chapterMatch != null) {
                chapterMatch.groupValues[1].toIntOrNull()
            } else {
                FALLBACK_LEADING_NUMBER_PATTERN.find(title)?.groupValues?.get(1)?.toIntOrNull()
            }

            if (num != null) {
                if (highestNumber == null || num > highestNumber) {
                    highestNumber = num
                }
            }
        }

        val nextNum = if (highestNumber != null) {
            highestNumber + 1
        } else {
            titles.size + 1
        }

        "Chapter $nextNum"
    }

    // Bookmarks, Highlights & Reading Notes
    fun observeAnnotationsForNovel(novelId: String): Flow<List<NovelAnnotationEntity>> =
        annotationDao?.observeForNovel(novelId) ?: flowOf(emptyList())

    fun observeAnnotationsForChapter(chapterId: String): Flow<List<NovelAnnotationEntity>> =
        annotationDao?.observeForChapter(chapterId) ?: flowOf(emptyList())

    fun observeAnnotationCount(novelId: String): Flow<Int> =
        annotationDao?.observeCountForNovel(novelId) ?: flowOf(0)

    /**
     * Toggles a bookmark on a paragraph. Returns true if a bookmark was created, false if removed.
     */
    suspend fun toggleParagraphBookmark(
        novelId: String,
        chapterId: String,
        paragraphIndex: Int,
        quotePreview: String
    ): Boolean = withContext(Dispatchers.IO) {
        val dao = annotationDao ?: return@withContext false
        val safeParagraphIndex = paragraphIndex.coerceAtLeast(0)
        inTransaction {
            val existing = dao.findAtParagraph(chapterId, safeParagraphIndex, NovelAnnotationEntity.TYPE_BOOKMARK)
            if (existing != null) {
                dao.deleteById(existing.id)
                false
            } else {
                val now = System.currentTimeMillis()
                dao.upsert(
                    NovelAnnotationEntity(
                        id = "bm_${now}_${UUID.randomUUID().toString().take(6)}",
                        novelId = novelId,
                        chapterId = chapterId,
                        paragraphIndex = safeParagraphIndex,
                        type = NovelAnnotationEntity.TYPE_BOOKMARK,
                        quoteText = quotePreview.trim().take(240),
                        colorKey = "amber",
                        note = "",
                        createdAt = now,
                        updatedAt = now
                    )
                )
                true
            }
        }
    }

    suspend fun addHighlight(
        novelId: String,
        chapterId: String,
        paragraphIndex: Int,
        quoteText: String,
        startOffset: Int,
        endOffset: Int,
        colorKey: String = "amber",
        note: String = ""
    ): NovelAnnotationEntity = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val entity = NovelAnnotationEntity(
            id = "hl_${now}_${UUID.randomUUID().toString().take(6)}",
            novelId = novelId,
            chapterId = chapterId,
            paragraphIndex = paragraphIndex.coerceAtLeast(0),
            type = NovelAnnotationEntity.TYPE_HIGHLIGHT,
            quoteText = quoteText.trim(),
            startOffset = startOffset.coerceAtLeast(0),
            endOffset = endOffset.coerceAtLeast(0),
            colorKey = colorKey,
            note = note.trim(),
            createdAt = now,
            updatedAt = now
        )
        annotationDao?.upsert(entity)
        entity
    }

    suspend fun updateAnnotation(annotation: NovelAnnotationEntity) = withContext(Dispatchers.IO) {
        annotationDao?.upsert(annotation.copy(updatedAt = System.currentTimeMillis()))
    }

    suspend fun deleteAnnotation(annotationId: String) = withContext(Dispatchers.IO) {
        annotationDao?.deleteById(annotationId)
    }

    // Custom Library Shelves
    fun observeShelves(): Flow<List<ShelfEntity>> =
        shelfDao?.observeShelves() ?: flowOf(emptyList())

    fun observeShelfMemberships(): Flow<List<NovelShelfCrossRef>> =
        shelfDao?.observeAllMemberships() ?: flowOf(emptyList())

    fun observeShelfIdsForNovel(novelId: String): Flow<List<String>> =
        shelfDao?.observeShelfIdsForNovel(novelId) ?: flowOf(emptyList())

    suspend fun createShelf(name: String): ShelfEntity? = withContext(Dispatchers.IO) {
        val dao = shelfDao ?: return@withContext null
        val trimmed = name.trim()
        if (trimmed.isBlank()) return@withContext null
        inTransaction {
            val now = System.currentTimeMillis()
            val nextOrder = (dao.getMaxSortOrder() ?: -1) + 1
            val shelf = ShelfEntity(
                id = "shelf_${now}_${UUID.randomUUID().toString().take(6)}",
                name = trimmed.take(40),
                sortOrder = nextOrder,
                createdAt = now
            )
            dao.upsertShelf(shelf)
            shelf
        }
    }

    suspend fun renameShelf(shelfId: String, newName: String) = withContext(Dispatchers.IO) {
        val trimmed = newName.trim()
        if (trimmed.isBlank()) return@withContext
        shelfDao?.renameShelf(shelfId, trimmed.take(40))
    }

    suspend fun deleteShelf(shelfId: String) = withContext(Dispatchers.IO) {
        shelfDao?.deleteShelf(shelfId)
    }

    /**
     * Toggles a novel's membership in a custom shelf. Returns true if added, false if removed.
     */
    suspend fun toggleNovelShelf(novelId: String, shelfId: String): Boolean = withContext(Dispatchers.IO) {
        val dao = shelfDao ?: return@withContext false
        inTransaction {
            val exists = dao.membershipCount(novelId, shelfId) > 0
            if (exists) {
                dao.removeNovelFromShelf(novelId, shelfId)
                false
            } else {
                dao.addNovelToShelf(NovelShelfCrossRef(novelId = novelId, shelfId = shelfId))
                true
            }
        }
    }

    // Full-Novel & Library-Wide Chapter Search
    suspend fun searchInNovel(
        novelId: String,
        query: String,
        maxHits: Int = 100
    ): List<NovelSearchHit> = withContext(Dispatchers.Default) {
        val needle = query.trim()
        if (needle.isEmpty()) return@withContext emptyList()
        val novel = novelDao.getNovelByIdSync(novelId) ?: return@withContext emptyList()
        val settings = settingsDataStore.settingsFlow.first()
        val rulesActive = novel.replacementsEnabled && settings.replacementsEnabled && novel.replacements.isNotBlank()
        val rules = if (rulesActive) ReplacementEngine.parseRules(novel.replacements) else emptyList()
        val isAsciiOnly = needle.all { it.code < 128 }

        // SQLite LIKE is ASCII-only case-insensitive and searches raw text before replacement rules.
        // Scan all chapters whenever replacement rules are active or the query has non-ASCII characters.
        val candidateChapters = if (rulesActive || !isAsciiOnly) {
            chapterDao.getChaptersForNovelSync(novelId)
        } else {
            chapterDao.searchChaptersInNovel(novelId, NovelSearchEngine.toLikePattern(needle))
        }

        val results = mutableListOf<NovelSearchHit>()
        for (chapter in candidateChapters) {
            if (results.size >= maxHits) break
            val rendered = renderForExport(chapter.content, rules)
            val hits = NovelSearchEngine.searchChapterText(
                novelId = novel.id,
                novelTitle = novel.title,
                chapterId = chapter.id,
                chapterTitle = chapter.title,
                chapterOrder = chapter.orderIndex,
                renderedContent = rendered,
                query = needle,
                maxHitsPerChapter = 5
            )
            for (hit in hits) {
                if (results.size >= maxHits) break
                results.add(hit)
            }
        }
        results
    }

    suspend fun searchChaptersGlobal(
        query: String,
        maxHits: Int = 80
    ): List<NovelSearchHit> = withContext(Dispatchers.Default) {
        val needle = query.trim()
        if (needle.isEmpty()) return@withContext emptyList()

        // Ordered by updatedAt DESC so recently read novels surface first.
        val novels = novelDao.getAllNovels().first()
        if (novels.isEmpty()) return@withContext emptyList()
        val novelsById = novels.associateBy { it.id }

        val settings = settingsDataStore.settingsFlow.first()
        val isAsciiOnly = needle.all { it.code < 128 }
        val rulesCache = HashMap<String, List<com.example.replacement.ReplacementRule>>()
        fun rulesFor(novel: NovelEntity): List<com.example.replacement.ReplacementRule> =
            rulesCache.getOrPut(novel.id) {
                if (novel.replacementsEnabled && settings.replacementsEnabled && novel.replacements.isNotBlank()) {
                    ReplacementEngine.parseRules(novel.replacements)
                } else {
                    emptyList()
                }
            }

        val results = mutableListOf<NovelSearchHit>()
        val seenChapterIds = HashSet<String>()

        fun scanChapter(novel: NovelEntity, chapter: ChapterEntity) {
            if (!seenChapterIds.add(chapter.id)) return
            val rendered = renderForExport(chapter.content, rulesFor(novel))
            val hits = NovelSearchEngine.searchChapterText(
                novelId = novel.id,
                novelTitle = novel.title,
                chapterId = chapter.id,
                chapterTitle = chapter.title,
                chapterOrder = chapter.orderIndex,
                renderedContent = rendered,
                query = needle,
                maxHitsPerChapter = 3
            )
            for (hit in hits) {
                if (results.size >= maxHits) break
                results.add(hit)
            }
        }

        if (isAsciiOnly) {
            // Fast SQL pre-filter for raw text matches across all novels.
            val candidates = chapterDao.searchChaptersAcrossLibrary(
                pattern = NovelSearchEngine.toLikePattern(needle),
                limit = 120
            )
            for (chapter in candidates) {
                if (results.size >= maxHits) break
                val novel = novelsById[chapter.novelId] ?: continue
                scanChapter(novel, chapter)
            }

            // Also scan novels with active replacement rules (one novel at a time) so replaced
            // character/term names match even when absent from raw chapter text.
            for (novel in novels) {
                if (results.size >= maxHits) break
                if (rulesFor(novel).isEmpty()) continue
                val chapters = chapterDao.getChaptersForNovelSync(novel.id)
                for (chapter in chapters) {
                    if (results.size >= maxHits) break
                    scanChapter(novel, chapter)
                }
            }
        } else {
            // SQLite LIKE is case-sensitive for non-ASCII Unicode characters; scan one novel at a time
            // using Kotlin's Unicode-aware case-insensitive matcher.
            for (novel in novels) {
                if (results.size >= maxHits) break
                val chapters = chapterDao.getChaptersForNovelSync(novel.id)
                for (chapter in chapters) {
                    if (results.size >= maxHits) break
                    scanChapter(novel, chapter)
                }
            }
        }

        results
    }

    /**
     * Writes the whole library to [out] without ever holding more than one novel in memory.
     * [readCover] gives the bytes of a saved cover picture so it is included in the backup.
     */
    suspend fun writeBackup(
        out: java.io.OutputStream,
        readCover: (String) -> ByteArray?,
        voiceCasts: Map<String, Map<String, String>>? = null
    ) = withContext(Dispatchers.IO) {
        val novels = novelDao.getAllNovels().first()
        val settings = settingsDataStore.settingsFlow.first()
        val appAppearance = settingsDataStore.appAppearanceFlow.first()
        val libraryGridColumns = settingsDataStore.libraryGridColumnsFlow.first()
        val hideReadChapters = settingsDataStore.hideReadChaptersFlow.first()
        val shelves = shelfDao?.getAllShelvesSync() ?: emptyList()
        val memberships = shelfDao?.getAllMembershipsSync() ?: emptyList()
        BackupRestoreManager.writeBackupStream(
            out = out,
            novels = novels,
            settings = settings,
            loadChapters = { id -> chapterDao.getChaptersForNovelSync(id) },
            readCover = readCover,
            loadAnnotations = { id -> annotationDao?.getForNovelSync(id) ?: emptyList() },
            shelves = shelves,
            shelfMemberships = memberships,
            appAppearance = appAppearance,
            libraryGridColumns = libraryGridColumns,
            hideReadChapters = hideReadChapters,
            voiceCasts = voiceCasts
        )
    }

    /**
     * Restores a backup from [input], one novel at a time. Everything happens in one database
     * transaction, so a damaged file leaves the current library untouched.
     * [saveCover] stores an embedded cover picture and returns its file address.
     */
    suspend fun restoreFromBackup(
        input: java.io.InputStream,
        saveCover: (novelId: String, bytes: ByteArray) -> String?,
        onVoiceCasts: ((Map<String, Map<String, String>>) -> Unit)? = null
    ) = withContext(Dispatchers.IO) {
        var restoredSettings: com.example.data.model.ReaderSettings? = null
        var hasTtsEngine = false
        var restoredAppearance: com.example.ui.theme.AppAppearance? = null
        var restoredGridColumns: Int? = null
        var restoredHideRead: Boolean? = null
        var restoredVoiceCasts: Map<String, Map<String, String>>? = null
        val writtenCoverUris = mutableListOf<String>()

        val trackedSaveCover: (String, ByteArray) -> String? = { novelId, bytes ->
            saveCover(novelId, bytes)?.also { uri -> writtenCoverUris.add(uri) }
        }

        val performDbRestore: suspend () -> Unit = {
            shelfDao?.deleteAllMemberships()
            shelfDao?.deleteAllShelves()
            annotationDao?.deleteAll()
            chapterDao.deleteAllChapters()
            novelDao.deleteAllNovels()
            restoredSettings = BackupRestoreManager.readBackupStream(
                input = input,
                saveCover = trackedSaveCover,
                onShelves = { shelves, memberships ->
                    if (shelves.isNotEmpty()) {
                        shelfDao?.insertShelves(shelves)
                    }
                    if (memberships.isNotEmpty()) {
                        memberships.chunked(200).forEach { shelfDao?.insertMemberships(it) }
                    }
                },
                onSettingsMetadata = { present -> hasTtsEngine = present },
                onAppSettings = { appearance, gridCols, hideRead ->
                    restoredAppearance = appearance
                    restoredGridColumns = gridCols
                    restoredHideRead = hideRead
                },
                onVoiceCasts = { casts -> restoredVoiceCasts = casts }
            ) { item ->
                novelDao.insertNovel(item.novel)
                // Insert in slices so a huge novel never builds one enormous SQL batch
                item.chapters.chunked(200).forEach { chapterDao.insertChapters(it) }
                if (item.annotations.isNotEmpty()) {
                    item.annotations.chunked(200).forEach { annotationDao?.insertAll(it) }
                }
            }
        }
        try {
            if (database != null) {
                database.withTransaction { performDbRestore() }
            } else {
                performDbRestore()
            }
        } catch (t: Throwable) {
            // Roll back any newly saved cover files so a failed restore leaves no orphaned files
            for (uriStr in writtenCoverUris) {
                try {
                    if (uriStr.startsWith("file://")) {
                        val file = java.io.File(java.net.URI(uriStr))
                        if (file.isFile) file.delete()
                    }
                } catch (_: Exception) {}
            }
            throw t
        }
        ReplacementEngine.invalidateCache()
        restoredSettings?.let { restored ->
            // Fall back to current values for older backups that omitted ttsEngine/Edge settings,
            // while still honoring an explicit ttsEngine = "" (Phone voice) when present in JSON.
            val current = settingsDataStore.settingsFlow.first()
            settingsDataStore.saveAllSettings(
                restored.copy(
                    ttsEngine = if (hasTtsEngine) restored.ttsEngine else current.ttsEngine,
                    edgeVoice = if (restored.edgeVoice.isBlank()) current.edgeVoice else restored.edgeVoice,
                    detailedLogging = current.detailedLogging,
                    // Engines and their voices are specific to this phone
                    phoneEngine = current.phoneEngine,
                    ttsVoice = current.ttsVoice
                )
            )
        }
        if (restoredAppearance != null || restoredGridColumns != null || restoredHideRead != null) {
            val appearanceToSave = restoredAppearance ?: settingsDataStore.appAppearanceFlow.first()
            settingsDataStore.restoreAppAppearance(
                appearance = appearanceToSave,
                libraryGridColumns = restoredGridColumns,
                hideReadChapters = restoredHideRead
            )
        }
        restoredVoiceCasts?.let { casts ->
            onVoiceCasts?.invoke(casts)
        }
    }

    suspend fun resetAllData() = withContext(Dispatchers.IO) {
        val runBlock: suspend () -> Unit = {
            shelfDao?.deleteAllMemberships()
            shelfDao?.deleteAllShelves()
            annotationDao?.deleteAll()
            chapterDao.deleteAllChapters()
            novelDao.deleteAllNovels()
        }
        if (database != null) {
            database.withTransaction { runBlock() }
        } else {
            runBlock()
        }
        ReplacementEngine.invalidateCache()
    }

    // Stats
    val totalNovelsCount: Flow<Int> = novelDao.getNovelCount()
    val totalChaptersCount: Flow<Int> = chapterDao.getTotalChapterCount()
    val totalReadChaptersCount: Flow<Int> = chapterDao.getTotalReadChapterCount()
    val totalWordCount: Flow<Long> = chapterDao.getTotalWordCount()

    /** Removes any orphaned chapters whose novel is no longer in the database. */
    suspend fun pruneOrphanedStats(): Int = withContext(Dispatchers.IO) {
        chapterDao.deleteOrphanedChapters()
    }

    companion object {
        private val CHAPTER_NUMBER_PATTERN =
            Regex("""(?i)\b(?:chapter|ch|chapitre|capitulo|capítulo|ch\.)\s*(\d+)\b""")
        private val FALLBACK_LEADING_NUMBER_PATTERN = Regex("""^\s*(\d+)\b""")
    }
}
