package com.example.importexport

import com.example.data.database.entities.ChapterEntity
import com.example.data.database.entities.NovelAnnotationEntity
import com.example.data.database.entities.NovelEntity
import com.example.data.database.entities.NovelShelfCrossRef
import com.example.data.database.entities.ShelfEntity
import com.example.data.model.ReaderSettings
import com.example.ui.theme.AppAppearance
import com.example.ui.theme.AppFontPreset
import com.example.ui.theme.AppThemeMode
import com.example.ui.theme.LightPalette
import com.example.ui.theme.MattePalette
import android.util.Base64
import android.util.JsonReader
import android.util.JsonToken
import android.util.JsonWriter
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

data class BackupAppSettings(
    val appAppearance: AppAppearance = AppAppearance(),
    val libraryGridColumns: Int? = null,
    val hideReadChapters: Boolean? = null
)

data class BackupData(
    val novels: List<NovelWithChaptersBackup>,
    val settings: ReaderSettings?,
    val shelves: List<ShelfEntity> = emptyList(),
    val shelfMemberships: List<NovelShelfCrossRef> = emptyList(),
    val appSettings: BackupAppSettings? = null,
    val voiceCasts: Map<String, Map<String, String>> = emptyMap()
)

data class NovelWithChaptersBackup(
    val novel: NovelEntity,
    val chapters: List<ChapterEntity>,
    val annotations: List<NovelAnnotationEntity> = emptyList()
)

object BackupRestoreManager {

    private fun formatUtcTimestamp(): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date())
    }

    private fun fallbackNovelId(): String =
        "n_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(8)}"

    private fun fallbackChapterId(): String =
        "c_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(8)}"

    private fun fallbackAnnotationId(): String =
        "ann_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(8)}"

    fun generateBackupJson(
        novelsWithChapters: List<NovelWithChaptersBackup>,
        settings: ReaderSettings,
        shelves: List<ShelfEntity> = emptyList(),
        shelfMemberships: List<NovelShelfCrossRef> = emptyList(),
        appAppearance: AppAppearance? = null,
        libraryGridColumns: Int? = null,
        hideReadChapters: Boolean? = null,
        voiceCasts: Map<String, Map<String, String>>? = null
    ): String {
        val root = JSONObject()
        root.put("app", "MTLVault")
        root.put("version", 1)
        root.put("exportedAt", formatUtcTimestamp())

        val dataObj = JSONObject()

        // Novels
        val novelsArray = JSONArray()
        for (item in novelsWithChapters) {
            val novelObj = JSONObject()
            novelObj.put("id", item.novel.id)
            novelObj.put("title", item.novel.title)
            novelObj.put("author", item.novel.author)
            novelObj.put("translator", item.novel.translator)
            novelObj.put("description", item.novel.description)
            novelObj.put("cover", item.novel.coverUri ?: "")
            novelObj.put("lastChapterId", item.novel.lastChapterId ?: "")
            novelObj.put("replacements", item.novel.replacements)
            novelObj.put("replacementsEnabled", item.novel.replacementsEnabled)
            novelObj.put("createdAt", item.novel.createdAt)
            novelObj.put("updatedAt", item.novel.updatedAt)

            val chaptersArray = JSONArray()
            val progressObj = JSONObject()
            for (ch in item.chapters) {
                val chObj = JSONObject()
                chObj.put("id", ch.id)
                chObj.put("title", ch.title)
                chObj.put("content", ch.content)
                chObj.put("wordCount", ch.wordCount)
                chObj.put("read", ch.read)
                chObj.put("readAt", ch.readAt ?: JSONObject.NULL)
                chObj.put("scrollPosition", ch.scrollPosition)
                chObj.put("readingParagraphIndex", ch.readingParagraphIndex)
                chObj.put("createdAt", ch.createdAt)
                chObj.put("updatedAt", ch.updatedAt)
                chaptersArray.put(chObj)

                if (ch.scrollPosition > 0) {
                    progressObj.put(ch.id, ch.scrollPosition)
                }
            }
            novelObj.put("chapters", chaptersArray)
            novelObj.put("progress", progressObj)
            if (item.annotations.isNotEmpty()) {
                val annArray = JSONArray()
                for (ann in item.annotations) {
                    val annObj = JSONObject()
                    annObj.put("id", ann.id)
                    annObj.put("chapterId", ann.chapterId)
                    annObj.put("paragraphIndex", ann.paragraphIndex)
                    annObj.put("type", ann.type)
                    annObj.put("quoteText", ann.quoteText)
                    annObj.put("startOffset", ann.startOffset)
                    annObj.put("endOffset", ann.endOffset)
                    annObj.put("colorKey", ann.colorKey)
                    annObj.put("note", ann.note)
                    annObj.put("createdAt", ann.createdAt)
                    annObj.put("updatedAt", ann.updatedAt)
                    annArray.put(annObj)
                }
                novelObj.put("annotations", annArray)
            }
            novelsArray.put(novelObj)
        }
        dataObj.put("novels", novelsArray)

        // Settings (non-secret API settings included; API keys are NEVER written to backups)
        val settingsObj = JSONObject()
        settingsObj.put("theme", settings.theme)
        settingsObj.put("fontSize", settings.fontSize)
        settingsObj.put("lineHeight", settings.lineHeight.toDouble())
        settingsObj.put("fontFamily", settings.fontFamily)
        settingsObj.put("maxWidth", settings.maxWidth)
        settingsObj.put("ttsRate", settings.ttsRate.toDouble())
        settingsObj.put("ttsPitch", settings.ttsPitch.toDouble())
        settingsObj.put("ttsVoice", settings.ttsVoice)
        settingsObj.put("ttsEngine", settings.ttsEngine)
        settingsObj.put("apiType", settings.effectiveApiType)
        settingsObj.put("apiUrl", settings.apiUrl)
        settingsObj.put("openaiModel", settings.openaiModel)
        settingsObj.put("openaiVoice", settings.openaiVoice)
        settingsObj.put("geminiModel", settings.geminiModel)
        settingsObj.put("geminiVoice", settings.geminiVoice)
        settingsObj.put("edgeVoice", settings.edgeVoice)
        settingsObj.put("edgeWifiOnly", settings.edgeWifiOnly)
        settingsObj.put("continueReading", settings.continueReading)
        settingsObj.put("replacementsEnabled", settings.replacementsEnabled)
        settingsObj.put("splitLongParagraphs", settings.splitLongParagraphs)
        settingsObj.put("readerWarmth", settings.readerWarmth.toDouble())
        settingsObj.put("ttsSpotlight", settings.ttsSpotlight)
        dataObj.put("settings", settingsObj)

        if (appAppearance != null) {
            val appearanceObj = JSONObject()
            appearanceObj.put("themeMode", appAppearance.themeMode.key)
            appearanceObj.put("mattePalette", appAppearance.mattePalette.key)
            appearanceObj.put("lightPalette", appAppearance.lightPalette.key)
            appearanceObj.put("fontPreset", appAppearance.fontPreset.key)
            appearanceObj.put("dynamicColor", appAppearance.dynamicColor)
            dataObj.put("appAppearance", appearanceObj)
        }
        if (libraryGridColumns != null) {
            dataObj.put("libraryGridColumns", libraryGridColumns)
        }
        if (hideReadChapters != null) {
            dataObj.put("hideReadChapters", hideReadChapters)
        }
        if (!voiceCasts.isNullOrEmpty()) {
            val castsObj = JSONObject()
            for ((provider, entries) in voiceCasts) {
                if (entries.isEmpty()) continue
                val providerObj = JSONObject()
                for ((k, v) in entries) {
                    providerObj.put(k, v)
                }
                castsObj.put(provider, providerObj)
            }
            if (castsObj.length() > 0) {
                dataObj.put("voiceCasts", castsObj)
            }
        }

        if (shelves.isNotEmpty()) {
            val shelvesArray = JSONArray()
            for (shelf in shelves) {
                val sObj = JSONObject()
                sObj.put("id", shelf.id)
                sObj.put("name", shelf.name)
                sObj.put("sortOrder", shelf.sortOrder)
                sObj.put("createdAt", shelf.createdAt)
                shelvesArray.put(sObj)
            }
            dataObj.put("shelves", shelvesArray)
        }

        if (shelfMemberships.isNotEmpty()) {
            val membershipsArray = JSONArray()
            for (ref in shelfMemberships) {
                val mObj = JSONObject()
                mObj.put("novelId", ref.novelId)
                mObj.put("shelfId", ref.shelfId)
                mObj.put("addedAt", ref.addedAt)
                membershipsArray.put(mObj)
            }
            dataObj.put("shelfMemberships", membershipsArray)
        }

        root.put("data", dataObj)
        return root.toString(2)
    }

    fun parseBackupJson(jsonString: String): BackupData {
        val root = JSONObject(jsonString)
        val dataObj = when {
            root.has("data") -> root.getJSONObject("data")
            root.has("novels") -> root
            else -> throw IllegalArgumentException("This file is not a valid MTL Vault backup (no \"novels\" list found).")
        }
        if (!dataObj.has("novels")) {
            throw IllegalArgumentException("This file is not a valid MTL Vault backup (no \"novels\" list found).")
        }

        val novelsList = mutableListOf<NovelWithChaptersBackup>()
        if (dataObj.has("novels")) {
            val novelsArray = dataObj.getJSONArray("novels")
            for (i in 0 until novelsArray.length()) {
                val novelObj = novelsArray.getJSONObject(i)
                val novelId = novelObj.optString("id", "").takeIf { it.isNotBlank() } ?: fallbackNovelId()
                val novel = NovelEntity(
                    id = novelId,
                    title = novelObj.optString("title", "Untitled Novel"),
                    author = novelObj.optString("author", ""),
                    translator = novelObj.optString("translator", ""),
                    description = novelObj.optString("description", ""),
                    coverUri = novelObj.optString("cover").takeIf { it.isNotBlank() },
                    lastChapterId = novelObj.optString("lastChapterId").takeIf { it.isNotBlank() },
                    replacements = novelObj.optString("replacements", ""),
                    replacementsEnabled = novelObj.optBoolean("replacementsEnabled", true),
                    createdAt = novelObj.optLong("createdAt", System.currentTimeMillis()),
                    updatedAt = novelObj.optLong("updatedAt", System.currentTimeMillis())
                )

                val progressObj = novelObj.optJSONObject("progress")

                val chaptersList = mutableListOf<ChapterEntity>()
                if (novelObj.has("chapters")) {
                    val chaptersArray = novelObj.getJSONArray("chapters")
                    for (j in 0 until chaptersArray.length()) {
                        val chObj = chaptersArray.getJSONObject(j)
                        val chId = chObj.optString("id", "").takeIf { it.isNotBlank() } ?: fallbackChapterId()
                        val rawScroll = chObj.optInt("scrollPosition", 0)
                        val savedProgress = if (progressObj != null && progressObj.has(chId) && !progressObj.isNull(chId)) {
                            progressObj.optInt(chId, rawScroll)
                        } else {
                            rawScroll
                        }
                        val readingParagraphIndex = chObj.optInt("readingParagraphIndex", 0)
                        val content = chObj.optString("content", "")
                        val wc = if (chObj.has("wordCount")) chObj.getInt("wordCount") else ChapterSplitter.countWords(content)

                        val chapter = ChapterEntity(
                            id = chId,
                            novelId = novelId,
                            orderIndex = j,
                            title = chObj.optString("title", "Chapter ${j + 1}"),
                            content = content,
                            wordCount = wc,
                            scrollPosition = savedProgress,
                            readingParagraphIndex = readingParagraphIndex,
                            read = chObj.optBoolean("read", false),
                            readAt = if (chObj.isNull("readAt")) null else chObj.optLong("readAt"),
                            createdAt = chObj.optLong("createdAt", System.currentTimeMillis()),
                            updatedAt = chObj.optLong("updatedAt", System.currentTimeMillis())
                        )
                        chaptersList.add(chapter)
                    }
                }
                val annotationsList = mutableListOf<NovelAnnotationEntity>()
                if (novelObj.has("annotations")) {
                    val annArray = novelObj.getJSONArray("annotations")
                    for (k in 0 until annArray.length()) {
                        val annObj = annArray.getJSONObject(k)
                        val chId = annObj.optString("chapterId", "")
                        if (chId.isBlank()) continue
                        annotationsList.add(
                            NovelAnnotationEntity(
                                id = annObj.optString("id", "").takeIf { it.isNotBlank() } ?: fallbackAnnotationId(),
                                novelId = novelId,
                                chapterId = chId,
                                paragraphIndex = annObj.optInt("paragraphIndex", 0),
                                type = annObj.optString("type", NovelAnnotationEntity.TYPE_HIGHLIGHT),
                                quoteText = annObj.optString("quoteText", ""),
                                startOffset = annObj.optInt("startOffset", 0),
                                endOffset = annObj.optInt("endOffset", 0),
                                colorKey = annObj.optString("colorKey", "amber"),
                                note = annObj.optString("note", ""),
                                createdAt = annObj.optLong("createdAt", System.currentTimeMillis()),
                                updatedAt = annObj.optLong("updatedAt", System.currentTimeMillis())
                            )
                        )
                    }
                }
                novelsList.add(NovelWithChaptersBackup(novel, chaptersList, annotationsList))
            }
        }

        var parsedSettings: ReaderSettings? = null
        if (dataObj.has("settings")) {
            val sObj = dataObj.getJSONObject("settings")
            val rawEngine = sObj.optString("ttsEngine", "")
            val rawApiType = sObj.optString("apiType", "")
            val effectiveType = when {
                rawApiType == "gemini" -> "gemini"
                rawApiType == "openai" -> "openai"
                rawEngine == "gemini" -> "gemini"
                else -> "openai"
            }
            parsedSettings = ReaderSettings(
                theme = sObj.optString("theme", "light"),
                fontSize = sObj.optInt("fontSize", 18),
                lineHeight = sObj.optDouble("lineHeight", 1.75).toFloat(),
                fontFamily = sObj.optString("fontFamily", "serif"),
                maxWidth = sObj.optInt("maxWidth", 720),
                ttsRate = sObj.optDouble("ttsRate", 1.0).toFloat(),
                ttsPitch = sObj.optDouble("ttsPitch", 1.0).toFloat(),
                ttsVoice = sObj.optString("ttsVoice", ""),
                ttsEngine = rawEngine,
                apiType = effectiveType,
                apiUrl = sObj.optString("apiUrl", ""),
                openaiModel = sObj.optString("openaiModel", ""),
                openaiVoice = sObj.optString("openaiVoice", ""),
                geminiModel = sObj.optString("geminiModel", ""),
                geminiVoice = sObj.optString("geminiVoice", ""),
                edgeVoice = sObj.optString("edgeVoice", ""),
                edgeWifiOnly = sObj.optBoolean("edgeWifiOnly", false),
                continueReading = sObj.optBoolean("continueReading", true),
                replacementsEnabled = sObj.optBoolean("replacementsEnabled", true),
                splitLongParagraphs = sObj.optString("splitLongParagraphs", "medium"),
                readerWarmth = sObj.optDouble("readerWarmth", 0.0).toFloat().coerceIn(0f, 0.30f),
                ttsSpotlight = sObj.optBoolean("ttsSpotlight", true)
            )
        }

        val parsedAppearance = dataObj.optJSONObject("appAppearance")?.let { aObj ->
            AppAppearance(
                themeMode = AppThemeMode.fromKey(aObj.optString("themeMode", "")),
                mattePalette = MattePalette.fromKey(aObj.optString("mattePalette", "")),
                fontPreset = AppFontPreset.fromKey(aObj.optString("fontPreset", "")),
                dynamicColor = aObj.optBoolean("dynamicColor", false),
                lightPalette = LightPalette.fromKey(aObj.optString("lightPalette", ""))
            )
        }
        val parsedGridCols = if (dataObj.has("libraryGridColumns") && !dataObj.isNull("libraryGridColumns")) {
            dataObj.optInt("libraryGridColumns")
        } else null
        val parsedHideRead = if (dataObj.has("hideReadChapters") && !dataObj.isNull("hideReadChapters")) {
            dataObj.optBoolean("hideReadChapters")
        } else null
        val parsedAppSettings = if (parsedAppearance != null || parsedGridCols != null || parsedHideRead != null) {
            BackupAppSettings(
                appAppearance = parsedAppearance ?: AppAppearance(),
                libraryGridColumns = parsedGridCols,
                hideReadChapters = parsedHideRead
            )
        } else null

        val parsedVoiceCasts = LinkedHashMap<String, Map<String, String>>()
        dataObj.optJSONObject("voiceCasts")?.let { castsObj ->
            val providers = castsObj.keys()
            while (providers.hasNext()) {
                val provider = providers.next()
                val providerObj = castsObj.optJSONObject(provider) ?: continue
                val map = LinkedHashMap<String, String>()
                val keys = providerObj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    if (!providerObj.isNull(key)) {
                        map[key] = providerObj.optString(key, "")
                    }
                }
                if (map.isNotEmpty()) {
                    parsedVoiceCasts[provider] = map
                }
            }
        }

        val parsedShelves = mutableListOf<ShelfEntity>()
        if (dataObj.has("shelves")) {
            val shelvesArray = dataObj.getJSONArray("shelves")
            for (i in 0 until shelvesArray.length()) {
                val sObj = shelvesArray.getJSONObject(i)
                val shelfId = sObj.optString("id", "").trim()
                val shelfName = sObj.optString("name", "").trim()
                if (shelfId.isBlank() || shelfName.isBlank()) continue
                parsedShelves.add(
                    ShelfEntity(
                        id = shelfId,
                        name = shelfName,
                        sortOrder = sObj.optInt("sortOrder", i),
                        createdAt = sObj.optLong("createdAt", System.currentTimeMillis())
                    )
                )
            }
        }

        val validNovelIds = novelsList.mapTo(HashSet()) { it.novel.id }
        val validShelfIds = parsedShelves.mapTo(HashSet()) { it.id }
        val parsedMemberships = mutableListOf<NovelShelfCrossRef>()
        if (dataObj.has("shelfMemberships")) {
            val membershipsArray = dataObj.getJSONArray("shelfMemberships")
            for (i in 0 until membershipsArray.length()) {
                val mObj = membershipsArray.getJSONObject(i)
                val novelId = mObj.optString("novelId", "").trim()
                val shelfId = mObj.optString("shelfId", "").trim()
                if (novelId in validNovelIds && shelfId in validShelfIds) {
                    parsedMemberships.add(
                        NovelShelfCrossRef(
                            novelId = novelId,
                            shelfId = shelfId,
                            addedAt = mObj.optLong("addedAt", System.currentTimeMillis())
                        )
                    )
                }
            }
        }

        return BackupData(
            novels = novelsList,
            settings = parsedSettings,
            shelves = parsedShelves,
            shelfMemberships = parsedMemberships,
            appSettings = parsedAppSettings,
            voiceCasts = parsedVoiceCasts
        )
    }

    // ====================================================================================
    // Streaming backup / restore. Only one novel is held in memory at a time, so large
    // libraries don't run out of memory. The file format is the same as generateBackupJson,
    // with two optional extra novel fields: "coverData" (base64) and "coverExt".
    // ====================================================================================

    private const val MAX_COVER_BYTES = 6 * 1024 * 1024
    // Base64 expands binary data by 4/3 (plus optional whitespace/padding).
    private const val MAX_COVER_BASE64_CHARS = (MAX_COVER_BYTES / 3 + 2) * 4 + 1024

    /**
     * Writes a backup straight to [out]. [loadChapters] is asked for one novel's chapters at a
     * time, and [readCover] returns the bytes of a novel's saved cover (or null) so the picture
     * travels with the backup.
     */
    suspend fun writeBackupStream(
        out: OutputStream,
        novels: List<NovelEntity>,
        settings: ReaderSettings,
        loadChapters: suspend (String) -> List<ChapterEntity>,
        readCover: (String) -> ByteArray?,
        loadAnnotations: suspend (String) -> List<NovelAnnotationEntity> = { emptyList() },
        shelves: List<ShelfEntity> = emptyList(),
        shelfMemberships: List<NovelShelfCrossRef> = emptyList(),
        appAppearance: AppAppearance? = null,
        libraryGridColumns: Int? = null,
        hideReadChapters: Boolean? = null,
        voiceCasts: Map<String, Map<String, String>>? = null
    ) {
        val writer = JsonWriter(OutputStreamWriter(out, Charsets.UTF_8).buffered())
        writer.beginObject()
        writer.name("app").value("MTLVault")
        writer.name("version").value(1)
        writer.name("exportedAt").value(formatUtcTimestamp())
        writer.name("data").beginObject()
        writer.name("novels").beginArray()
        for (novel in novels) {
            val chapters = loadChapters(novel.id)
            val annotations = loadAnnotations(novel.id)
            writer.beginObject()
            writer.name("id").value(novel.id)
            writer.name("title").value(novel.title)
            writer.name("author").value(novel.author)
            writer.name("translator").value(novel.translator)
            writer.name("description").value(novel.description)
            writer.name("cover").value(novel.coverUri ?: "")
            novel.coverUri?.let { uri ->
                readCover(uri)?.takeIf { it.size <= MAX_COVER_BYTES }?.let { bytes ->
                    writer.name("coverData").value(Base64.encodeToString(bytes, Base64.NO_WRAP))
                    writer.name("coverExt").value("jpg")
                }
            }
            writer.name("lastChapterId").value(novel.lastChapterId ?: "")
            writer.name("replacements").value(novel.replacements)
            writer.name("replacementsEnabled").value(novel.replacementsEnabled)
            writer.name("createdAt").value(novel.createdAt)
            writer.name("updatedAt").value(novel.updatedAt)
            writer.name("chapters").beginArray()
            for (ch in chapters) {
                writer.beginObject()
                writer.name("id").value(ch.id)
                writer.name("title").value(ch.title)
                writer.name("content").value(ch.content)
                writer.name("wordCount").value(ch.wordCount)
                writer.name("read").value(ch.read)
                writer.name("readAt")
                if (ch.readAt != null) writer.value(ch.readAt) else writer.nullValue()
                writer.name("scrollPosition").value(ch.scrollPosition)
                writer.name("readingParagraphIndex").value(ch.readingParagraphIndex)
                writer.name("createdAt").value(ch.createdAt)
                writer.name("updatedAt").value(ch.updatedAt)
                writer.endObject()
            }
            writer.endArray()
            writer.name("progress").beginObject()
            for (ch in chapters) {
                if (ch.scrollPosition > 0) writer.name(ch.id).value(ch.scrollPosition)
            }
            writer.endObject()
            if (annotations.isNotEmpty()) {
                writer.name("annotations").beginArray()
                for (ann in annotations) {
                    writer.beginObject()
                    writer.name("id").value(ann.id)
                    writer.name("chapterId").value(ann.chapterId)
                    writer.name("paragraphIndex").value(ann.paragraphIndex)
                    writer.name("type").value(ann.type)
                    writer.name("quoteText").value(ann.quoteText)
                    writer.name("startOffset").value(ann.startOffset)
                    writer.name("endOffset").value(ann.endOffset)
                    writer.name("colorKey").value(ann.colorKey)
                    writer.name("note").value(ann.note)
                    writer.name("createdAt").value(ann.createdAt)
                    writer.name("updatedAt").value(ann.updatedAt)
                    writer.endObject()
                }
                writer.endArray()
            }
            writer.endObject()
        }
        writer.endArray()
        // Non-secret API settings included; API keys are NEVER written to backups
        writer.name("settings").beginObject()
        writer.name("theme").value(settings.theme)
        writer.name("fontSize").value(settings.fontSize)
        writer.name("lineHeight").value(settings.lineHeight.toDouble())
        writer.name("fontFamily").value(settings.fontFamily)
        writer.name("maxWidth").value(settings.maxWidth)
        writer.name("ttsRate").value(settings.ttsRate.toDouble())
        writer.name("ttsPitch").value(settings.ttsPitch.toDouble())
        writer.name("ttsVoice").value(settings.ttsVoice)
        writer.name("ttsEngine").value(settings.ttsEngine)
        writer.name("apiType").value(settings.effectiveApiType)
        writer.name("apiUrl").value(settings.apiUrl)
        writer.name("openaiModel").value(settings.openaiModel)
        writer.name("openaiVoice").value(settings.openaiVoice)
        writer.name("geminiModel").value(settings.geminiModel)
        writer.name("geminiVoice").value(settings.geminiVoice)
        writer.name("edgeVoice").value(settings.edgeVoice)
        writer.name("edgeWifiOnly").value(settings.edgeWifiOnly)
        writer.name("continueReading").value(settings.continueReading)
        writer.name("replacementsEnabled").value(settings.replacementsEnabled)
        writer.name("splitLongParagraphs").value(settings.splitLongParagraphs)
        writer.name("readerWarmth").value(settings.readerWarmth.toDouble())
        writer.name("ttsSpotlight").value(settings.ttsSpotlight)
        writer.endObject()
        if (appAppearance != null) {
            writer.name("appAppearance").beginObject()
            writer.name("themeMode").value(appAppearance.themeMode.key)
            writer.name("mattePalette").value(appAppearance.mattePalette.key)
            writer.name("lightPalette").value(appAppearance.lightPalette.key)
            writer.name("fontPreset").value(appAppearance.fontPreset.key)
            writer.name("dynamicColor").value(appAppearance.dynamicColor)
            writer.endObject()
        }
        if (libraryGridColumns != null) {
            writer.name("libraryGridColumns").value(libraryGridColumns)
        }
        if (hideReadChapters != null) {
            writer.name("hideReadChapters").value(hideReadChapters)
        }
        if (!voiceCasts.isNullOrEmpty()) {
            val nonEmptyProviders = voiceCasts.filterValues { it.isNotEmpty() }
            if (nonEmptyProviders.isNotEmpty()) {
                writer.name("voiceCasts").beginObject()
                for ((provider, entries) in nonEmptyProviders) {
                    writer.name(provider).beginObject()
                    for ((k, v) in entries) {
                        writer.name(k).value(v)
                    }
                    writer.endObject()
                }
                writer.endObject()
            }
        }
        if (shelves.isNotEmpty()) {
            writer.name("shelves").beginArray()
            for (shelf in shelves) {
                writer.beginObject()
                writer.name("id").value(shelf.id)
                writer.name("name").value(shelf.name)
                writer.name("sortOrder").value(shelf.sortOrder)
                writer.name("createdAt").value(shelf.createdAt)
                writer.endObject()
            }
            writer.endArray()
        }
        if (shelfMemberships.isNotEmpty()) {
            writer.name("shelfMemberships").beginArray()
            for (ref in shelfMemberships) {
                writer.beginObject()
                writer.name("novelId").value(ref.novelId)
                writer.name("shelfId").value(ref.shelfId)
                writer.name("addedAt").value(ref.addedAt)
                writer.endObject()
            }
            writer.endArray()
        }
        writer.endObject()
        writer.endObject()
        writer.flush()
        writer.close()
    }

    /**
     * Reads a backup from [input] one novel at a time, calling [onNovel] for each. [saveCover]
     * turns embedded cover bytes into a saved file address. Returns the backup's settings, if any.
     * Throws IllegalArgumentException when the file is not a backup.
     */
    suspend fun readBackupStream(
        input: InputStream,
        saveCover: (novelId: String, bytes: ByteArray) -> String?,
        onShelves: suspend (List<ShelfEntity>, List<NovelShelfCrossRef>) -> Unit = { _, _ -> },
        onSettingsMetadata: ((hasTtsEngine: Boolean) -> Unit)? = null,
        onAppSettings: (suspend (AppAppearance?, Int?, Boolean?) -> Unit)? = null,
        onVoiceCasts: ((Map<String, Map<String, String>>) -> Unit)? = null,
        onNovel: suspend (NovelWithChaptersBackup) -> Unit
    ): ReaderSettings? {
        val reader = JsonReader(InputStreamReader(input, Charsets.UTF_8).buffered())
        var settings: ReaderSettings? = null
        var sawNovels = false
        val seenNovelIds = HashSet<String>()
        val parsedShelves = mutableListOf<ShelfEntity>()
        val parsedMemberships = mutableListOf<NovelShelfCrossRef>()
        var parsedAppearance: AppAppearance? = null
        var parsedGridColumns: Int? = null
        var parsedHideReadChapters: Boolean? = null
        val parsedVoiceCasts = LinkedHashMap<String, Map<String, String>>()
        try {
            if (reader.peek() != JsonToken.BEGIN_OBJECT) throw notABackup()
            suspend fun readNovelsArray() {
                if (reader.peek() != JsonToken.BEGIN_ARRAY) throw notABackup()
                sawNovels = true
                reader.beginArray()
                var index = 0
                while (reader.hasNext()) {
                    if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                        throw IllegalArgumentException("Invalid backup format: novel entry must be an object.")
                    }
                    val item = readNovel(reader, index++, saveCover)
                    seenNovelIds.add(item.novel.id)
                    onNovel(item)
                }
                reader.endArray()
            }
            suspend fun readData() {
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "novels" -> readNovelsArray()
                        "settings" -> settings = readSettings(reader, onSettingsMetadata)
                        "appAppearance" -> parsedAppearance = readAppAppearance(reader)
                        "libraryGridColumns" -> parsedGridColumns = readNullableInt(reader)
                        "hideReadChapters" -> parsedHideReadChapters = readNullableBoolean(reader)
                        "voiceCasts" -> readVoiceCastsObject(reader, parsedVoiceCasts)
                        "shelves" -> readShelvesArray(reader, parsedShelves)
                        "shelfMemberships" -> readShelfMembershipsArray(reader, parsedMemberships)
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
            }
            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "data" -> {
                        if (reader.peek() != JsonToken.BEGIN_OBJECT) throw notABackup()
                        readData()
                    }
                    "novels" -> readNovelsArray()
                    "settings" -> settings = readSettings(reader, onSettingsMetadata)
                    "appAppearance" -> parsedAppearance = readAppAppearance(reader)
                    "libraryGridColumns" -> parsedGridColumns = readNullableInt(reader)
                    "hideReadChapters" -> parsedHideReadChapters = readNullableBoolean(reader)
                    "voiceCasts" -> readVoiceCastsObject(reader, parsedVoiceCasts)
                    "shelves" -> readShelvesArray(reader, parsedShelves)
                    "shelfMemberships" -> readShelfMembershipsArray(reader, parsedMemberships)
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
        } catch (e: java.io.EOFException) {
            throw IllegalArgumentException("The backup file is empty or incomplete.")
        } catch (e: android.util.MalformedJsonException) {
            throw IllegalArgumentException("The backup file is damaged or is not an MTL Vault backup.")
        } finally {
            try { reader.close() } catch (_: Exception) {}
        }
        if (!sawNovels) throw notABackup()
        if (parsedShelves.isNotEmpty() || parsedMemberships.isNotEmpty()) {
            val validShelfIds = parsedShelves.mapTo(HashSet()) { it.id }
            val validMemberships = parsedMemberships.filter {
                it.novelId in seenNovelIds && it.shelfId in validShelfIds
            }
            onShelves(parsedShelves, validMemberships)
        }
        if (parsedAppearance != null || parsedGridColumns != null || parsedHideReadChapters != null) {
            onAppSettings?.invoke(parsedAppearance, parsedGridColumns, parsedHideReadChapters)
        }
        if (parsedVoiceCasts.isNotEmpty()) {
            onVoiceCasts?.invoke(parsedVoiceCasts)
        }
        return settings
    }

    private fun readAppAppearance(reader: JsonReader): AppAppearance? {
        if (reader.peek() != JsonToken.BEGIN_OBJECT) {
            reader.skipValue()
            return null
        }
        var themeMode = AppThemeMode.SYSTEM
        var mattePalette = MattePalette.CHARCOAL
        var lightPalette = LightPalette.WARM_LINEN
        var fontPreset = AppFontPreset.EDITORIAL
        var dynamicColor = false
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "themeMode" -> themeMode = AppThemeMode.fromKey(reader.stringOrNull())
                "mattePalette" -> mattePalette = MattePalette.fromKey(reader.stringOrNull())
                "lightPalette" -> lightPalette = LightPalette.fromKey(reader.stringOrNull())
                "fontPreset" -> fontPreset = AppFontPreset.fromKey(reader.stringOrNull())
                "dynamicColor" -> dynamicColor = reader.boolOr(false)
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        return AppAppearance(
            themeMode = themeMode,
            mattePalette = mattePalette,
            fontPreset = fontPreset,
            dynamicColor = dynamicColor,
            lightPalette = lightPalette
        )
    }

    private fun readNullableInt(reader: JsonReader): Int? = when (reader.peek()) {
        JsonToken.NULL -> { reader.nextNull(); null }
        JsonToken.NUMBER, JsonToken.STRING -> {
            val raw = reader.nextString()
            raw.toLongOrNull()?.toInt() ?: raw.toDoubleOrNull()?.takeIf { it.isFinite() }?.toInt()
        }
        else -> { reader.skipValue(); null }
    }

    private fun readNullableBoolean(reader: JsonReader): Boolean? = when (reader.peek()) {
        JsonToken.NULL -> { reader.nextNull(); null }
        JsonToken.BOOLEAN -> reader.nextBoolean()
        else -> { reader.skipValue(); null }
    }

    private fun readVoiceCastsObject(
        reader: JsonReader,
        out: MutableMap<String, Map<String, String>>
    ) {
        if (reader.peek() != JsonToken.BEGIN_OBJECT) {
            reader.skipValue()
            return
        }
        reader.beginObject()
        while (reader.hasNext()) {
            val provider = reader.nextName()
            if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                reader.skipValue()
                continue
            }
            val map = LinkedHashMap<String, String>()
            reader.beginObject()
            while (reader.hasNext()) {
                val key = reader.nextName()
                val value = reader.stringOrNull()
                if (value != null) {
                    map[key] = value
                }
            }
            reader.endObject()
            if (map.isNotEmpty()) {
                out[provider] = map
            }
        }
        reader.endObject()
    }

    private fun readShelvesArray(reader: JsonReader, out: MutableList<ShelfEntity>) {
        if (reader.peek() != JsonToken.BEGIN_ARRAY) {
            reader.skipValue()
            return
        }
        reader.beginArray()
        var index = 0
        while (reader.hasNext()) {
            if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                reader.skipValue()
                continue
            }
            var id: String? = null
            var name: String? = null
            var sortOrder = index
            var createdAt = System.currentTimeMillis()
            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "id" -> id = reader.stringOrNull()
                    "name" -> name = reader.stringOrNull()
                    "sortOrder" -> sortOrder = reader.longOr(index.toLong()).toInt()
                    "createdAt" -> createdAt = reader.longOr(createdAt)
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
            val cleanId = id?.trim().orEmpty()
            val cleanName = name?.trim().orEmpty()
            if (cleanId.isNotBlank() && cleanName.isNotBlank()) {
                out.add(ShelfEntity(id = cleanId, name = cleanName, sortOrder = sortOrder, createdAt = createdAt))
            }
            index++
        }
        reader.endArray()
    }

    private fun readShelfMembershipsArray(reader: JsonReader, out: MutableList<NovelShelfCrossRef>) {
        if (reader.peek() != JsonToken.BEGIN_ARRAY) {
            reader.skipValue()
            return
        }
        reader.beginArray()
        while (reader.hasNext()) {
            if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                reader.skipValue()
                continue
            }
            var novelId: String? = null
            var shelfId: String? = null
            var addedAt = System.currentTimeMillis()
            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "novelId" -> novelId = reader.stringOrNull()
                    "shelfId" -> shelfId = reader.stringOrNull()
                    "addedAt" -> addedAt = reader.longOr(addedAt)
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
            val cleanNovelId = novelId?.trim().orEmpty()
            val cleanShelfId = shelfId?.trim().orEmpty()
            if (cleanNovelId.isNotBlank() && cleanShelfId.isNotBlank()) {
                out.add(NovelShelfCrossRef(novelId = cleanNovelId, shelfId = cleanShelfId, addedAt = addedAt))
            }
        }
        reader.endArray()
    }

    private fun notABackup() =
        IllegalArgumentException("This file is not a valid MTL Vault backup (no \"novels\" list found).")

    private fun JsonReader.stringOrNull(): String? = when (peek()) {
        JsonToken.NULL -> { nextNull(); null }
        JsonToken.STRING -> nextString()
        JsonToken.NUMBER -> nextString()
        JsonToken.BOOLEAN -> nextBoolean().toString()
        else -> { skipValue(); null }
    }

    private fun JsonReader.longOr(default: Long): Long = when (peek()) {
        JsonToken.NUMBER, JsonToken.STRING -> {
            val raw = nextString()
            raw.toLongOrNull()
                ?: raw.toDoubleOrNull()?.takeIf { it.isFinite() }?.toLong()
                ?: default
        }
        JsonToken.NULL -> { nextNull(); default }
        else -> { skipValue(); default }
    }

    private fun JsonReader.boolOr(default: Boolean): Boolean = when (peek()) {
        JsonToken.BOOLEAN -> nextBoolean()
        JsonToken.NULL -> { nextNull(); default }
        else -> { skipValue(); default }
    }

    private fun JsonReader.doubleOr(default: Double): Double = when (peek()) {
        JsonToken.NUMBER, JsonToken.STRING -> {
            nextString().toDoubleOrNull()?.takeIf { it.isFinite() } ?: default
        }
        JsonToken.NULL -> { nextNull(); default }
        else -> { skipValue(); default }
    }

    private fun readNovel(
        reader: JsonReader,
        index: Int,
        saveCover: (String, ByteArray) -> String?
    ): NovelWithChaptersBackup {
        var id: String? = null
        var title = "Untitled Novel"
        var author = ""
        var translator = ""
        var description = ""
        var cover: String? = null
        var coverData: String? = null
        var lastChapterId: String? = null
        var replacements = ""
        var replacementsEnabled = true
        var createdAt = System.currentTimeMillis()
        var updatedAt = System.currentTimeMillis()
        var progress: Map<String, Int>? = null
        val rawChapters = mutableListOf<ChapterEntity>()
        val rawAnnotations = mutableListOf<NovelAnnotationEntity>()

        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "id" -> id = reader.stringOrNull()
                "title" -> title = reader.stringOrNull() ?: title
                "author" -> author = reader.stringOrNull() ?: ""
                "translator" -> translator = reader.stringOrNull() ?: ""
                "description" -> description = reader.stringOrNull() ?: ""
                "cover" -> cover = reader.stringOrNull()
                "coverData" -> coverData = reader.stringOrNull()
                "lastChapterId" -> lastChapterId = reader.stringOrNull()
                "replacements" -> replacements = reader.stringOrNull() ?: ""
                "replacementsEnabled" -> replacementsEnabled = reader.boolOr(true)
                "createdAt" -> createdAt = reader.longOr(createdAt)
                "updatedAt" -> updatedAt = reader.longOr(updatedAt)
                "progress" -> {
                    if (reader.peek() == JsonToken.BEGIN_OBJECT) {
                        val map = HashMap<String, Int>()
                        reader.beginObject()
                        while (reader.hasNext()) {
                            val key = reader.nextName()
                            map[key] = reader.longOr(0).toInt()
                        }
                        reader.endObject()
                        progress = map
                    } else reader.skipValue()
                }
                "chapters" -> {
                    if (reader.peek() != JsonToken.BEGIN_ARRAY) {
                        throw IllegalArgumentException("Invalid backup format: \"chapters\" must be a list.")
                    }
                    reader.beginArray()
                    var j = 0
                    while (reader.hasNext()) {
                        if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                            throw IllegalArgumentException("Invalid backup format: chapter entry must be an object.")
                        }
                        rawChapters.add(readChapter(reader, j++))
                    }
                    reader.endArray()
                }
                "annotations" -> {
                    if (reader.peek() == JsonToken.BEGIN_ARRAY) {
                        reader.beginArray()
                        var k = 0
                        while (reader.hasNext()) {
                            readAnnotation(reader, k++)?.let { rawAnnotations.add(it) }
                        }
                        reader.endArray()
                    } else reader.skipValue()
                }
                else -> reader.skipValue()
            }
        }
        reader.endObject()

        val novelId = id?.takeIf { it.isNotBlank() } ?: fallbackNovelId()
        var coverUri = cover?.takeIf { it.isNotBlank() }
        val rawCoverData = coverData
        if (!rawCoverData.isNullOrBlank() && rawCoverData.length <= MAX_COVER_BASE64_CHARS) {
            try {
                val bytes = Base64.decode(rawCoverData, Base64.DEFAULT)
                if (bytes.size <= MAX_COVER_BYTES) {
                    saveCover(novelId, bytes)?.let { coverUri = it }
                }
            } catch (_: IllegalArgumentException) {
                // A damaged cover must not stop the restore; keep whatever address was stored.
            } catch (_: OutOfMemoryError) {
                // An oversized cover must not crash the restore.
            }
        }
        val novel = NovelEntity(
            id = novelId,
            title = title,
            author = author,
            translator = translator,
            description = description,
            coverUri = coverUri,
            lastChapterId = lastChapterId?.takeIf { it.isNotBlank() },
            replacements = replacements,
            replacementsEnabled = replacementsEnabled,
            createdAt = createdAt,
            updatedAt = updatedAt
        )
        val progressMap = progress
        val chapters = rawChapters.map { ch ->
            val scrollPos = if (progressMap != null && progressMap.containsKey(ch.id)) {
                progressMap[ch.id] ?: ch.scrollPosition
            } else {
                ch.scrollPosition
            }
            ch.copy(
                novelId = novelId,
                scrollPosition = scrollPos
            )
        }
        val validChapterIds = chapters.mapTo(HashSet()) { it.id }
        val annotations = rawAnnotations
            .filter { it.chapterId in validChapterIds }
            .map { it.copy(novelId = novelId) }
        return NovelWithChaptersBackup(novel, chapters, annotations)
    }

    private fun readAnnotation(reader: JsonReader, index: Int): NovelAnnotationEntity? {
        if (reader.peek() != JsonToken.BEGIN_OBJECT) {
            reader.skipValue()
            return null
        }
        var id: String? = null
        var chapterId = ""
        var paragraphIndex = 0
        var type = NovelAnnotationEntity.TYPE_HIGHLIGHT
        var quoteText = ""
        var startOffset = 0
        var endOffset = 0
        var colorKey = "amber"
        var note = ""
        var createdAt = System.currentTimeMillis()
        var updatedAt = System.currentTimeMillis()

        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "id" -> id = reader.stringOrNull()
                "chapterId" -> chapterId = reader.stringOrNull() ?: ""
                "paragraphIndex" -> paragraphIndex = reader.longOr(0).toInt()
                "type" -> type = reader.stringOrNull() ?: type
                "quoteText" -> quoteText = reader.stringOrNull() ?: ""
                "startOffset" -> startOffset = reader.longOr(0).toInt()
                "endOffset" -> endOffset = reader.longOr(0).toInt()
                "colorKey" -> colorKey = reader.stringOrNull() ?: colorKey
                "note" -> note = reader.stringOrNull() ?: ""
                "createdAt" -> createdAt = reader.longOr(createdAt)
                "updatedAt" -> updatedAt = reader.longOr(updatedAt)
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        if (chapterId.isBlank()) return null
        return NovelAnnotationEntity(
            id = id?.takeIf { it.isNotBlank() } ?: fallbackAnnotationId(),
            novelId = "",
            chapterId = chapterId,
            paragraphIndex = paragraphIndex.coerceAtLeast(0),
            type = type,
            quoteText = quoteText,
            startOffset = startOffset.coerceAtLeast(0),
            endOffset = endOffset.coerceAtLeast(0),
            colorKey = colorKey,
            note = note,
            createdAt = createdAt,
            updatedAt = updatedAt
        )
    }

    private fun readChapter(reader: JsonReader, j: Int): ChapterEntity {
        var id: String? = null
        var title = "Chapter ${j + 1}"
        var content = ""
        var wordCount: Int? = null
        var read = false
        var readAt: Long? = null
        var scroll = 0
        var para = 0
        var createdAt = System.currentTimeMillis()
        var updatedAt = System.currentTimeMillis()
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "id" -> id = reader.stringOrNull()
                "title" -> title = reader.stringOrNull() ?: title
                "content" -> content = reader.stringOrNull() ?: ""
                "wordCount" -> wordCount = reader.longOr(-1).toInt().takeIf { it >= 0 }
                "read" -> read = reader.boolOr(false)
                "readAt" -> readAt = if (reader.peek() == JsonToken.NULL) { reader.nextNull(); null } else reader.longOr(0)
                "scrollPosition" -> scroll = reader.longOr(0).toInt()
                "readingParagraphIndex" -> para = reader.longOr(0).toInt()
                "createdAt" -> createdAt = reader.longOr(createdAt)
                "updatedAt" -> updatedAt = reader.longOr(updatedAt)
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        return ChapterEntity(
            id = id?.takeIf { it.isNotBlank() } ?: fallbackChapterId(),
            novelId = "",
            orderIndex = j,
            title = title,
            content = content,
            wordCount = wordCount ?: ChapterSplitter.countWords(content),
            scrollPosition = scroll,
            readingParagraphIndex = para,
            read = read,
            readAt = readAt,
            createdAt = createdAt,
            updatedAt = updatedAt
        )
    }

    private fun readSettings(
        reader: JsonReader,
        onSettingsMetadata: ((hasTtsEngine: Boolean) -> Unit)? = null
    ): ReaderSettings? {
        if (reader.peek() != JsonToken.BEGIN_OBJECT) { reader.skipValue(); return null }
        var theme = "light"; var fontSize = 18; var lineHeight = 1.75; var fontFamily = "serif"
        var maxWidth = 720; var ttsRate = 1.0; var ttsPitch = 1.0; var ttsVoice = ""
        var ttsEngine = ""; var hasTtsEngine = false
        var apiType = ""; var apiUrl = ""
        var openaiModel = ""; var openaiVoice = ""
        var geminiModel = ""; var geminiVoice = ""
        var edgeVoice = ""; var edgeWifiOnly = false
        var continueReading = true; var replacementsEnabled = true; var split = "medium"
        var readerWarmth = 0.0; var ttsSpotlight = true
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "theme" -> theme = reader.stringOrNull() ?: theme
                "fontSize" -> fontSize = reader.longOr(fontSize.toLong()).toInt()
                "lineHeight" -> lineHeight = reader.doubleOr(lineHeight)
                "fontFamily" -> fontFamily = reader.stringOrNull() ?: fontFamily
                "maxWidth" -> maxWidth = reader.longOr(maxWidth.toLong()).toInt()
                "ttsRate" -> ttsRate = reader.doubleOr(ttsRate)
                "ttsPitch" -> ttsPitch = reader.doubleOr(ttsPitch)
                "ttsVoice" -> ttsVoice = reader.stringOrNull() ?: ""
                "ttsEngine" -> {
                    hasTtsEngine = true
                    ttsEngine = reader.stringOrNull() ?: ""
                }
                "apiType" -> apiType = reader.stringOrNull() ?: ""
                "apiUrl" -> apiUrl = reader.stringOrNull() ?: ""
                "openaiModel" -> openaiModel = reader.stringOrNull() ?: ""
                "openaiVoice" -> openaiVoice = reader.stringOrNull() ?: ""
                "geminiModel" -> geminiModel = reader.stringOrNull() ?: ""
                "geminiVoice" -> geminiVoice = reader.stringOrNull() ?: ""
                "edgeVoice" -> edgeVoice = reader.stringOrNull() ?: ""
                "edgeWifiOnly" -> edgeWifiOnly = reader.boolOr(false)
                "continueReading" -> continueReading = reader.boolOr(true)
                "replacementsEnabled" -> replacementsEnabled = reader.boolOr(true)
                "splitLongParagraphs" -> split = reader.stringOrNull() ?: split
                "readerWarmth" -> readerWarmth = reader.doubleOr(0.0)
                "ttsSpotlight" -> ttsSpotlight = reader.boolOr(true)
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        onSettingsMetadata?.invoke(hasTtsEngine)
        val effectiveType = when {
            apiType == "gemini" -> "gemini"
            apiType == "openai" -> "openai"
            ttsEngine == "gemini" -> "gemini"
            else -> "openai"
        }
        return ReaderSettings(
            theme = theme,
            fontSize = fontSize,
            lineHeight = lineHeight.toFloat(),
            fontFamily = fontFamily,
            maxWidth = maxWidth,
            ttsRate = ttsRate.toFloat(),
            ttsPitch = ttsPitch.toFloat(),
            ttsVoice = ttsVoice,
            ttsEngine = ttsEngine,
            apiType = effectiveType,
            apiUrl = apiUrl,
            openaiModel = openaiModel,
            openaiVoice = openaiVoice,
            geminiModel = geminiModel,
            geminiVoice = geminiVoice,
            edgeVoice = edgeVoice,
            edgeWifiOnly = edgeWifiOnly,
            continueReading = continueReading,
            replacementsEnabled = replacementsEnabled,
            splitLongParagraphs = split,
            readerWarmth = readerWarmth.toFloat().coerceIn(0f, 0.30f),
            ttsSpotlight = ttsSpotlight
        )
    }
}
