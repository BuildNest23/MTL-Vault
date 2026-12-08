package com.example.tts.api

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Error from an OpenAI-compatible speech server. */
class ApiSpeechException(message: String, val httpCode: Int? = null) : IOException(message)

/**
 * Talks to any server that offers the OpenAI speech API: `POST {url}/v1/audio/speech`.
 * That includes Kokoro-FastAPI, openedai-speech, and OpenAI itself. The API key is optional
 * (home servers usually need none). Voices are listed from `GET {url}/v1/audio/voices` when the
 * server supports it (Kokoro does).
 */
class OpenAiSpeechClient(
    private val url: () -> String,
    private val apiKey: () -> String,
    private val model: () -> String,
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS) // a home server on CPU can take a while
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()
) {
    private companion object {
        const val MAX_RETRIES = 2
    }

    /** The server's base address without any /v1/... ending: "http://192.168.1.5:8880". */
    private fun baseUrl(): String {
        var u = url().trim().trimEnd('/')
        if (u.isEmpty()) throw ApiSpeechException("No server address. Add it in Settings.")
        if (!u.startsWith("http://") && !u.startsWith("https://")) u = "http://$u"
        for (tail in listOf("/audio/speech", "/audio/voices", "/v1")) {
            if (u.endsWith(tail)) u = u.removeSuffix(tail).trimEnd('/')
        }
        if (u.endsWith("/v1")) u = u.removeSuffix("/v1")
        return u
    }

    private fun Request.Builder.auth(): Request.Builder {
        val k = apiKey().trim()
        return if (k.isNotEmpty()) header("Authorization", "Bearer $k") else this
    }

    /** Returns MP3 bytes for [text] spoken by [voice]. */
    suspend fun synthesize(text: String, voice: String): ByteArray = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("model", model().ifBlank { "kokoro" })
            .put("input", text)
            .put("voice", voice.substringBefore('~').ifBlank { "af_heart" })
            .put("response_format", "mp3")
            .toString()
        var attempt = 0
        var last: ApiSpeechException? = null
        while (true) {
            try {
                return@withContext requestOnce(body)
            } catch (e: ApiSpeechException) {
                last = e
                val code = e.httpCode
                val retryable = code == null || code == 429 || code >= 500
                if (!retryable || attempt >= MAX_RETRIES) break
                attempt++
                delay(700L * attempt)
            }
        }
        throw last ?: ApiSpeechException("Speech request failed")
    }

    private fun requestOnce(body: String): ByteArray {
        val request = Request.Builder()
            .url(baseUrl() + "/v1/audio/speech")
            .auth()
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        try {
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    val raw = response.body?.string().orEmpty()
                    val msg = try {
                        val o = JSONObject(raw)
                        o.optJSONObject("error")?.optString("message").orEmpty()
                            .ifBlank { o.optString("detail") }
                            .ifBlank { o.optString("message") }
                    } catch (e: Exception) {
                        raw.take(120)
                    }
                    val hint = when (response.code) {
                        401, 403 -> "Speech server rejected the API key"
                        404 -> "Speech server has no /v1/audio/speech (check the address)"
                        else -> "Speech server error ${response.code}"
                    }
                    throw ApiSpeechException(if (msg.isBlank()) hint else "$hint: ${msg.take(160)}", response.code)
                }
                val bytes = response.body?.bytes() ?: ByteArray(0)
                if (bytes.size < 64) throw ApiSpeechException("Speech server returned no audio", 200)
                return bytes
            }
        } catch (e: ApiSpeechException) {
            throw e
        } catch (e: IOException) {
            throw ApiSpeechException(e.message ?: "Could not reach the speech server", null)
        }
    }

    /** Voice names from the server (empty when it has no voice list). */
    suspend fun listVoices(): List<String> = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(baseUrl() + "/v1/audio/voices").auth().get().build()
        try {
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext emptyList<String>()
                parseVoices(response.body?.string().orEmpty())
            }
        } catch (e: IOException) {
            emptyList()
        }
    }

    internal fun parseVoices(raw: String): List<String> {
        val out = ArrayList<String>()
        fun add(arr: JSONArray) {
            for (i in 0 until arr.length()) {
                when (val v = arr.get(i)) {
                    is String -> out.add(v)
                    is JSONObject -> {
                        val n = v.optString("id").ifBlank { v.optString("name") }.ifBlank { v.optString("voice_id") }
                        if (n.isNotBlank()) out.add(n)
                    }
                }
            }
        }
        try {
            val t = raw.trim()
            if (t.startsWith("[")) add(JSONArray(t))
            else {
                val o = JSONObject(t)
                (o.optJSONArray("voices") ?: o.optJSONArray("data"))?.let { add(it) }
            }
        } catch (e: Exception) {
            // not a voice list
        }
        return out.distinct().sorted()
    }

    fun close() {
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }
}
