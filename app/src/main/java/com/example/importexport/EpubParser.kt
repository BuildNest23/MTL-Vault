package com.example.importexport

import android.content.Context
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.regex.Pattern
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

data class EpubBook(
    val title: String,
    val author: String,
    val description: String,
    val chapters: List<SplitChapterResult>
)

object EpubParser {

    private const val MAX_EPUB_FILE_BYTES = 100L * 1024 * 1024 // 100 MB
    private const val MAX_ENTRY_BYTES = 10L * 1024 * 1024 // 10 MB per ZIP entry
    private const val MAX_TOTAL_DECOMPRESSED_BYTES = 80L * 1024 * 1024 // 80 MB total

    private val ROOTFILE_PATTERN = Pattern.compile(
        "<rootfile\\b[^>]*?\\sfull-path\\s*=\\s*[\"']([^\"']+)[\"'][^>]*?>",
        Pattern.CASE_INSENSITIVE
    )
    private val ITEM_ID_HREF_PATTERN = Pattern.compile(
        "<item\\b[^>]*?\\sid\\s*=\\s*[\"']([^\"']+)[\"'][^>]*?\\shref\\s*=\\s*[\"']([^\"']+)[\"'][^>]*?>",
        Pattern.CASE_INSENSITIVE
    )
    private val ITEM_HREF_ID_PATTERN = Pattern.compile(
        "<item\\b[^>]*?\\shref\\s*=\\s*[\"']([^\"']+)[\"'][^>]*?\\sid\\s*=\\s*[\"']([^\"']+)[\"'][^>]*?>",
        Pattern.CASE_INSENSITIVE
    )
    private val SPINE_ITEMREF_PATTERN = Pattern.compile(
        "<itemref\\b[^>]*?\\sidref\\s*=\\s*[\"']([^\"']+)[\"'][^>]*?>",
        Pattern.CASE_INSENSITIVE
    )
    private val HEADING_PATTERN = Pattern.compile(
        "<h([1-2])\\b[^>]*>(.*?)</h\\1>",
        Pattern.CASE_INSENSITIVE or Pattern.DOTALL
    )
    private val TITLE_PATTERN = Pattern.compile(
        "<title\\b[^>]*>(.*?)</title>",
        Pattern.CASE_INSENSITIVE or Pattern.DOTALL
    )
    private val HTML_TAG_REGEX = Regex("<[^>]+>")
    private val SCRIPT_REGEX = Regex("(?is)<script\\b[^>]*>.*?</script>")
    private val STYLE_REGEX = Regex("(?is)<style\\b[^>]*>.*?</style>")
    private val HEAD_REGEX = Regex("(?is)<head\\b[^>]*>.*?</head>")
    private val TITLE_REMOVE_REGEX = Regex("(?is)<title\\b[^>]*>.*?</title>")
    private val COMMENT_REGEX = Regex("(?s)<!--.*?-->")
    private val FIRST_HEADING_REGEX = Regex("(?is)<h([1-2])\\b[^>]*>.*?</h\\1>")
    private val BR_REGEX = Regex("(?i)<br\\s*/?>")
    private val BLOCK_END_REGEX = Regex("(?i)</(p|div|h[1-6]|li|blockquote)>")
    private val WHITESPACE_REGEX = Regex("\\s+")
    private val DEC_ENTITY_REGEX = Regex("&#(\\d+);")
    private val HEX_ENTITY_REGEX = Regex("&#[xX]([0-9a-fA-F]+);")

    fun isEpubFile(fileNameOrPath: String?): Boolean {
        return fileNameOrPath?.lowercase()?.endsWith(".epub") == true
    }

    fun parseEpub(context: Context, uri: Uri): EpubBook {
        val tempFile = File.createTempFile("import_", ".epub", context.cacheDir)
        try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                tempFile.outputStream().use { output ->
                    val buffer = ByteArray(8192)
                    var totalCopied = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        totalCopied += read
                        if (totalCopied > MAX_EPUB_FILE_BYTES) {
                            throw IllegalArgumentException("EPUB file exceeds maximum supported size (100 MB).")
                        }
                        output.write(buffer, 0, read)
                    }
                }
            } ?: throw IllegalStateException("Could not open input stream for URI: $uri")

            return parseEpubFile(tempFile)
        } finally {
            if (tempFile.exists()) {
                tempFile.delete()
            }
        }
    }

    fun parseEpubFile(file: File): EpubBook {
        val zipFile = ZipFile(file)
        try {
            // Index all ZIP entries once for O(1) case-insensitive normalized lookup
            val entryIndex = HashMap<String, ZipEntry>()
            val entriesEnum = zipFile.entries()
            while (entriesEnum.hasMoreElements()) {
                val entry = entriesEnum.nextElement()
                val normKey = normalizePath(entry.name).removePrefix("/").lowercase()
                entryIndex.putIfAbsent(normKey, entry)
            }

            val totalBytesRead = LongArray(1)

            // 1. Locate OPF file path from META-INF/container.xml
            val containerEntry = findZipEntry(zipFile, entryIndex, "META-INF/container.xml")
                ?: throw IllegalArgumentException("Invalid EPUB: META-INF/container.xml not found")

            val containerXml = readEntryText(zipFile, containerEntry, totalBytesRead)
            val rawOpfPath = extractOpfPath(containerXml)
                ?: throw IllegalArgumentException("Invalid EPUB: could not find rootfile in container.xml")
            val opfPath = normalizePath(unescapeXmlAttr(rawOpfPath))

            val opfEntry = findZipEntry(zipFile, entryIndex, opfPath)
                ?: throw IllegalArgumentException("Invalid EPUB: OPF file not found at $opfPath")

            val opfXml = readEntryText(zipFile, opfEntry, totalBytesRead)
            val opfDir = if (opfPath.contains('/')) opfPath.substringBeforeLast('/') + "/" else ""

            // 2. Parse metadata
            val title = extractTagContent(opfXml, "dc:title").ifBlank { file.nameWithoutExtension }
            val author = extractTagContent(opfXml, "dc:creator")
            val description = extractTagContent(opfXml, "dc:description")

            // 3. Parse manifest (id -> href)
            val manifestMap = mutableMapOf<String, String>()
            val manifestOrderSet = LinkedHashSet<String>()
            val itemMatcher = ITEM_ID_HREF_PATTERN.matcher(opfXml)
            while (itemMatcher.find()) {
                val id = itemMatcher.group(1)?.let { unescapeXmlAttr(it) }
                val href = itemMatcher.group(2)?.let { unescapeXmlAttr(it) }
                if (id != null && href != null) {
                    manifestMap[id] = href
                    manifestOrderSet.add(href)
                }
            }
            // Also check reversed attribute order href then id
            val itemMatcherRev = ITEM_HREF_ID_PATTERN.matcher(opfXml)
            while (itemMatcherRev.find()) {
                val href = itemMatcherRev.group(1)?.let { unescapeXmlAttr(it) }
                val id = itemMatcherRev.group(2)?.let { unescapeXmlAttr(it) }
                if (id != null && href != null && !manifestMap.containsKey(id)) {
                    manifestMap[id] = href
                    manifestOrderSet.add(href)
                }
            }
            val manifestOrder = manifestOrderSet.toList()

            // 4. Parse spine order
            val spineIds = mutableListOf<String>()
            val spineMatcher = SPINE_ITEMREF_PATTERN.matcher(opfXml)
            while (spineMatcher.find()) {
                val idref = spineMatcher.group(1)?.let { unescapeXmlAttr(it) }
                if (idref != null) {
                    spineIds.add(idref)
                }
            }

            // 5. Read chapters in spine order (or fallback to manifest HTML items if spine is empty/missing)
            val targetHrefs = if (spineIds.isNotEmpty()) {
                spineIds.mapNotNull { manifestMap[it] }
            } else {
                manifestOrder.filter { href ->
                    val lower = href.lowercase()
                    (lower.endsWith(".xhtml") || lower.endsWith(".html") || lower.endsWith(".htm")) &&
                        !lower.contains("toc.") && !lower.contains("nav.")
                }.ifEmpty {
                    manifestOrder.filter { href ->
                        val lower = href.lowercase()
                        lower.endsWith(".xhtml") || lower.endsWith(".html") || lower.endsWith(".htm")
                    }
                }
            }

            val chapters = mutableListOf<SplitChapterResult>()
            var chapterIndex = 1

            fun processHrefs(hrefs: List<String>) {
                for (rawHref in hrefs) {
                    // Clean anchor tags if href contains '#'
                    val cleanHref = if (rawHref.contains('#')) rawHref.substringBefore('#') else rawHref
                    // Escape "+" first: URLDecoder would otherwise turn it into a space (file names are not form data)
                    val decodedHref = try {
                        java.net.URLDecoder.decode(cleanHref.replace("+", "%2B"), "UTF-8")
                    } catch (e: IllegalArgumentException) {
                        cleanHref
                    }
                    val fullPath = if (decodedHref.startsWith("/")) {
                        normalizePath(decodedHref.removePrefix("/"))
                    } else {
                        normalizePath(opfDir + decodedHref)
                    }

                    val entry = findZipEntry(zipFile, entryIndex, fullPath) ?: continue

                    val html = readEntryText(zipFile, entry, totalBytesRead)
                    val (chapterTitle, chapterText) = parseHtmlChapter(html, "Chapter $chapterIndex")

                    if (chapterText.isNotBlank()) {
                        val finalTitle = if (chapterTitle.isNotBlank()) chapterTitle else "Chapter $chapterIndex"
                        chapters.add(
                            SplitChapterResult(
                                title = finalTitle,
                                content = chapterText,
                                wordCount = ChapterSplitter.countWords(chapterText)
                            )
                        )
                        chapterIndex++
                    }
                }
            }

            processHrefs(targetHrefs)

            // If spine was non-empty but failed to find chapters, fallback to manifest items
            if (chapters.isEmpty() && spineIds.isNotEmpty()) {
                val fallbackHrefs = manifestOrder.filter { href ->
                    val lower = href.lowercase()
                    (lower.endsWith(".xhtml") || lower.endsWith(".html") || lower.endsWith(".htm")) &&
                        !lower.contains("toc.") && !lower.contains("nav.")
                }.ifEmpty {
                    manifestOrder.filter { href ->
                        val lower = href.lowercase()
                        lower.endsWith(".xhtml") || lower.endsWith(".html") || lower.endsWith(".htm")
                    }
                }
                processHrefs(fallbackHrefs)
            }

            return EpubBook(
                title = cleanHtmlEntities(title),
                author = cleanHtmlEntities(author),
                description = cleanHtmlEntities(description),
                chapters = chapters
            )
        } finally {
            try {
                zipFile.close()
            } catch (e: Exception) {
                // Ignore
            }
        }
    }

    /**
     * Reads a single ZIP entry with strict per-entry and cumulative decompression bounds
     * so malformed or hostile EPUBs (Zip Bombs) cannot exhaust device memory.
     */
    private fun readEntryText(zipFile: ZipFile, entry: ZipEntry, totalBytesRead: LongArray): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var entryBytes = 0L
        zipFile.getInputStream(entry).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                entryBytes += read
                if (entryBytes > MAX_ENTRY_BYTES) {
                    throw IllegalArgumentException("EPUB entry '${entry.name}' exceeds maximum supported size (10 MB).")
                }
                totalBytesRead[0] += read
                if (totalBytesRead[0] > MAX_TOTAL_DECOMPRESSED_BYTES) {
                    throw IllegalArgumentException("EPUB decompressed content exceeds maximum supported size (80 MB).")
                }
                out.write(buffer, 0, read)
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun unescapeXmlAttr(input: String): String {
        if (!input.contains('&')) return input
        return input
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&#39;", "'")
            .replace("&amp;", "&")
    }

    private fun extractOpfPath(containerXml: String): String? {
        val matcher = ROOTFILE_PATTERN.matcher(containerXml)
        return if (matcher.find()) matcher.group(1) else null
    }

    private fun extractTagContent(xml: String, tagName: String): String {
        val pattern = Pattern.compile("<$tagName\\b[^>]*>(.*?)</$tagName>", Pattern.CASE_INSENSITIVE or Pattern.DOTALL)
        val matcher = pattern.matcher(xml)
        return if (matcher.find()) {
            matcher.group(1)?.replace(HTML_TAG_REGEX, "")?.trim() ?: ""
        } else {
            ""
        }
    }

    private fun parseHtmlChapter(html: String, defaultTitle: String): Pair<String, String> {
        // Extract title from <h1>, <h2> or <title>
        var title = ""
        val h1Matcher = HEADING_PATTERN.matcher(html)
        if (h1Matcher.find()) {
            title = h1Matcher.group(2)?.replace(HTML_TAG_REGEX, "")?.trim() ?: ""
        }
        if (title.isBlank()) {
            val titleMatcher = TITLE_PATTERN.matcher(html)
            if (titleMatcher.find()) {
                title = titleMatcher.group(1)?.replace(HTML_TAG_REGEX, "")?.trim() ?: ""
            }
        }

        // Clean text formatting
        var text = html
        // Remove <script> and <style>
        text = text.replace(SCRIPT_REGEX, "")
        text = text.replace(STYLE_REGEX, "")
        // Remove <head> (its <title> text would otherwise leak into the body) and comments
        text = text.replace(HEAD_REGEX, "")
        text = text.replace(TITLE_REMOVE_REGEX, "")
        text = text.replace(COMMENT_REGEX, "")
        // Remove the first heading: it is already used as the chapter title and the
        // reader renders the title separately, so keeping it would duplicate it.
        text = text.replaceFirst(FIRST_HEADING_REGEX, "")

        // Replace line break tags
        text = text.replace(BR_REGEX, "\n")
        text = text.replace(BLOCK_END_REGEX, "\n\n")

        // Strip remaining HTML tags
        text = text.replace(HTML_TAG_REGEX, "")

        // Unescape entities
        text = cleanHtmlEntities(text)

        // Normalize multiple spaces/newlines
        val paragraphs = text.lines()
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .toMutableList()

        val finalTitle = cleanHtmlEntities(title).ifBlank { defaultTitle }

        // Drop leading lines that merely repeat the chapter title (e.g. "<p>Chapter 2448</p>"
        // or a heading that was not h1/h2), so the title is only shown once by the reader.
        val normTitle = normalizeForCompare(finalTitle)
        while (paragraphs.isNotEmpty() && normalizeForCompare(paragraphs.first()) == normTitle) {
            paragraphs.removeAt(0)
        }

        val cleanContent = paragraphs.joinToString("\n\n")

        return Pair(finalTitle, cleanContent)
    }

    private fun normalizeForCompare(s: String): String =
        s.trim().trimStart('#').trim().replace(WHITESPACE_REGEX, " ").lowercase()

    fun cleanHtmlEntities(input: String): String {
        if (!input.contains('&') && !input.contains('\u00A0')) return input
        // "&amp;" is decoded LAST so "&amp;lt;" correctly becomes "&lt;" and not "<".
        var s = input
            .replace("\u00A0", " ")
            .replace("&nbsp;", " ")
            .replace("&ensp;", " ")
            .replace("&emsp;", " ")
            .replace("&thinsp;", " ")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&#39;", "'")
            .replace("&mdash;", "—")
            .replace("&ndash;", "–")
            .replace("&hellip;", "…")
            .replace("&lsquo;", "‘")
            .replace("&rsquo;", "’")
            .replace("&ldquo;", "“")
            .replace("&rdquo;", "”")

        // Numeric entities &#123; (code points, so emoji above U+FFFF work)
        s = s.replace(DEC_ENTITY_REGEX) { match ->
            codePointToString(match.groupValues[1].toIntOrNull(), match.value)
        }
        // Hex entities &#x1F;
        s = s.replace(HEX_ENTITY_REGEX) { match ->
            codePointToString(match.groupValues[1].toIntOrNull(16), match.value)
        }
        return s.replace("&amp;", "&").replace("\u00A0", " ")
    }

    private fun codePointToString(cp: Int?, original: String): String {
        if (cp == null || cp == 0 || !Character.isValidCodePoint(cp) || cp in 0xD800..0xDFFF) return original
        return String(Character.toChars(cp))
    }

    private fun findZipEntry(
        zipFile: ZipFile,
        entryIndex: Map<String, ZipEntry>,
        targetPath: String
    ): ZipEntry? {
        val normTarget = normalizePath(targetPath).removePrefix("/")
        zipFile.getEntry(normTarget)?.let { return it }
        zipFile.getEntry(normTarget.replace('/', '\\'))?.let { return it }
        return entryIndex[normTarget.lowercase()]
    }

    private fun normalizePath(path: String): String {
        val normalized = path.replace('\\', '/')
        val parts = normalized.split('/')
        val stack = mutableListOf<String>()
        for (part in parts) {
            when (part) {
                "", "." -> continue
                ".." -> if (stack.isNotEmpty()) stack.removeAt(stack.size - 1)
                else -> stack.add(part)
            }
        }
        return stack.joinToString("/")
    }
}
