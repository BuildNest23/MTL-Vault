package com.example.data.remote

import android.text.Html
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Metadata found online for a novel. */
data class NovelMetadata(
    val title: String,
    val description: String,
    val coverUrl: String?,
    val author: String
)

/**
 * Free AniList GraphQL client (no API key required) used to look up a novel's
 * cover image and description by title.
 */
object AniListClient {

    private const val ENDPOINT = "https://graphql.anilist.co"
    private const val MAX_IMAGE_BYTES = 10L * 1024L * 1024L // 10 MB

    private val BRACKETED_REGEX = Regex("\\(.*?\\)|\\[.*?]")
    private val BR_TAG_REGEX = Regex("(?i)<br\\s*/?>")
    private val MULTI_NEWLINE_REGEX = Regex("\n{3,}")
    private val NON_WORD_REGEX = Regex("[^\\p{L}\\p{N}]+")

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private const val QUERY = """
        query (${'$'}search: String) {
          Page(perPage: 15) {
            media(search: ${'$'}search, type: MANGA, sort: SEARCH_MATCH) {
              format
              title { romaji english native }
              synonyms
              description(asHtml: false)
              coverImage { extraLarge large }
              staff(perPage: 3) { edges { role node { name { full } } } }
            }
          }
        }
    """

    /** Tries AniList first, then Jikan (MyAnimeList). Returns null if nothing similar was found. */
    suspend fun search(title: String): NovelMetadata? {
        val clean = title.replace(BRACKETED_REGEX, " ").trim().ifBlank { title.trim() }
        var aniListRateLimited = false
        val aniListResult = try {
            searchAniList(clean)
        } catch (e: CancellationException) {
            throw e
        } catch (_: RateLimitException) {
            aniListRateLimited = true
            null
        } catch (_: IOException) {
            null
        } catch (_: Exception) {
            null
        }
        aniListResult?.let { return it }
        return try {
            searchJikan(clean)
        } catch (e: CancellationException) {
            throw e
        } catch (e: RateLimitException) {
            if (aniListRateLimited) throw e else null
        } catch (_: IOException) {
            null
        }
    }

    private suspend fun Call.awaitResponse(): Response = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation {
            try {
                cancel()
            } catch (_: Throwable) {}
        }
        enqueue(object : Callback {
            override fun onResponse(call: Call, response: Response) {
                if (cont.isActive) {
                    cont.resume(response)
                } else {
                    response.close()
                }
            }

            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) {
                    cont.resumeWithException(e)
                }
            }
        })
    }

    private suspend fun searchAniList(title: String): NovelMetadata? = withContext(Dispatchers.IO) {
        val query = title.trim()
        if (query.isEmpty()) return@withContext null

        val body = JSONObject()
            .put("query", QUERY)
            .put("variables", JSONObject().put("search", query))
            .toString()
            .toRequestBody("application/json".toMediaType())

        val request = Request.Builder()
            .url(ENDPOINT)
            .header("Accept", "application/json")
            .post(body)
            .build()

        client.newCall(request).awaitResponse().use { response ->
            if (response.code == 429) throw RateLimitException()
            if (!response.isSuccessful) return@withContext null
            val json = JSONObject(response.body?.string() ?: return@withContext null)
            val media = json.optJSONObject("data")
                ?.optJSONObject("Page")
                ?.optJSONArray("media") ?: return@withContext null

            var best: JSONObject? = null
            var bestScore = 0.0
            for (i in 0 until media.length()) {
                val item = media.getJSONObject(i)
                var score = scoreMatch(query, item)
                // Prefer real novels over manga/manhua adaptations when titles match equally well.
                if (item.optNonNullString("format") == "NOVEL") score += 0.05
                if (score > bestScore) {
                    bestScore = score
                    best = item
                }
            }
            // Ignore weak matches so we never attach a wrong cover.
            if (best == null || bestScore < 0.6) return@withContext null
            toMetadata(best)
        }
    }

    private suspend fun searchJikan(title: String): NovelMetadata? = withContext(Dispatchers.IO) {
        val url = okhttp3.HttpUrl.Builder()
            .scheme("https").host("api.jikan.moe")
            .addPathSegments("v4/manga")
            .addQueryParameter("q", title)
            .addQueryParameter("limit", "10")
            .build()
        val request = Request.Builder().url(url).header("Accept", "application/json").build()
        client.newCall(request).awaitResponse().use { response ->
            if (response.code == 429) throw RateLimitException()
            if (!response.isSuccessful) return@withContext null
            val data = JSONObject(response.body?.string() ?: return@withContext null)
                .optJSONArray("data") ?: return@withContext null

            var best: JSONObject? = null
            var bestScore = 0.0
            for (i in 0 until data.length()) {
                val item = data.getJSONObject(i)
                val names = mutableListOf<String>()
                listOf("title", "title_english").forEach { k ->
                    item.optNonNullString(k).takeIf { it.isNotBlank() }?.let(names::add)
                }
                item.optJSONArray("titles")?.let { arr ->
                    for (j in 0 until arr.length()) {
                        arr.optJSONObject(j)?.optNonNullString("title")
                            ?.takeIf { it.isNotBlank() }
                            ?.let(names::add)
                    }
                }
                var score = names.maxOfOrNull { similarity(title, it) } ?: 0.0
                if (item.optNonNullString("type").contains("novel", ignoreCase = true)) score += 0.05
                if (score > bestScore) { bestScore = score; best = item }
            }
            if (best == null || bestScore < 0.6) return@withContext null

            val jpg = best.optJSONObject("images")?.optJSONObject("jpg")
            val cover = jpg?.optNonNullString("large_image_url").orEmpty()
                .ifBlank { jpg?.optNonNullString("image_url").orEmpty() }
            val author = best.optJSONArray("authors")?.optJSONObject(0)?.optNonNullString("name").orEmpty()
                .split(",").map { it.trim() }.filter { it.isNotEmpty() }.reversed().joinToString(" ")
            NovelMetadata(
                title = best.optNonNullString("title"),
                description = cleanDescription(best.optNonNullString("synopsis")),
                coverUrl = cover.takeIf { it.isNotBlank() },
                author = author
            )
        }
    }

    /** Downloads [url] into [target]. Returns true on success. */
    suspend fun downloadImage(url: String, target: File): Boolean = withContext(Dispatchers.IO) {
        try {
            target.parentFile?.mkdirs()
            client.newCall(Request.Builder().url(url).build()).awaitResponse().use { response ->
                if (!response.isSuccessful) {
                    target.delete()
                    return@withContext false
                }
                val body = response.body ?: run {
                    target.delete()
                    return@withContext false
                }
                val contentLength = body.contentLength()
                if (contentLength > MAX_IMAGE_BYTES) {
                    target.delete()
                    return@withContext false
                }
                val contentType = response.header("Content-Type").orEmpty()
                val hasImageContentType = contentType.startsWith("image/", ignoreCase = true)

                val source = body.byteStream()
                val buffer = ByteArray(8192)
                var totalBytes = 0L
                var checkedMagic = hasImageContentType
                val headerBuf = ByteArray(12)
                var headerFilled = 0
                var aborted = false

                target.outputStream().use { out ->
                    while (true) {
                        ensureActive()
                        val read = source.read(buffer)
                        if (read == -1) break
                        totalBytes += read
                        if (totalBytes > MAX_IMAGE_BYTES) {
                            aborted = true
                            break
                        }
                        if (!checkedMagic) {
                            val toCopy = minOf(read, headerBuf.size - headerFilled)
                            if (toCopy > 0) {
                                System.arraycopy(buffer, 0, headerBuf, headerFilled, toCopy)
                                headerFilled += toCopy
                            }
                            if (headerFilled >= 12) {
                                checkedMagic = true
                                if (!hasImageMagicBytes(headerBuf, headerFilled)) {
                                    aborted = true
                                    break
                                }
                            }
                        }
                        out.write(buffer, 0, read)
                    }
                }
                if (aborted || (!checkedMagic && !hasImageMagicBytes(headerBuf, headerFilled))) {
                    target.delete()
                    return@withContext false
                }
                if (totalBytes > 0L && target.length() > 0L) {
                    true
                } else {
                    target.delete()
                    false
                }
            }
        } catch (e: CancellationException) {
            target.delete()
            throw e
        } catch (_: Exception) {
            target.delete()
            false
        }
    }

    private fun hasImageMagicBytes(bytes: ByteArray, length: Int): Boolean {
        if (length < 4) return false
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val b2 = bytes[2].toInt() and 0xFF
        val b3 = bytes[3].toInt() and 0xFF
        // JPEG: FF D8 FF
        if (b0 == 0xFF && b1 == 0xD8 && b2 == 0xFF) return true
        // PNG: 89 50 4E 47
        if (b0 == 0x89 && b1 == 0x50 && b2 == 0x4E && b3 == 0x47) return true
        // GIF: 47 49 46 38 ("GIF8")
        if (b0 == 0x47 && b1 == 0x49 && b2 == 0x46 && b3 == 0x38) return true
        // WebP: "RIFF" .... "WEBP"
        if (length >= 12 &&
            b0 == 0x52 && b1 == 0x49 && b2 == 0x46 && b3 == 0x46 &&
            (bytes[8].toInt() and 0xFF) == 0x57 &&
            (bytes[9].toInt() and 0xFF) == 0x45 &&
            (bytes[10].toInt() and 0xFF) == 0x42 &&
            (bytes[11].toInt() and 0xFF) == 0x50
        ) return true
        return false
    }

    class RateLimitException : Exception("AniList rate limit reached, try again in a minute.")

    // ---- helpers -----------------------------------------------------------

    private fun JSONObject.optNonNullString(key: String): String =
        if (isNull(key)) "" else optString(key, "").takeUnless { it == "null" } ?: ""

    private fun toMetadata(item: JSONObject): NovelMetadata {
        val titles = item.optJSONObject("title")
        val name = titles?.optNonNullString("english").orEmpty()
            .ifBlank { titles?.optNonNullString("romaji").orEmpty() }
        val cover = item.optJSONObject("coverImage")?.let {
            it.optNonNullString("extraLarge").ifBlank { it.optNonNullString("large") }
        }?.takeIf { it.isNotBlank() }

        var author = ""
        val edges = item.optJSONObject("staff")?.optJSONArray("edges")
        if (edges != null) {
            for (i in 0 until edges.length()) {
                val edge = edges.getJSONObject(i)
                val role = edge.optNonNullString("role")
                if (role.contains("Story", ignoreCase = true)) {
                    author = edge.optJSONObject("node")?.optJSONObject("name")?.optNonNullString("full").orEmpty()
                    break
                }
            }
        }

        return NovelMetadata(
            title = name,
            description = cleanDescription(item.optNonNullString("description")),
            coverUrl = cover,
            author = author
        )
    }

    private fun cleanDescription(raw: String): String {
        if (raw.isBlank() || raw == "null") return ""
        val withBreaks = raw.replace(BR_TAG_REGEX, "\n")
        return Html.fromHtml(withBreaks, Html.FROM_HTML_MODE_LEGACY)
            .toString()
            .replace(MULTI_NEWLINE_REGEX, "\n\n")
            .trim()
    }

    private val stopWords = setOf("the", "a", "an", "of", "and", "in", "to")

    private fun words(s: String): Set<String> =
        s.lowercase().replace(NON_WORD_REGEX, " ").trim()
            .split(" ").filter { it.isNotEmpty() && it !in stopWords }.toSet()

    private fun candidateTitles(item: JSONObject): List<String> {
        val out = mutableListOf<String>()
        item.optJSONObject("title")?.let { t ->
            listOf("english", "romaji", "native").forEach { k ->
                t.optNonNullString(k).takeIf { it.isNotBlank() }?.let(out::add)
            }
        }
        val syn: JSONArray? = item.optJSONArray("synonyms")
        if (syn != null) {
            for (i in 0 until syn.length()) {
                if (!syn.isNull(i)) {
                    syn.optString(i).takeIf { it.isNotBlank() && it != "null" }?.let(out::add)
                }
            }
        }
        return out
    }

    /** 1.0 = same words, otherwise overlap ratio; a multi-word query fully contained in a title scores 0.8. */
    private fun similarity(query: String, candidate: String): Double {
        val q = words(query)
        val c = words(candidate)
        if (q.isEmpty() || c.isEmpty()) return 0.0
        if (q == c) return 1.0
        val overlap = q.intersect(c).size.toDouble()
        var score = 0.95 * overlap / maxOf(q.size, c.size)
        if (q.size >= 2 && c.containsAll(q)) score = maxOf(score, 0.8)
        if (c.size >= 2 && q.containsAll(c)) score = maxOf(score, 0.8)
        return score
    }

    private fun scoreMatch(query: String, item: JSONObject): Double =
        candidateTitles(item).maxOfOrNull { similarity(query, it) } ?: 0.0
}
