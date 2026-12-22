package com.example.tts.gemini

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Error from the Gemini speech API. */
class GeminiTtsException(
    message: String,
    val httpCode: Int? = null,
    val retryAfterMs: Long? = null
) : IOException(message)

/**
 * Talks to the Gemini 2.5 text-to-speech API (`generateContent` with `responseModalities: ["AUDIO"]`)
 * and returns WAV bytes ready for MediaPlayer.
 *
 * When Google returns raw 16-bit PCM (`audio/L16;codec=pcm;rate=24000`), a standard WAV header is
 * prepended so Android's MediaPlayer can play it reliably.
 */
class GeminiTtsClient(
    private val apiKey: () -> String,
    private val model: () -> String,
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()
) {
    private companion object {
        const val BASE = "https://generativelanguage.googleapis.com/v1beta/models/"
        const val MAX_RETRIES = 2
        const val MAX_RETRY_AFTER_MS = 15_000L
        val RATE_REGEX = Regex("rate=(\\d+)")
    }

    private suspend fun executeCancellable(request: Request): Response =
        suspendCancellableCoroutine { cont ->
            val call = http.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    if (cont.isActive) {
                        cont.resume(response)
                    } else {
                        response.close()
                    }
                }
            })
        }

    /** [voice] is "Name" or "Name~style" (see GeminiVoices.STYLE_SEPARATOR). */
    suspend fun synthesize(text: String, voice: String): ByteArray = withContext(Dispatchers.IO) {
        val key = apiKey().trim()
        if (key.isEmpty()) throw GeminiTtsException("No Gemini API key. Add one in Settings.")
        val sep = voice.indexOf(GeminiVoices.STYLE_SEPARATOR)
        val voiceName = (if (sep >= 0) voice.substring(0, sep) else voice).ifBlank { GeminiVoices.DEFAULT }
        val style = if (sep >= 0) voice.substring(sep + 1).trim() else ""

        val body = buildBody(text, voiceName, style).toString()
        var lastError: GeminiTtsException? = null
        var attempt = 0
        while (true) {
            try {
                return@withContext requestOnce(key, body)
            } catch (e: GeminiTtsException) {
                lastError = e
                val code = e.httpCode
                val retryable = code == 429 || (code != null && code >= 500) || code == null
                if (!retryable || attempt >= MAX_RETRIES) break
                attempt++
                val waitMs = e.retryAfterMs?.coerceIn(500L, MAX_RETRY_AFTER_MS)
                    ?: (if (code == 429) 2_000L * attempt else 800L * attempt)
                delay(waitMs)
            }
        }
        throw lastError ?: GeminiTtsException("Gemini request failed")
    }

    /**
     * Builds the documented Gemini 2.5 TTS request body.
     * Delivery style (e.g. quiet internal thoughts) is passed via natural-language prompt framing,
     * since `speech_metadata` is not a valid `Part` field in the REST API.
     */
    internal fun buildBody(text: String, voiceName: String, style: String): JSONObject {
        val promptText = if (style.isNotBlank()) {
            "Say the following in a $style tone: $text"
        } else {
            text
        }
        val part = JSONObject().put("text", promptText)
        val voiceConfig = JSONObject().put(
            "prebuiltVoiceConfig",
            JSONObject().put("voiceName", voiceName.ifBlank { GeminiVoices.DEFAULT })
        )
        return JSONObject()
            .put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", JSONArray().put(part))
                )
            )
            .put(
                "generationConfig",
                JSONObject()
                    .put("responseModalities", JSONArray().put("AUDIO"))
                    .put("speechConfig", JSONObject().put("voiceConfig", voiceConfig))
            )
    }

    private suspend fun requestOnce(key: String, body: String): ByteArray {
        val modelName = GeminiVoices.normalizeModel(model())
        val endpoint = "$BASE$modelName:generateContent".toHttpUrlOrNull()
            ?: throw GeminiTtsException("Invalid Gemini model endpoint.", null)
        val request = Request.Builder()
            .url(endpoint)
            .header("x-goog-api-key", key)
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        try {
            executeCancellable(request).use { response ->
                val raw = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val msg = try {
                        JSONObject(raw).optJSONObject("error")?.optString("message").orEmpty()
                    } catch (e: Exception) {
                        ""
                    }
                    val retryAfterMs = response.header("Retry-After")?.trim()?.toLongOrNull()?.let { it * 1000L }
                    val hint = when (response.code) {
                        400 -> "Gemini rejected the request"
                        401, 403 -> "Gemini API key not accepted"
                        404 -> "Gemini TTS model unavailable"
                        429 -> "Gemini rate limit or quota reached"
                        else -> "Gemini error ${response.code}"
                    }
                    throw GeminiTtsException(
                        if (msg.isBlank()) hint else "$hint: ${msg.take(160)}",
                        response.code,
                        retryAfterMs
                    )
                }
                return decodeAudio(raw)
            }
        } catch (e: GeminiTtsException) {
            throw e
        } catch (e: IOException) {
            throw GeminiTtsException(e.message ?: "Network error", null)
        }
    }

    private fun decodeAudio(raw: String): ByteArray {
        val root = try {
            JSONObject(raw)
        } catch (e: Exception) {
            throw GeminiTtsException("Unreadable Gemini reply", 200)
        }
        val parts = root.optJSONArray("candidates")?.optJSONObject(0)
            ?.optJSONObject("content")?.optJSONArray("parts")
            ?: throw GeminiTtsException("Gemini returned no audio (blocked or empty)", 200)
        for (i in 0 until parts.length()) {
            val inline = parts.optJSONObject(i)?.let {
                it.optJSONObject("inlineData") ?: it.optJSONObject("inline_data")
            } ?: continue
            val data = inline.optString("data")
            if (data.isEmpty()) continue
            val mime = inline.optString("mimeType", inline.optString("mime_type", ""))
            val bytes = try {
                Base64.decode(data, Base64.DEFAULT)
            } catch (e: IllegalArgumentException) {
                throw GeminiTtsException("Gemini returned corrupt audio data", 200)
            }
            if (bytes.isEmpty()) continue
            if (bytes.size > 4 && String(bytes, 0, 4, Charsets.ISO_8859_1) == "RIFF") return bytes
            val rate = RATE_REGEX.find(mime)?.groupValues?.get(1)?.toIntOrNull() ?: 24000
            return pcmToWav(bytes, rate)
        }
        throw GeminiTtsException("Gemini returned no audio", 200)
    }

    internal fun pcmToWav(pcm: ByteArray, sampleRate: Int): ByteArray {
        val out = ByteArrayOutputStream(pcm.size + 44)
        fun int(v: Int) {
            out.write(v and 0xFF)
            out.write((v shr 8) and 0xFF)
            out.write((v shr 16) and 0xFF)
            out.write((v shr 24) and 0xFF)
        }
        fun short(v: Int) {
            out.write(v and 0xFF)
            out.write((v shr 8) and 0xFF)
        }
        out.write("RIFF".toByteArray())
        int(36 + pcm.size)
        out.write("WAVE".toByteArray())
        out.write("fmt ".toByteArray())
        int(16)
        short(1)
        short(1)
        int(sampleRate)
        int(sampleRate * 2)
        short(2)
        short(16)
        out.write("data".toByteArray())
        int(pcm.size)
        out.write(pcm)
        return out.toByteArray()
    }

    fun close() {
        try {
            http.dispatcher.cancelAll()
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
        } catch (_: Exception) {
            // best effort
        }
    }
}
