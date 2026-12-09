package com.example.tts

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.model.ReaderSettings
import com.example.tts.api.ApiSpeechException
import com.example.tts.api.OpenAiSpeechClient
import com.example.tts.gemini.GeminiTtsClient
import com.example.tts.gemini.GeminiVoices
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TtsApiClientsAndSettingsTest {

    @Test
    fun geminiNormalizeModel_migratesLegacyAndPreservesOfficialModels() {
        assertEquals(GeminiVoices.MODEL_FLASH, GeminiVoices.normalizeModel(""))
        assertEquals(GeminiVoices.MODEL_FLASH, GeminiVoices.normalizeModel("gemini-3.8-flash-tts"))
        assertEquals(GeminiVoices.MODEL_FLASH, GeminiVoices.normalizeModel("gemini-3.8-flash-lite-tts"))
        assertEquals(GeminiVoices.MODEL_FLASH, GeminiVoices.normalizeModel(GeminiVoices.MODEL_FLASH))
        assertEquals(GeminiVoices.MODEL_PRO, GeminiVoices.normalizeModel(GeminiVoices.MODEL_PRO))
    }

    @Test
    fun geminiLabelFor_stripsThoughtStyleSuffix() {
        assertEquals("Kore (firm)", GeminiVoices.labelFor("Kore"))
        assertEquals("Kore (firm)", GeminiVoices.labelFor("Kore~quiet, soft"))
        assertEquals("CustomVoice", GeminiVoices.labelFor("CustomVoice~quiet"))
    }

    @Test
    fun geminiBuildBody_usesOfficialSpeechConfigAndPromptStyleWithoutSpeechMetadata() {
        val client = GeminiTtsClient(apiKey = { "test-key" }, model = { GeminiVoices.MODEL_FLASH })
        try {
            val plain = client.buildBody("Hello world.", "Puck", style = "")
            val plainPart = plain.getJSONArray("contents").getJSONObject(0).getJSONArray("parts").getJSONObject(0)
            assertEquals("Hello world.", plainPart.getString("text"))
            assertFalse("Invalid speech_metadata field must not be sent", plainPart.has("speech_metadata"))

            val genConfig = plain.getJSONObject("generationConfig")
            assertEquals("AUDIO", genConfig.getJSONArray("responseModalities").getString(0))
            val voiceName = genConfig.getJSONObject("speechConfig")
                .getJSONObject("voiceConfig")
                .getJSONObject("prebuiltVoiceConfig")
                .getString("voiceName")
            assertEquals("Puck", voiceName)

            val thought = client.buildBody("This is trouble.", "Kore", style = GeminiVoices.THOUGHT_STYLE)
            val thoughtPart = thought.getJSONArray("contents").getJSONObject(0).getJSONArray("parts").getJSONObject(0)
            assertTrue(thoughtPart.getString("text").contains(GeminiVoices.THOUGHT_STYLE))
            assertTrue(thoughtPart.getString("text").contains("This is trouble."))
            assertFalse(thoughtPart.has("speech_metadata"))
        } finally {
            client.close()
        }
    }

    @Test
    fun geminiPcmToWav_writesValidRiffWaveHeader() {
        val client = GeminiTtsClient(apiKey = { "k" }, model = { GeminiVoices.MODEL_FLASH })
        try {
            val pcm = ByteArray(16) { it.toByte() }
            val wav = client.pcmToWav(pcm, 24000)
            assertEquals(44 + pcm.size, wav.size)
            assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
            assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
            assertEquals("fmt ", String(wav, 12, 4, Charsets.US_ASCII))
            assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))
        } finally {
            client.close()
        }
    }

    @Test
    fun openAiSpeechClient_normalizesUrlsAndRejectsMalformedAddressesCleanly() {
        val client = OpenAiSpeechClient(
            url = { "192.168.1.50:8880/v1/audio/speech/" },
            apiKey = { "" },
            model = { "kokoro" }
        )
        try {
            assertEquals("http://192.168.1.50:8880", client.baseUrl())
            assertEquals("http://192.168.1.50:8880/v1/audio/speech", client.buildEndpoint("/v1/audio/speech").toString())
        } finally {
            client.close()
        }

        val badClient = OpenAiSpeechClient(
            url = { "http://bad host:notaport" },
            apiKey = { "" },
            model = { "kokoro" }
        )
        try {
            try {
                badClient.buildEndpoint("/v1/audio/speech")
                fail("Expected ApiSpeechException for malformed URL")
            } catch (e: ApiSpeechException) {
                assertNotNull(e.message)
                assertTrue(e.message!!.contains("Invalid server address"))
            }
        } finally {
            badClient.close()
        }
    }

    @Test
    fun openAiSpeechClient_parsesMultipleVoiceListFormats() {
        val client = OpenAiSpeechClient(url = { "http://localhost:8880" }, apiKey = { "" }, model = { "kokoro" })
        try {
            assertEquals(
                listOf("af_bella", "af_heart"),
                client.parseVoices("""{"voices":["af_heart","af_bella"]}""")
            )
            assertEquals(
                listOf("alloy", "nova"),
                client.parseVoices("""{"data":[{"id":"nova"},{"id":"alloy"}]}""")
            )
            assertEquals(emptyList<String>(), client.parseVoices("not json"))
        } finally {
            client.close()
        }
    }

    @Test
    fun readerSettings_keepsOpenAiAndGeminiConfigurationsSeparate() {
        val settings = ReaderSettings(
            ttsEngine = "api",
            apiType = "openai",
            apiUrl = "http://192.168.1.50:8880",
            openaiApiKey = "kokoro-secret",
            openaiModel = "kokoro",
            openaiVoice = "af_heart",
            geminiApiKey = "gemini-secret",
            geminiModel = GeminiVoices.MODEL_PRO,
            geminiVoice = "Puck"
        )

        assertTrue(settings.isApiEngine)
        assertEquals("openai", settings.effectiveApiType)
        assertEquals("kokoro-secret", settings.activeApiKey())
        assertEquals("kokoro", settings.activeApiModel())
        assertEquals("af_heart", settings.activeApiVoice())
        assertTrue(settings.isActiveApiConfigured())

        val switchedToGemini = settings.copy(apiType = "gemini")
        assertEquals("gemini", switchedToGemini.effectiveApiType)
        assertEquals("gemini-secret", switchedToGemini.activeApiKey())
        assertEquals(GeminiVoices.MODEL_PRO, switchedToGemini.activeApiModel())
        assertEquals("Puck", switchedToGemini.activeApiVoice())
        assertTrue(switchedToGemini.isActiveApiConfigured())

        // Legacy ttsEngine == "gemini" still maps cleanly to Gemini
        val legacyGemini = ReaderSettings(
            ttsEngine = "gemini",
            apiType = "openai",
            apiKey = "legacy-gemini-key"
        )
        assertTrue(legacyGemini.isApiEngine)
        assertEquals("gemini", legacyGemini.effectiveApiType)
        assertEquals("legacy-gemini-key", legacyGemini.activeApiKey())
        assertTrue(legacyGemini.isActiveApiConfigured())
    }

    @Test
    fun voiceCastStore_isolatesProvidersAndDeletesAllForNovel() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        VoiceCastStore.clearAllProviders(context)

        val phoneStore = VoiceCastStore(context, VoiceCastStore.PREFS_PHONE)
        val openAiStore = VoiceCastStore(context, VoiceCastStore.PREFS_OPENAI)
        val geminiStore = VoiceCastStore(context, VoiceCastStore.PREFS_GEMINI)

        phoneStore.save("novel-1", VoiceCast(narrator = "phone-narrator", voices = mapOf("hero" to "phone-hero")))
        openAiStore.save("novel-1", VoiceCast(narrator = "af_heart", voices = mapOf("hero" to "am_adam")))
        geminiStore.save("novel-1", VoiceCast(narrator = "Kore", voices = mapOf("hero" to "Fenrir")))

        assertEquals("phone-hero", phoneStore.load("novel-1").voices["hero"])
        assertEquals("am_adam", openAiStore.load("novel-1").voices["hero"])
        assertEquals("Fenrir", geminiStore.load("novel-1").voices["hero"])

        VoiceCastStore.deleteAllForNovel(context, "novel-1")
        assertNull(phoneStore.load("novel-1").voices["hero"])
        assertNull(openAiStore.load("novel-1").voices["hero"])
        assertNull(geminiStore.load("novel-1").voices["hero"])
    }
}
