package com.example.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.example.tts.edge.EdgeProgress
import com.example.tts.edge.EdgeSpeaker
import com.example.tts.edge.EdgeVoices
import com.example.tts.api.OpenAiSpeechClient
import com.example.tts.gemini.GeminiTtsClient
import com.example.tts.gemini.GeminiVoices
import android.speech.tts.Voice
import android.util.Log
import com.example.MtlVaultApplication
import com.example.logging.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

class TtsManager(private val context: Context) : TextToSpeech.OnInitListener {

    companion object {
        /**
         * Single source of truth for splitting text into paragraphs across ReaderScreen and TtsManager.
         * Ensures a strict 1-to-1 match between UI paragraphs and TTS chunks so highlights are never misaligned.
         */
        /**
         * The paragraphs of a chapter as shown and spoken: speaker tags (@Name: ...) are removed and
         * the speaker is kept beside the text. The screen and the speech both use this, so they
         * always have the same paragraphs.
         */
        fun parseParagraphsWithSpeakers(content: String, maxChars: Int = Int.MAX_VALUE): List<ParsedParagraph> {
            return rawParagraphs(content)
                .flatMap { SpeakerTags.splitBlock(it) }
                .mapNotNull { SpeakerTags.parse(it) }
        }

        fun parseParagraphs(content: String, maxChars: Int = Int.MAX_VALUE): List<String> {
            return parseParagraphsWithSpeakers(content, maxChars).map { it.text }
        }

        private fun rawParagraphs(content: String): List<String> {
            if (content.isBlank()) return emptyList()
            val blocks = content.split(Regex("(\r?\n){2,}"))
                .map { it.trim() }
                .filter { it.isNotBlank() }

            // Some chapters have no blank lines between paragraphs, so the whole chapter came out as ONE
            // block ("Reading part 1 of 1", no progress, no paragraph skipping). Break such a block up:
            // first at single line breaks, otherwise into sentence groups.
            if (blocks.size == 1 && blocks[0].length > SINGLE_BLOCK_SPLIT_THRESHOLD) {
                val lines = blocks[0].split(Regex("\r?\n"))
                    .map { it.trim() }
                    .filter { it.isNotBlank() }
                if (lines.size > 1) return lines
                return ParagraphSplitter.splitSingleParagraph(blocks[0], SINGLE_BLOCK_SPLIT_CHARS)
            }
            return blocks
        }

        /** A chapter that is one block longer than this is split into smaller paragraphs. */
        private const val SINGLE_BLOCK_SPLIT_THRESHOLD = 2000
        private const val SINGLE_BLOCK_SPLIT_CHARS = 600

        /** Sentences shorter than this are merged with the following sentence into one utterance. */
        const val MIN_SENTENCE_CHARS = 25
        const val MAX_UTTERANCE_CHARS = 3500

        /** Pause between paragraphs when using Edge voices (the phone engine uses a 500 ms silent utterance). */
        const val EDGE_PARAGRAPH_PAUSE_MS = 300L

        /**
         * Builds one utterance per sentence so the reader can highlight the spoken sentence from
         * onStart, without relying on onRangeStart (which many TTS engines never send).
         * Very short sentences are merged with the next one; extremely long sentences are split.
         */
        internal fun buildSubUtterances(
            paragraphText: String,
            sentences: List<SentenceSpan>,
            startCharOffset: Int
        ): List<SubUtterance> {
            if (sentences.isEmpty()) {
                val remainingText = if (startCharOffset in paragraphText.indices) paragraphText.substring(startCharOffset) else paragraphText
                return if (remainingText.length <= MAX_UTTERANCE_CHARS) {
                    listOf(SubUtterance(remainingText, startCharOffset))
                } else {
                    remainingText.chunked(MAX_UTTERANCE_CHARS).mapIndexed { i, t ->
                        SubUtterance(t, startCharOffset + i * MAX_UTTERANCE_CHARS)
                    }
                }
            }

            val eligible = sentences.filter { it.end > startCharOffset }
            if (eligible.isEmpty()) {
                val lastChar = paragraphText.takeLast(1)
                val base = (paragraphText.length - 1).coerceAtLeast(0)
                return listOf(SubUtterance(if (lastChar.isNotBlank()) lastChar else ".", base))
            }

            val result = mutableListOf<SubUtterance>()
            var i = 0
            while (i < eligible.size) {
                val spanStart = eligible[i].start
                var spanEnd = eligible[i].end
                var j = i
                // Merge short sentences into the next one (keeps the safety limit)
                while (spanEnd - spanStart < MIN_SENTENCE_CHARS &&
                    j + 1 < eligible.size &&
                    eligible[j + 1].end - spanStart <= MAX_UTTERANCE_CHARS
                ) {
                    j++
                    spanEnd = eligible[j].end
                }

                if (spanEnd - spanStart > MAX_UTTERANCE_CHARS) {
                    // A single extremely long sentence: split it, highlighting each part
                    val longText = paragraphText.substring(spanStart, spanEnd)
                    var offset = spanStart
                    for (part in longText.chunked(MAX_UTTERANCE_CHARS)) {
                        result.add(SubUtterance(part, offset))
                        offset += part.length
                    }
                } else {
                    result.add(SubUtterance(paragraphText.substring(spanStart, spanEnd), spanStart, spanEnd))
                }
                i = j + 1
            }
            return result
        }
    }

    private val tag = "TtsManager"

    private val initLock = Any()
    @Volatile
    private var initGeneration = 0
    @Volatile
    private var resumeAfterReinit = false

    @Volatile
    private var tts: TextToSpeech? = null
    @Volatile
    private var isInitialized = false
    @Volatile
    private var isInitializing = false
    private val pendingInitCallbacks = mutableListOf<() -> Unit>()

    private val _playbackInfo = MutableStateFlow(TtsPlaybackInfo())
    val playbackInfo: StateFlow<TtsPlaybackInfo> = _playbackInfo.asStateFlow()

    private val _highlightState = MutableStateFlow(TtsHighlightState())
    val highlightState: StateFlow<TtsHighlightState> = _highlightState.asStateFlow()

    @Volatile
    private var chunks: List<String> = emptyList()
    @Volatile
    private var chapterSentences: List<List<SentenceSpan>> = emptyList()

    data class SubUtterance(
        val text: String,
        val baseCharOffset: Int,
        val endCharOffset: Int = baseCharOffset + text.length
    )

    @Volatile
    private var currentSubUtterances: List<SubUtterance> = emptyList()
    @Volatile
    private var currentSubUtteranceIndex = 0

    // Where the current paragraph is being spoken from, so resume() continues from the
    // sentence that was playing instead of restarting the paragraph.
    @Volatile
    private var resumeChunkIndex = -1
    @Volatile
    private var resumeCharOffset = 0

    @Volatile
    private var currentChunkIndex = 0

    /** Id of the sentence utterance we most recently asked the engine to speak. Callbacks for any
     *  other id (e.g. a flushed/superseded utterance) are stale and must be ignored. */
    @Volatile private var activeUtteranceId: String? = null
    @Volatile private var activeSilenceId: String? = null
    @Volatile
    private var lastAdvancedChunk = -1
    @Volatile
    private var consecutiveErrors = 0
    private var chapterTransitionJob: Job? = null

    /**
     * Bumped every time a paragraph is started (tap on a sentence, seek, resume, next paragraph).
     * Delayed "move on" jobs remember the value they were created with and do nothing if it has
     * changed, so a tap that goes back is not overridden by a job from the paragraph that was playing.
     */
    @Volatile private var speakGeneration = 0
    @Volatile private var currentNovelId: String? = null
    @Volatile private var currentChapterId: String? = null
    @Volatile private var currentChapterTitle: String = ""

    @Volatile
    private var isSpeakingActive = false

    private var speechRate = 1.0f
    private var speechPitch = 1.0f
    private var selectedVoiceName: String? = null

    // Character voices: who speaks each paragraph, and which voice each character was given
    private val voiceCastStore = VoiceCastStore(context.applicationContext)
    @Volatile
    private var currentCast = VoiceCast()
    @Volatile
    private var chunkSpeakers: List<String?> = emptyList()
    private var defaultVoiceName: String? = null
    @Volatile
    private var voiceByName: Map<String, android.speech.tts.Voice>? = null
    private var appliedVoiceName: String? = null

    // Which speech engine the phone voice uses (package name, "" = the system default).
    // [requestedEngine] is what the settings ask for; [activeEngine] is what actually started
    // (it falls back to "" if the chosen engine is missing or fails to start).
    @Volatile
    private var requestedEngine = ""
    @Volatile
    private var activeEngine = ""
    @Volatile
    private var reinitRequested = false

    // Edge neural voices (online). When switched off, the phone's own TextToSpeech engine is used.
    @Volatile
    private var useEdge = false
    private var edgeVoice: String = EdgeVoices.DEFAULT
    private var edge: EdgeSpeaker? = null
    // After an Edge failure (e.g. no internet) the phone's voice is used until this time.
    @Volatile
    private var edgeRetryAfterMs = 0L

    // Download progress of the chapter being read with an Edge voice (drives the ring in the player bar).
    private val _edgeProgress = MutableStateFlow(EdgeProgress())
    val edgeProgress: StateFlow<EdgeProgress> = _edgeProgress.asStateFlow()
    private var edgeWifiOnly = false

    // Online voice API (a Gemini key, or any OpenAI-compatible server such as a Kokoro on your home server).
    // It uses the same download-and-play machinery as Edge.
    @Volatile private var useApi = false
    @Volatile private var apiType = "openai" // "openai" or "gemini"
    @Volatile private var apiUrl = ""
    @Volatile private var apiKey = ""
    @Volatile private var apiModel = ""
    private var apiVoice: String = ""
    private var apiRef: EdgeSpeaker? = null
    private var apiSpeakerType = ""
    @Volatile private var apiRetryAfterMs = 0L
    @Volatile private var fallbackNotice: String? = null
    private var previewPlayer: MediaPlayer? = null

    /** Provider-isolated voice cast stores: Kokoro/OpenAI and Google Gemini never overwrite each other. */
    private val openAiCastStore = VoiceCastStore(context.applicationContext, VoiceCastStore.PREFS_OPENAI)
    private val geminiCastStore = VoiceCastStore(context.applicationContext, VoiceCastStore.PREFS_GEMINI)

    val apiCastStore: VoiceCastStore
        get() = castStoreForApi(apiType)

    fun castStoreForApi(type: String = apiType): VoiceCastStore =
        if (type == "gemini") geminiCastStore else openAiCastStore

    @Volatile private var apiCast = VoiceCast()
    @Volatile private var chunkThoughts: List<Boolean> = emptyList()

    var onChapterCompleteCallback: (() -> Unit)? = null
    var onNextChapterRequested: (() -> Unit)? = null
    var onPrevChapterRequested: (() -> Unit)? = null

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private var audioFocusRequest: AudioFocusRequest? = null
    private val mainScope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    private val audioFocusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        AppLogger.i("TtsManager", "audioFocusChangeListener: focusChange=$focusChange")
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                // Focus was interrupted by a phone call, WhatsApp voice message, video, or another app.
                // Stop speech immediately and abandon focus.
                // Never auto-resume; wait until the user explicitly presses Play.
                pause()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                // Notification sounds or navigation cues: ignore CAN_DUCK so reading is not paused
                AppLogger.d("TtsManager", "audioFocusChangeListener: ignoring AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK")
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                // Strictly do NOT auto-resume playback when another app (like WhatsApp) finishes.
                // Playback must only resume when the user explicitly presses Play or double-taps a paragraph.
            }
        }
    }

    init {
        val initialInfo = TtsPlaybackInfo(state = TtsState.INITIALIZING)
        _playbackInfo.value = initialInfo
        AppLogger.i("TtsManager", "init: set state to INITIALIZING")
        initEngine()
    }

    private fun initEngine(onReady: (() -> Unit)? = null) {
        val myGen: Int
        val oldTts: TextToSpeech?
        val enginePkg: String
        synchronized(initLock) {
            if (onReady != null) {
                synchronized(pendingInitCallbacks) {
                    pendingInitCallbacks.add(onReady)
                }
            }
            AppLogger.i("TtsManager", "initEngine called: isInitializing=$isInitializing")
            if (isInitializing) return

            isInitializing = true
            myGen = ++initGeneration
            oldTts = tts
            tts = null
            isInitialized = false
            voiceByName = null
            appliedVoiceName = null
            defaultVoiceName = null
            enginePkg = activeEngine
        }

        try {
            oldTts?.shutdown()
        } catch (e: Exception) {
            Log.w(tag, "Old TTS shutdown warning: ${e.localizedMessage}")
        }

        try {
            val listener = TextToSpeech.OnInitListener { status ->
                onInitForGeneration(myGen, status)
            }
            val created = if (enginePkg.isBlank()) {
                TextToSpeech(context.applicationContext, listener)
            } else {
                TextToSpeech(context.applicationContext, listener, enginePkg)
            }
            synchronized(initLock) {
                if (myGen == initGeneration) {
                    tts = created
                } else {
                    try { created.shutdown() } catch (_: Exception) {}
                }
            }
        } catch (e: Exception) {
            synchronized(initLock) {
                if (myGen == initGeneration) {
                    isInitializing = false
                }
            }
            synchronized(pendingInitCallbacks) { pendingInitCallbacks.clear() }
            isSpeakingActive = false
            abandonAudioFocus()
            AppLogger.e("TtsManager", "Failed to create TextToSpeech instance", e)
            _playbackInfo.value = _playbackInfo.value.copy(
                state = TtsState.ERROR,
                errorMessage = "Failed to initialize TTS engine: ${e.localizedMessage}"
            )
            AppLogger.i("TtsManager", "Playback state: ERROR")
        }
    }

    override fun onInit(status: Int) {
        onInitForGeneration(initGeneration, status)
    }

    private fun onInitForGeneration(gen: Int, status: Int) {
        val shouldReinit: Boolean
        val shouldFallbackDefault: Boolean
        val engine: TextToSpeech?
        synchronized(initLock) {
            if (gen != initGeneration) {
                AppLogger.d("TtsManager", "Ignoring stale onInit callback (gen=$gen, current=$initGeneration)")
                return
            }
            if (reinitRequested) {
                reinitRequested = false
                isInitializing = false
                shouldReinit = true
                shouldFallbackDefault = false
                engine = null
            } else if (status != TextToSpeech.SUCCESS && activeEngine.isNotBlank()) {
                AppLogger.w("TtsManager", "Speech engine $activeEngine failed to start (code $status), using the system default")
                activeEngine = ""
                isInitializing = false
                shouldReinit = false
                shouldFallbackDefault = true
                engine = null
            } else {
                shouldReinit = false
                shouldFallbackDefault = false
                engine = tts
            }
        }

        if (shouldReinit || shouldFallbackDefault) {
            val resumeNow = resumeAfterReinit
            resumeAfterReinit = false
            initEngine(
                if (resumeNow) {
                    {
                        if (!useEdge && !useApi && isSpeakingActive) {
                            val resumeOffset = if (resumeChunkIndex == currentChunkIndex) resumeCharOffset else 0
                            prepareAndSpeakChunk(currentChunkIndex, resumeOffset)
                        }
                    }
                } else null
            )
            return
        }

        val defaultEng = engine?.defaultEngine ?: "unknown"
        AppLogger.i("TtsManager", "onInit received: status=$status, defaultEngine=$defaultEng")
        if (status == TextToSpeech.SUCCESS && engine != null) {
            // Apply AudioAttributes for media playback
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                val audioAttributes = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
                engine.setAudioAttributes(audioAttributes)
            }

            // Default to US English or default system locale with fallback
            val defaultLocale = Locale.getDefault()
            val langResult = engine.setLanguage(defaultLocale)
            AppLogger.i("TtsManager", "setLanguage($defaultLocale) result=$langResult")
            if (langResult == TextToSpeech.LANG_MISSING_DATA || langResult == TextToSpeech.LANG_NOT_SUPPORTED) {
                val fallbackResult = engine.setLanguage(Locale.US)
                AppLogger.i("TtsManager", "setLanguage(Locale.US) fallback result=$fallbackResult")
            }

            engine.setSpeechRate(speechRate)
            engine.setPitch(speechPitch)

            defaultVoiceName = try { engine.voice?.name } catch (e: Exception) { null }
            if (selectedVoiceName != null) {
                try {
                    engine.voices?.find { it.name == selectedVoiceName }?.let {
                        engine.voice = it
                        AppLogger.i("TtsManager", "Restored voice: ${it.name}")
                    }
                } catch (e: Exception) {
                    // Some engines throw when asked for their voices. Keep the default voice.
                    AppLogger.w("TtsManager", "Could not restore voice: ${e.localizedMessage}")
                }
            }
            appliedVoiceName = try { engine.voice?.name } catch (e: Exception) { null }

            setupProgressListener(engine)

            synchronized(initLock) {
                if (gen != initGeneration) return
                isInitialized = true
                isInitializing = false
            }

            if (_playbackInfo.value.state == TtsState.INITIALIZING) {
                _playbackInfo.value = _playbackInfo.value.copy(
                    state = TtsState.IDLE,
                    errorMessage = null
                )
                AppLogger.i("TtsManager", "Playback state changed: IDLE")
            } else if (_playbackInfo.value.state == TtsState.ERROR) {
                val recoveredState = when {
                    isSpeakingActive -> TtsState.PLAYING
                    chunks.isNotEmpty() -> TtsState.PAUSED
                    else -> TtsState.IDLE
                }
                _playbackInfo.value = _playbackInfo.value.copy(
                    state = recoveredState,
                    errorMessage = null
                )
                AppLogger.i("TtsManager", "Playback state recovered from ERROR -> $recoveredState")
            }

            // Execute pending callbacks
            val callbacks = synchronized(pendingInitCallbacks) {
                ArrayList(pendingInitCallbacks).also { pendingInitCallbacks.clear() }
            }
            for (cb in callbacks) {
                try {
                    cb.invoke()
                } catch (e: Exception) {
                    AppLogger.e("TtsManager", "Error in pending init callback", e)
                }
            }
        } else {
            synchronized(initLock) {
                if (gen != initGeneration) return
                isInitialized = false
                isInitializing = false
            }
            isSpeakingActive = false
            abandonAudioFocus()
            synchronized(pendingInitCallbacks) { pendingInitCallbacks.clear() }
            _playbackInfo.value = _playbackInfo.value.copy(
                state = TtsState.ERROR,
                errorMessage = "TTS initialization failed (code $status)."
            )
            AppLogger.e("TtsManager", "Playback state: ERROR (init code $status)")
        }
    }

    data class ParsedUtterance(
        val chunkIndex: Int,
        val subIndex: Int,
        val baseOffset: Int
    )

    private fun parseUtteranceId(utteranceId: String?): ParsedUtterance? {
        if (utteranceId == null || !utteranceId.startsWith("ch_")) return null
        return try {
            val parts = utteranceId.split("_")
            val subIdxPos = parts.lastIndexOf("sub")
            if (subIdxPos >= 3 && subIdxPos + 1 < parts.size) {
                val chunkIndex = parts[subIdxPos - 1].toInt()
                val subIndex = parts[subIdxPos + 1].toInt()
                val basePos = parts.lastIndexOf("base")
                val baseOffset = if (basePos > subIdxPos && basePos + 1 < parts.size) parts[basePos + 1].toInt() else 0
                ParsedUtterance(chunkIndex, subIndex, baseOffset)
            } else {
                val chunkIndex = parts.last().toInt()
                ParsedUtterance(chunkIndex, 0, 0)
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun extractSilenceChunkIndex(utteranceId: String?): Int? {
        if (utteranceId == null || !utteranceId.startsWith("silence_")) return null
        val parts = utteranceId.split("_")
        // Format: silence_<chapterId>_<chunkIndex>_<generation>
        return if (parts.size >= 4) parts[parts.size - 2].toIntOrNull() else parts.lastOrNull()?.toIntOrNull()
    }

    private fun handleUtteranceStart(utteranceId: String?) {
        AppLogger.d("TtsManager", "onStart: utteranceId=$utteranceId")
        if (utteranceId == null || !utteranceId.startsWith("ch_")) return
        if (!isSpeakingActive || utteranceId != activeUtteranceId) {
            AppLogger.d("TtsManager", "onStart ignored (stale/inactive): $utteranceId, active=$activeUtteranceId, speaking=$isSpeakingActive")
            return
        }
        val parsed = parseUtteranceId(utteranceId) ?: return
        val index = parsed.chunkIndex
        val genAtStart = speakGeneration
        consecutiveErrors = 0
        currentChunkIndex = index
        val chapterAtStart = currentChapterId.orEmpty()
        val localChunks = chunks
        mainScope.launch {
            if (!isSpeakingActive || genAtStart != speakGeneration || utteranceId != activeUtteranceId) {
                return@launch
            }
            val now = System.currentTimeMillis()
            val inFallbackCooldown = (useApi && now < apiRetryAfterMs) || (useEdge && !useApi && now < edgeRetryAfterMs)
            val activeNotice = if (inFallbackCooldown) fallbackNotice else null
            if (!inFallbackCooldown) fallbackNotice = null
            _playbackInfo.value = _playbackInfo.value.copy(
                state = TtsState.PLAYING,
                currentChunkIndex = index,
                errorMessage = activeNotice
            )
            AppLogger.d("TtsManager", "Playback state: PLAYING, chunk=$index")
        }

        // Highlight the sentence (sub-utterance) that just started speaking.
        // This does not depend on onRangeStart, which many engines never send.
        val sub = currentSubUtterances.getOrNull(parsed.subIndex)
        if (sub != null && sub.baseCharOffset == parsed.baseOffset) {
            resumeChunkIndex = index
            resumeCharOffset = sub.baseCharOffset
            _highlightState.value = TtsHighlightState(
                paragraphIndex = index,
                sentenceStart = sub.baseCharOffset,
                sentenceEnd = sub.endCharOffset,
                isSentenceLevel = true,
                paragraphLength = localChunks.getOrNull(index)?.length ?: 0,
                chapterId = chapterAtStart
            )
            if (AppLogger.isDetailedLogging) {
                AppLogger.d("TtsManager", "Highlight sentence: chunk=$index span=${sub.baseCharOffset}-${sub.endCharOffset}")
            }
        }
    }

    private fun handleUtteranceDone(utteranceId: String?, engine: TextToSpeech?) {
        AppLogger.d("TtsManager", "onDone: utteranceId=$utteranceId")
        if (!isSpeakingActive) return

        val parsed = parseUtteranceId(utteranceId)
        // A flushed (superseded) utterance also reports onDone. Without this check the stale
        // callback advanced the NEW sentence list, so double-tapping an earlier sentence
        // jumped to the next one.
        if (parsed != null && utteranceId != activeUtteranceId) {
            AppLogger.d("TtsManager", "onDone ignored (stale): $utteranceId, active=$activeUtteranceId")
            return
        }
        if (utteranceId != null && utteranceId.startsWith("silence_")) {
            if (utteranceId != activeSilenceId) {
                AppLogger.d("TtsManager", "onDone silence ignored (stale): $utteranceId, active=$activeSilenceId")
                return
            }
            activeSilenceId = null
            val finishedIndex = extractSilenceChunkIndex(utteranceId) ?: currentChunkIndex
            advanceToNextChunk(finishedIndex)
            return
        }
        if (parsed != null) {
            val finishedChunk = parsed.chunkIndex
            val finishedSub = parsed.subIndex

            val generationAtFinish = speakGeneration
            if (finishedSub + 1 < currentSubUtterances.size) {
                mainScope.launch {
                    // A tap or seek that happened in between started something else: do nothing
                    if (generationAtFinish != speakGeneration || !isSpeakingActive) return@launch
                    currentSubUtteranceIndex = finishedSub + 1
                    speakCurrentSubUtterance(finishedChunk)
                }
                return
            }

            val silenceId = "silence_${currentChapterId}_${finishedChunk}_$generationAtFinish"
            // The delayed fallbacks below must only act on THIS chapter. For a one-paragraph chapter,
            // the old chapter's fallback fired inside the next chapter (its paragraph 0 has the same
            // index) and ended it after ~2 seconds, skipping straight to the chapter after.
            val chapterAtFinish = currentChapterId
            var silenceQueued = false
            try {
                activeSilenceId = silenceId
                val res = engine?.playSilentUtterance(500L, TextToSpeech.QUEUE_ADD, silenceId) ?: TextToSpeech.ERROR
                silenceQueued = (res == TextToSpeech.SUCCESS)
                if (!silenceQueued) activeSilenceId = null
            } catch (e: Exception) {
                activeSilenceId = null
                Log.w(tag, "playSilentUtterance failed: ${e.localizedMessage}")
            }

            if (!silenceQueued) {
                // Edge voices have no engine to queue silence on, so this delay IS the paragraph pause.
                val pauseMs = if (engine == null) EDGE_PARAGRAPH_PAUSE_MS else 800L
                mainScope.launch {
                    delay(pauseMs)
                    if (isSpeakingActive && currentChapterId == chapterAtFinish && currentChunkIndex == finishedChunk &&
                        generationAtFinish == speakGeneration
                    ) {
                        advanceToNextChunk(finishedChunk)
                    }
                }
            } else {
                mainScope.launch {
                    delay(2500)
                    if (isSpeakingActive && currentChapterId == chapterAtFinish &&
                        currentChunkIndex == finishedChunk && lastAdvancedChunk < finishedChunk &&
                        generationAtFinish == speakGeneration
                    ) {
                        activeSilenceId = null
                        advanceToNextChunk(finishedChunk)
                    }
                }
            }
        }
    }

    private fun setupProgressListener(engine: TextToSpeech) {
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                handleUtteranceStart(utteranceId)
            }

            override fun onRangeStart(utteranceId: String?, start: Int, end: Int, frame: Int) {
                if (!isSpeakingActive || utteranceId == null || utteranceId != activeUtteranceId) return
                if (utteranceId.startsWith("ch_")) {
                    val parsed = parseUtteranceId(utteranceId) ?: return
                    handleRangeStart(parsed.chunkIndex, parsed.baseOffset, start, end)
                }
            }

            override fun onDone(utteranceId: String?) {
                handleUtteranceDone(utteranceId, engine)
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                AppLogger.e("TtsManager", "onError deprecated: utteranceId=$utteranceId")
                if (utteranceId != null && utteranceId.startsWith("preview_")) return
                if (utteranceId != null && utteranceId.startsWith("ch_") && utteranceId != activeUtteranceId) return
                if (utteranceId != null && utteranceId.startsWith("silence_") && utteranceId != activeSilenceId) return
                handleUtteranceError("Synthesis error on $utteranceId", TextToSpeech.ERROR)
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                if (utteranceId != null && utteranceId.startsWith("preview_")) return
                // A sentence that was already replaced (double tap, seek) can report an error late.
                // Without this check it made the reader skip the paragraph that was just started.
                if (utteranceId != null && utteranceId.startsWith("ch_") && utteranceId != activeUtteranceId) {
                    AppLogger.d("TtsManager", "onError ignored (stale): $utteranceId, active=$activeUtteranceId")
                    return
                }
                if (utteranceId != null && utteranceId.startsWith("silence_") && utteranceId != activeSilenceId) {
                    AppLogger.d("TtsManager", "onError silence ignored (stale): $utteranceId, active=$activeSilenceId")
                    return
                }
                val msg = when (errorCode) {
                    TextToSpeech.ERROR_SYNTHESIS -> "Synthesis error"
                    TextToSpeech.ERROR_SERVICE -> "TTS service error"
                    TextToSpeech.ERROR_OUTPUT -> "Audio output error"
                    TextToSpeech.ERROR_NETWORK -> "Network TTS error"
                    TextToSpeech.ERROR_NOT_INSTALLED_YET -> "Voice data downloading"
                    else -> "TTS Error code: $errorCode"
                }
                AppLogger.e("TtsManager", "onError: utteranceId=$utteranceId, code=$errorCode, msg=$msg")
                handleUtteranceError(msg, errorCode)
            }
        })
    }

    private fun advanceToNextChunk(finishedIndex: Int) {
        if (!isSpeakingActive) return
        if (finishedIndex <= lastAdvancedChunk && lastAdvancedChunk != -1) return
        lastAdvancedChunk = finishedIndex
        val genAtAdvance = speakGeneration
        val chapterAtAdvance = currentChapterId

        mainScope.launch {
            if (!isSpeakingActive || genAtAdvance != speakGeneration || chapterAtAdvance != currentChapterId) {
                return@launch
            }
            val localChunks = chunks
            val nextIndex = finishedIndex + 1
            if (nextIndex < localChunks.size) {
                currentChunkIndex = nextIndex
                prepareAndSpeakChunk(nextIndex, 0)
            } else {
                // Current chapter finished naturally! Do not set IDLE here so service is not prematurely torn down.
                currentChunkIndex = localChunks.size
                _playbackInfo.value = _playbackInfo.value.copy(
                    currentChunkIndex = localChunks.size,
                    errorMessage = null
                )
                _highlightState.value = TtsHighlightState()
                AppLogger.i("TtsManager", "Chapter complete: novelId=$currentNovelId, chapterId=$currentChapterId, totalChunks=${localChunks.size}")
                // Mark as read here, independent of the Reader screen/ViewModel, so it also works when the
                // screen is off or the reader was closed and TTS keeps going in the background.
                markChapterReadInBackground(currentChapterId)
                if (_sleepTimer.value.atChapterEnd) {
                    AppLogger.i("TtsManager", "Sleep timer: chapter finished, stopping")
                    _sleepTimer.value = SleepTimerState()
                    pointToNextChapterInBackground()
                    stop(triggerServiceStop = true)
                    return@launch
                }
                if (onChapterCompleteCallback != null) {
                    onChapterCompleteCallback?.invoke()
                } else {
                    continueInBackground()
                }
            }
        }
    }

    /**
     * Used when no screen is listening for "chapter finished" (reader closed, TTS running in the
     * background). Honours the user's "continue reading" setting like the reader screen does.
     */
    private fun continueInBackground() {
        val app = context.applicationContext as? MtlVaultApplication
        val genAtContinue = speakGeneration
        chapterTransitionJob?.cancel()
        chapterTransitionJob = mainScope.launch {
            val continueReading = try {
                app?.settingsDataStore?.settingsFlow?.first()?.continueReading ?: true
            } catch (e: Exception) {
                true
            }
            if (!isSpeakingActive || genAtContinue != speakGeneration) return@launch
            if (continueReading) skipToNextChapter() else stop()
        }
    }

    private fun extractChunkIndex(utteranceId: String?): Int? {
        if (utteranceId == null) return null
        return utteranceId.substringAfterLast("_").toIntOrNull()
    }

    private fun handleUtteranceError(message: String, errorCode: Int = TextToSpeech.ERROR) {
        Log.w(tag, "Utterance error encountered: $message (code $errorCode) on chunk $currentChunkIndex")
        // If playback is already paused or not active, the error is an expected result of stopping/interruption.
        // Never change state to IDLE or ERROR.
        if (!isSpeakingActive || _playbackInfo.value.state == TtsState.PAUSED) return

        // Interruption-caused errors (audio output revoked, phone call, etc.) must transition to PAUSED only.
        if (errorCode == TextToSpeech.ERROR_OUTPUT || errorCode == TextToSpeech.ERROR_SERVICE) {
            AppLogger.i("TtsManager", "Utterance error is an audio interruption ($message). Pausing safely.")
            pause()
            return
        }

        val errCount = ++consecutiveErrors
        if (errCount >= 3) {
            AppLogger.w("TtsManager", "Stopping skip after $errCount consecutive TTS errors: $message")
            consecutiveErrors = 0
            pause()
            _playbackInfo.value = _playbackInfo.value.copy(errorMessage = message)
            return
        }

        val genAtError = speakGeneration
        mainScope.launch {
            if (!isSpeakingActive || genAtError != speakGeneration) return@launch
            // Automatically advance past problematic chunk instead of freezing
            val localChunks = chunks
            val nextIndex = currentChunkIndex + 1
            if (nextIndex < localChunks.size) {
                currentChunkIndex = nextIndex
                _playbackInfo.value = _playbackInfo.value.copy(
                    currentChunkIndex = nextIndex,
                    errorMessage = null
                )
                delay(80)
                if (!isSpeakingActive || genAtError != speakGeneration) return@launch
                prepareAndSpeakChunk(nextIndex, 0)
            } else {
                // At chapter end with error, pause safely without setting IDLE or ERROR
                pause()
            }
        }
    }

    @Volatile
    private var currentMaxChars: Int = Int.MAX_VALUE

    fun prepareChapter(
        novelId: String,
        chapterId: String,
        chapterTitle: String,
        content: String,
        maxChars: Int = Int.MAX_VALUE,
        onChapterComplete: (() -> Unit)? = null
    ) {
        currentNovelId = novelId
        currentChapterId = chapterId
        currentChapterTitle = chapterTitle
        currentMaxChars = maxChars
        onChapterCompleteCallback = onChapterComplete
        resumeChunkIndex = -1
        resumeCharOffset = 0
        val parsedParagraphs = parseParagraphsWithSpeakers(content, maxChars)
        chunks = parsedParagraphs.map { it.text }
        chunkSpeakers = parsedParagraphs.map { it.speaker }
        chunkThoughts = parsedParagraphs.map { it.thought }
        currentCast = voiceCastStore.load(novelId)
        apiCast = castStoreForApi(apiType).load(novelId)
        chapterSentences = chunks.map { SentenceSplitter.splitIntoSentences(it) }
        _playbackInfo.value = _playbackInfo.value.copy(
            novelId = novelId,
            chapterId = chapterId,
            chapterTitle = chapterTitle,
            totalChunks = chunks.size
        )
    }

    fun playChapter(
        novelId: String,
        chapterId: String,
        chapterTitle: String,
        content: String,
        startFromChunkIndex: Int = 0,
        maxChars: Int = Int.MAX_VALUE,
        onChapterComplete: (() -> Unit)? = null,
        /** Load the chapter and sit on [startFromChunkIndex] in the paused state, without speaking. */
        startPaused: Boolean = false
    ) {
        // Stop any in-flight speech or chapter transition before mutating chapter state
        chapterTransitionJob?.cancel()
        chapterTransitionJob = null
        speakGeneration++
        activeUtteranceId = null
        activeSilenceId = null
        consecutiveErrors = 0
        isSpeakingActive = false
        try { tts?.stop() } catch (_: Exception) {}
        edge?.stop()
        apiRef?.stop()

        // prepareChapter splits the text (same 1-to-1 paragraphs as the screen) and stores the chapter info
        prepareChapter(novelId, chapterId, chapterTitle, content, maxChars, onChapterComplete)
        currentChunkIndex = startFromChunkIndex.coerceIn(0, (chunks.size - 1).coerceAtLeast(0))
        lastAdvancedChunk = currentChunkIndex - 1

        val longestChunk = chunks.maxOfOrNull { it.length } ?: 0
        AppLogger.i("TtsManager", "playChapter: novelId=$novelId, chapterId=$chapterId, title=$chapterTitle, chunks=${chunks.size}, maxChunkLen=$longestChunk, startIndex=$startFromChunkIndex, maxChars=$maxChars")

        saveProgressInBackground(currentChunkIndex)

        if (startPaused && chunks.isNotEmpty()) {
            // Used when the text changes (a Replacement rule) while playback is paused. Starting to
            // speak and pausing right away raced with the engine's "started" callback, which put the
            // state back to PLAYING with no sound.
            _playbackInfo.value = TtsPlaybackInfo(
                state = TtsState.PAUSED,
                novelId = novelId,
                chapterId = chapterId,
                chapterTitle = chapterTitle,
                totalChunks = chunks.size,
                currentChunkIndex = currentChunkIndex,
                errorMessage = null
            )
            AppLogger.i("TtsManager", "Playback state: PAUSED (reloaded), chunk=$currentChunkIndex/${chunks.size}")
            return
        }

        if (chunks.isEmpty()) {
            AppLogger.w("TtsManager", "playChapter: chunks empty for chapterId=$chapterId")
            abandonAudioFocus()
            _playbackInfo.value = TtsPlaybackInfo(
                state = TtsState.IDLE,
                novelId = novelId,
                chapterId = chapterId,
                chapterTitle = chapterTitle,
                errorMessage = "Chapter content is empty."
            )
            return
        }

        val genAtPlay = speakGeneration
        ensureReady {
            if (genAtPlay != speakGeneration) return@ensureReady
            if (!requestAudioFocus()) {
                AppLogger.e("TtsManager", "playChapter: Audio focus request denied")
                isSpeakingActive = false
                _playbackInfo.value = _playbackInfo.value.copy(
                    state = TtsState.ERROR,
                    errorMessage = "Could not gain audio focus."
                )
                return@ensureReady
            }

            configureLanguageForText(content.take(600))

            isSpeakingActive = true
            _playbackInfo.value = TtsPlaybackInfo(
                state = TtsState.PLAYING,
                novelId = novelId,
                chapterId = chapterId,
                chapterTitle = chapterTitle,
                totalChunks = chunks.size,
                currentChunkIndex = currentChunkIndex,
                errorMessage = null
            )
            AppLogger.i("TtsManager", "Playback state: PLAYING, chunk=$currentChunkIndex/${chunks.size}")

            TtsPlaybackService.start(context)
            speakCurrentChunk()
        }
    }

    private fun configureLanguageForText(sample: String) {
        val engine = tts ?: return
        val detected = detectLocaleForText(sample)
        var result = engine.setLanguage(detected)
        AppLogger.i("TtsManager", "configureLanguageForText: detected=$detected, setLanguage result=$result")
        if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
            result = engine.setLanguage(Locale.US)
            AppLogger.i("TtsManager", "Fallback setLanguage(Locale.US) result=$result")
            if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
                val sysRes = engine.setLanguage(Locale.getDefault())
                AppLogger.i("TtsManager", "Fallback setLanguage(getDefault) result=$sysRes")
            }
        }
        // Changing the language makes the engine fall back to its default voice for that language,
        // so the voice that was applied before is no longer the one in use.
        appliedVoiceName = null
    }

    private fun detectLocaleForText(sample: String): Locale {
        var urduArabicCount = 0
        var latinCount = 0
        for (ch in sample) {
            val code = ch.code
            if ((code in 0x0600..0x06FF) || (code in 0x0750..0x077F) || (code in 0xFB50..0xFDFF) || (code in 0xFE70..0xFEFF)) {
                urduArabicCount++
            } else if ((code in 0x0041..0x005A) || (code in 0x0061..0x007A)) {
                latinCount++
            }
        }
        return if (urduArabicCount > latinCount && urduArabicCount > 10) {
            Locale("ur")
        } else {
            Locale.US
        }
    }

    private fun ensureReady(onReady: () -> Unit) {
        if (useEdge || useApi || (isInitialized && tts != null)) {
            onReady()
        } else {
            initEngine(onReady)
        }
    }

    private fun handleRangeStart(chunkIndex: Int, baseOffset: Int, start: Int, end: Int) {
        // Optional refinement only (engines that send word ranges). Never highlights a whole paragraph.
        if (!isSpeakingActive) return
        val localChunks = chunks
        if (chunkIndex < 0 || chunkIndex >= localChunks.size) return
        val paragraphText = localChunks[chunkIndex]
        val sentences = chapterSentences.getOrNull(chunkIndex) ?: SentenceSplitter.splitIntoSentences(paragraphText)
        val absoluteOffset = (baseOffset + start).coerceIn(0, paragraphText.length)
        val sentence = SentenceSplitter.findSentence(sentences, absoluteOffset) ?: return
        val chapterAtRange = currentChapterId.orEmpty()

        val current = _highlightState.value
        if (current.paragraphIndex == chunkIndex &&
            current.sentenceStart == sentence.start &&
            current.sentenceEnd == sentence.end &&
            current.isSentenceLevel &&
            current.chapterId == chapterAtRange
        ) {
            return // Update ONLY when the sentence changes, not on every word!
        }

        _highlightState.value = TtsHighlightState(
            paragraphIndex = chunkIndex,
            sentenceStart = sentence.start,
            sentenceEnd = sentence.end,
            isSentenceLevel = true,
            paragraphLength = paragraphText.length,
            chapterId = chapterAtRange
        )
    }

    private fun prepareAndSpeakChunk(index: Int, startCharOffset: Int = 0) {
        val localChunks = chunks
        if (!isSpeakingActive || localChunks.isEmpty()) return
        speakGeneration++
        if (index < 0 || index >= localChunks.size) {
            onChapterCompleteCallback?.invoke()
            return
        }

        saveProgressInBackground(index)

        val paragraphText = localChunks[index]
        val sentences = chapterSentences.getOrNull(index) ?: SentenceSplitter.splitIntoSentences(paragraphText)
        resumeChunkIndex = index
        resumeCharOffset = startCharOffset
        currentSubUtterances = buildSubUtterances(paragraphText, sentences, startCharOffset)
        currentSubUtteranceIndex = 0

        speakCurrentSubUtterance(index)
    }

    private fun speakCurrentSubUtterance(chunkIndex: Int) {
        if (!isSpeakingActive || currentSubUtterances.isEmpty()) return
        val sub = currentSubUtterances.getOrNull(currentSubUtteranceIndex) ?: return

        if (useApi && System.currentTimeMillis() >= apiRetryAfterMs) {
            try { tts?.stop() } catch (_: Exception) {}
            edge?.stop()
            speakWithApi(chunkIndex, sub)
            return
        }
        if (useEdge && !useApi && System.currentTimeMillis() >= edgeRetryAfterMs) {
            try { tts?.stop() } catch (_: Exception) {}
            apiRef?.stop()
            speakWithEdge(chunkIndex, sub)
            return
        }

        edge?.stop()
        apiRef?.stop()
        val engine = tts
        if (engine == null || !isInitialized) {
            AppLogger.w("TtsManager", "speakCurrentSubUtterance: engine not ready, calling initEngine")
            val genAtInit = speakGeneration
            initEngine {
                if (isSpeakingActive && genAtInit == speakGeneration) {
                    speakCurrentSubUtterance(chunkIndex)
                }
            }
            return
        }

        val utteranceId = "ch_${currentChapterId}_${chunkIndex}_sub_${currentSubUtteranceIndex}_base_${sub.baseCharOffset}"
        val params = Bundle().apply {
            putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, utteranceId)
        }

        val chunkText = if (sub.text.any { it.isLetterOrDigit() }) sub.text else "."
        activeUtteranceId = utteranceId
        applyVoiceForChunk(engine, chunkIndex)
        val result = engine.speak(chunkText, TextToSpeech.QUEUE_FLUSH, params, utteranceId)
        AppLogger.d("TtsManager", "speak: utteranceId=$utteranceId, chunkIndex=$chunkIndex, sub=$currentSubUtteranceIndex, len=${chunkText.length}, result=$result")

        if (result != TextToSpeech.SUCCESS) {
            AppLogger.w("TtsManager", "engine.speak returned $result on chunk $chunkIndex sub $currentSubUtteranceIndex. Recovering engine...")
            if (!isSpeakingActive || _playbackInfo.value.state == TtsState.PAUSED) {
                return
            }
            initEngine {
                if (isSpeakingActive && utteranceId == activeUtteranceId && _playbackInfo.value.state == TtsState.PLAYING) {
                    val retryEngine = tts
                    if (retryEngine != null) {
                        applyVoiceForChunk(retryEngine, chunkIndex)
                        val retryResult = retryEngine.speak(chunkText, TextToSpeech.QUEUE_FLUSH, params, utteranceId)
                        AppLogger.i("TtsManager", "retry speak result=$retryResult")
                        if (retryResult != TextToSpeech.SUCCESS) {
                            handleUtteranceError("TTS engine speak failed ($retryResult)", TextToSpeech.ERROR)
                        }
                    } else {
                        handleUtteranceError("TTS engine unavailable after reinit", TextToSpeech.ERROR)
                    }
                }
            }
        }
    }

    private fun edgeSpeaker(): EdgeSpeaker {
        return edge ?: EdgeSpeaker(context.applicationContext, _edgeProgress).also {
            it.wifiOnly = edgeWifiOnly
            edge = it
        }
    }

    /** Speaks one sentence with the Edge neural voice. Falls back to the phone's voice if Edge fails. */
    private fun speakWithEdge(chunkIndex: Int, sub: SubUtterance) {
        val utteranceId = "ch_${currentChapterId}_${chunkIndex}_sub_${currentSubUtteranceIndex}_base_${sub.baseCharOffset}"
        activeUtteranceId = utteranceId
        AppLogger.d("TtsManager", "speakEdge: utteranceId=$utteranceId, voice=$edgeVoice, len=${sub.text.length}")

        edgeSpeaker().speak(
            utteranceId, sub.text, edgeVoice, speechRate, speechPitch,
            object : EdgeSpeaker.Callback {
                override fun onStart(id: String) {
                    if (id == activeUtteranceId) {
                        fallbackNotice = null
                        handleUtteranceStart(id)
                    }
                }

                override fun onDone(id: String) {
                    handleUtteranceDone(id, null)
                }

                override fun onError(id: String, message: String) {
                    if (id != activeUtteranceId || !isSpeakingActive) return
                    AppLogger.w("TtsManager", "Edge TTS failed ($message). Using the phone voice for a while.")
                    edgeRetryAfterMs = System.currentTimeMillis() + 45_000L
                    val notice = "Edge voice unavailable — using phone voice"
                    fallbackNotice = notice
                    mainScope.launch {
                        _playbackInfo.value = _playbackInfo.value.copy(errorMessage = notice)
                    }
                    speakWithSystemEngine(chunkIndex, id, sub, message)
                }
            }
        )
        queueUpcoming(chunkIndex)
    }

    @Volatile private var geminiClientCreated = false
    @Volatile private var openAiClientCreated = false

    private val geminiClientInst by lazy {
        geminiClientCreated = true
        GeminiTtsClient(apiKey = { apiKey }, model = { apiModel.ifBlank { GeminiVoices.MODEL_FLASH } })
    }
    private val openAiClientInst by lazy {
        openAiClientCreated = true
        OpenAiSpeechClient(url = { apiUrl }, apiKey = { apiKey }, model = { apiModel })
    }

    private fun apiSpeaker(): EdgeSpeaker {
        // Capture provider locally so queued synthesis tasks never cross-call after an apiType switch
        val boundType = apiType
        // Gemini audio is WAV; OpenAI-style servers are asked for MP3 (much smaller on disk)
        if (apiRef != null && apiSpeakerType != boundType) {
            apiRef?.release()
            apiRef = null
        }
        return apiRef ?: EdgeSpeaker(
            context.applicationContext, _edgeProgress,
            cacheFolder = "api_tts_$boundType", extension = if (boundType == "gemini") ".wav" else ".mp3",
            customSynth = { text, voice ->
                if (boundType == "gemini") geminiClientInst.synthesize(text, voice)
                else openAiClientInst.synthesize(text, voice)
            },
            customClose = { },
            cacheScopeKey = {
                if (boundType == "gemini") "gemini:${apiModel.ifBlank { GeminiVoices.MODEL_FLASH }}"
                else "openai:$apiUrl|${apiModel.ifBlank { "kokoro" }}"
            },
            maxParallel = if (boundType == "gemini") 1 else 3
        ).also {
            it.wifiOnly = edgeWifiOnly
            apiRef = it
            apiSpeakerType = boundType
        }
    }

    private fun defaultApiVoice(): String =
        if (apiType == "gemini") GeminiVoices.DEFAULT else ""

    /** The voice for a paragraph: the character's own, else the narrator's. Thoughts get a quiet delivery style (Gemini only). */
    private fun apiVoiceForChunk(chunkIndex: Int): String {
        val cast = apiCast
        val base = cast.narrator.ifBlank { apiVoice }.ifBlank { defaultApiVoice() }
        val speaker = chunkSpeakers.getOrNull(chunkIndex)
        val voice = if (speaker != null) cast.voiceFor(speaker).ifBlank { base } else base
        val thought = chunkThoughts.getOrNull(chunkIndex) == true
        return if (thought && apiType == "gemini") voice + GeminiVoices.STYLE_SEPARATOR + GeminiVoices.THOUGHT_STYLE else voice
    }

    /** Speaks one sentence with the online API. Falls back to the phone's voice if it fails. */
    private fun speakWithApi(chunkIndex: Int, sub: SubUtterance) {
        val utteranceId = "ch_${currentChapterId}_${chunkIndex}_sub_${currentSubUtteranceIndex}_base_${sub.baseCharOffset}"
        activeUtteranceId = utteranceId
        val voice = apiVoiceForChunk(chunkIndex)
        AppLogger.d("TtsManager", "speakApi($apiType): utteranceId=$utteranceId, voice=$voice, len=${sub.text.length}")

        apiSpeaker().speak(
            utteranceId, sub.text, voice, speechRate, speechPitch,
            object : EdgeSpeaker.Callback {
                override fun onStart(id: String) {
                    if (id == activeUtteranceId) {
                        fallbackNotice = null
                        handleUtteranceStart(id)
                    }
                }

                override fun onDone(id: String) {
                    handleUtteranceDone(id, null)
                }

                override fun onError(id: String, message: String) {
                    if (id != activeUtteranceId || !isSpeakingActive) return
                    AppLogger.w("TtsManager", "Online voice API failed ($message). Using the phone voice for a while.")
                    apiRetryAfterMs = System.currentTimeMillis() + 45_000L
                    val provider = if (apiType == "gemini") "Gemini" else "Speech server"
                    val shortReason = message.lineSequence().firstOrNull()?.trim()?.take(70).orEmpty()
                    val notice = if (shortReason.isNotBlank()) {
                        "$provider error ($shortReason) — using phone voice"
                    } else {
                        "$provider unavailable — using phone voice"
                    }
                    fallbackNotice = notice
                    mainScope.launch {
                        _playbackInfo.value = _playbackInfo.value.copy(errorMessage = notice)
                    }
                    speakWithSystemEngine(chunkIndex, id, sub, message)
                }
            }
        )
        queueUpcoming(chunkIndex)
    }

    /**
     * Atomically applies engine and online-API settings so switching between Phone, Edge, Kokoro/OpenAI,
     * and Gemini stops all inactive engines, avoids wiping active download progress, reloads the right
     * provider's voice cast, and restarts playback once if currently speaking.
     */
    fun configureEngines(
        engine: String,
        edgeVoice: String,
        apiType: String,
        apiUrl: String,
        apiKey: String,
        apiModel: String,
        apiVoice: String
    ) {
        val nextUseApi = engine == "api" || engine == "gemini"
        val nextUseEdge = engine == "edge" && !nextUseApi
        val nextEdgeVoice = edgeVoice.ifBlank { EdgeVoices.DEFAULT }
        val nextApiType = if (engine == "gemini" || apiType == "gemini") "gemini" else "openai"
        val nextApiModel = if (nextApiType == "gemini" && apiModel.isNotBlank()) {
            GeminiVoices.normalizeModel(apiModel)
        } else {
            apiModel
        }

        val apiConfigChanged = nextUseApi != useApi || (nextUseApi && (
            nextApiType != this.apiType || apiUrl != this.apiUrl || apiKey != this.apiKey ||
                nextApiModel != this.apiModel || apiVoice != this.apiVoice
        ))
        val edgeConfigChanged = nextUseEdge != useEdge || (nextUseEdge && nextEdgeVoice != this.edgeVoice)
        val apiTypeChanged = nextApiType != this.apiType
        val sameProviderSourceChanged = !apiTypeChanged && (apiUrl != this.apiUrl || nextApiModel != this.apiModel)

        useApi = nextUseApi
        useEdge = nextUseEdge
        this.edgeVoice = nextEdgeVoice
        this.apiType = nextApiType
        this.apiUrl = apiUrl
        this.apiKey = apiKey
        this.apiModel = nextApiModel
        this.apiVoice = apiVoice

        if (apiTypeChanged) {
            currentNovelId?.let { apiCast = castStoreForApi(nextApiType).load(it) }
        }

        if (!apiConfigChanged && !edgeConfigChanged) return

        // Only clear in-flight / stale cache for the same provider (do not wipe the previous provider's
        // separate cache folder on apiTypeChanged, and do not mark the chapter user-suspended).
        if (sameProviderSourceChanged) {
            apiRef?.clearCache(suspendChapter = false)
        } else if (apiTypeChanged) {
            apiRef?.stopQueue()
        }
        if (apiConfigChanged) apiRetryAfterMs = 0L
        if (edgeConfigChanged) edgeRetryAfterMs = 0L

        if (!nextUseApi) apiRef?.stopQueue()
        if (!nextUseEdge) edge?.stopQueue()
        _edgeProgress.value = EdgeProgress()
        fallbackNotice = null
        if (_playbackInfo.value.errorMessage != null) {
            _playbackInfo.value = _playbackInfo.value.copy(errorMessage = null)
        }

        if (isSpeakingActive) {
            mainScope.launch {
                try {
                    tts?.stop()
                } catch (e: Exception) {
                    AppLogger.w("TtsManager", "Error stopping system TTS while switching voice: ${e.localizedMessage}")
                }
                edge?.stop()
                apiRef?.stop()
                if (isSpeakingActive) {
                    val resumeOffset = if (resumeChunkIndex == currentChunkIndex) resumeCharOffset else 0
                    prepareAndSpeakChunk(currentChunkIndex, resumeOffset)
                }
            }
        } else {
            edge?.stop()
            apiRef?.stop()
        }
    }

    /** Switches the online voice API on or off. The sentence being read restarts with the new setting. */
    fun setApiMode(enabled: Boolean, type: String, url: String, key: String, model: String, voice: String) {
        val nextEngine = when {
            enabled -> "api"
            useEdge -> "edge"
            else -> ""
        }
        configureEngines(
            engine = nextEngine,
            edgeVoice = edgeVoice,
            apiType = type,
            apiUrl = url,
            apiKey = key,
            apiModel = model,
            apiVoice = voice
        )
    }

    /** The voices the online API offers. Asks the server for OpenAI-style APIs (empty if it has no list). Call off the main thread. */
    suspend fun apiVoices(
        type: String = apiType,
        urlOverride: String? = null,
        keyOverride: String? = null
    ): List<String> {
        return if (type == "gemini") {
            GeminiVoices.all.map { it.name }
        } else {
            try {
                if (urlOverride != null || keyOverride != null) {
                    val client = OpenAiSpeechClient(
                        url = { urlOverride ?: apiUrl },
                        apiKey = { keyOverride ?: apiKey },
                        model = { apiModel }
                    )
                    try { client.listVoices() } finally { client.close() }
                } else {
                    openAiClientInst.listVoices()
                }
            } catch (e: Exception) {
                AppLogger.w("TtsManager", "Could not list API voices: ${e.localizedMessage}")
                emptyList()
            }
        }
    }

    /** Label shown in lists for an API voice. */
    fun apiVoiceLabel(name: String, type: String = apiType): String =
        if (type == "gemini") GeminiVoices.labelFor(name) else name

    /**
     * Tests the given Online Voice API configuration by synthesizing a short sample sentence
     * and playing it back, returning a friendly status message or the underlying failure.
     */
    suspend fun testApiConnection(
        type: String,
        url: String,
        key: String,
        model: String,
        voice: String
    ): Result<String> = withContext(Dispatchers.IO) {
        val normalizedType = if (type == "gemini") "gemini" else "openai"
        val sampleText = "Hello! Your online voice connection is working."
        try {
            val bytes: ByteArray
            val ext: String
            val summary: String
            if (normalizedType == "gemini") {
                val chosenModel = GeminiVoices.normalizeModel(model)
                val chosenVoice = voice.ifBlank { GeminiVoices.DEFAULT }
                val client = GeminiTtsClient(apiKey = { key }, model = { chosenModel })
                try {
                    bytes = client.synthesize(sampleText, chosenVoice)
                } finally {
                    client.close()
                }
                ext = ".wav"
                summary = "Connected to ${GeminiVoices.modelLabel(chosenModel)} (${GeminiVoices.labelFor(chosenVoice)})."
            } else {
                val chosenModel = model.ifBlank { "kokoro" }
                val chosenVoice = voice.trim()
                val client = OpenAiSpeechClient(url = { url }, apiKey = { key }, model = { chosenModel })
                try {
                    bytes = client.synthesize(sampleText, chosenVoice)
                } finally {
                    client.close()
                }
                ext = ".mp3"
                val voiceDesc = chosenVoice.ifBlank { "default voice" }
                summary = "Connected to speech server ($chosenModel, $voiceDesc)."
            }
            if (!isSpeakingActive) {
                playPreviewBytes(bytes, ext)
            }
            Result.success(summary)
        } catch (e: Exception) {
            AppLogger.w("TtsManager", "API connection test failed ($normalizedType): ${e.message}")
            Result.failure(e)
        }
    }

    private fun playPreviewBytes(bytes: ByteArray, ext: String) {
        val file = File(context.applicationContext.cacheDir, "api_test_preview$ext")
        file.writeBytes(bytes)
        mainScope.launch {
            stopPreviewPlayer()
            val mp = MediaPlayer()
            previewPlayer = mp
            try {
                mp.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                mp.setDataSource(file.absolutePath)
                mp.setOnPreparedListener { prepared ->
                    if (previewPlayer === prepared) prepared.start()
                }
                mp.setOnCompletionListener { finished ->
                    if (previewPlayer === finished) stopPreviewPlayer()
                }
                mp.setOnErrorListener { failed, _, _ ->
                    if (previewPlayer === failed) stopPreviewPlayer()
                    true
                }
                mp.prepareAsync()
            } catch (e: Exception) {
                AppLogger.w("TtsManager", "Preview audio playback failed: ${e.message}")
                stopPreviewPlayer()
            }
        }
    }

    private fun stopPreviewPlayer() {
        val mp = previewPlayer
        previewPlayer = null
        if (mp != null) {
            try { mp.reset() } catch (_: Exception) {}
            try { mp.release() } catch (_: Exception) {}
        }
    }

    /** Speaks a short sample with an API voice (used by the Voices screen). Does nothing while reading. */
    fun previewApiVoice(text: String, voice: String) {
        if (isSpeakingActive) return
        val v = voice.ifBlank { apiVoice }.ifBlank { defaultApiVoice() }
        apiSpeaker().speak("preview_" + System.currentTimeMillis(), text, v, 1.0f, 1.0f,
            object : EdgeSpeaker.Callback {
                override fun onStart(id: String) {}
                override fun onDone(id: String) {}
                override fun onError(id: String, message: String) {
                    AppLogger.w("TtsManager", "Online voice API preview failed: $message")
                }
            })
    }

    private fun speakWithSystemEngine(chunkIndex: Int, utteranceId: String, sub: SubUtterance, reason: String) {
        val engine = tts
        if (engine == null || !isInitialized) {
            AppLogger.i("TtsManager", "Fallback phone TTS engine not ready; initializing before speaking chunk=$chunkIndex")
            initEngine {
                mainScope.launch {
                    if (!isSpeakingActive || utteranceId != activeUtteranceId) return@launch
                    val readyEngine = tts
                    if (readyEngine == null || !isInitialized) {
                        handleUtteranceError("Edge voice unavailable: $reason", TextToSpeech.ERROR_NETWORK)
                        return@launch
                    }
                    configureLanguageForText(chunks.getOrNull(chunkIndex).orEmpty().take(600))
                    speakFallbackNow(readyEngine, chunkIndex, utteranceId, sub, reason)
                }
            }
            return
        }
        speakFallbackNow(engine, chunkIndex, utteranceId, sub, reason)
    }

    private fun speakFallbackNow(
        engine: TextToSpeech,
        chunkIndex: Int,
        utteranceId: String,
        sub: SubUtterance,
        reason: String
    ) {
        applyVoiceForChunk(engine, chunkIndex)
        val params = Bundle().apply {
            putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, utteranceId)
        }
        val text = if (sub.text.any { it.isLetterOrDigit() }) sub.text else "."
        val result = engine.speak(text, TextToSpeech.QUEUE_FLUSH, params, utteranceId)
        if (result != TextToSpeech.SUCCESS) {
            handleUtteranceError("Edge voice unavailable: $reason", TextToSpeech.ERROR_NETWORK)
        }
    }

    // Sentence texts per paragraph of the current chapter, so the chapter download queue does not
    // have to split every paragraph again for each sentence. Reset whenever `chunks` changes.
    private val edgeChunkTexts = HashMap<Int, List<String>>()
    private var edgeChunkTextsSource: List<String>? = null

    private fun edgeTextsForChunk(index: Int): List<String> {
        val localChunks = chunks
        if (edgeChunkTextsSource !== localChunks) {
            edgeChunkTexts.clear()
            edgeChunkTextsSource = localChunks
        }
        return edgeChunkTexts.getOrPut(index) {
            val paragraph = localChunks[index]
            val sentences = chapterSentences.getOrNull(index) ?: SentenceSplitter.splitIntoSentences(paragraph)
            buildSubUtterances(paragraph, sentences, 0).map { it.text }
        }
    }

    /**
     * Tells the Edge speaker about the whole chapter (in reading order) and which sentence is
     * speaking now: it downloads from there to the end, and has the very next sentence ready on
     * a standby player.
     */
    private fun queueUpcoming(chunkIndex: Int) {
        val localChunks = chunks
        if (localChunks.isEmpty()) return
        val all = ArrayList<String>()
        var startIndex = 0
        for (c in 0 until localChunks.size) {
            val textsInChunk = edgeTextsForChunk(c)
            if (c == chunkIndex) {
                val activeSubText = currentSubUtterances.getOrNull(currentSubUtteranceIndex)?.text
                val offsetInFull = if (activeSubText != null) {
                    val fullStart = (textsInChunk.size - currentSubUtterances.size).coerceAtLeast(0)
                    val matched = textsInChunk.indexOf(activeSubText)
                    if (matched >= 0) matched else (fullStart + currentSubUtteranceIndex).coerceIn(0, textsInChunk.size)
                } else {
                    0
                }
                startIndex = all.size + offsetInFull
            }
            all.addAll(textsInChunk)
        }
        val speaker = (if (useApi) apiRef else edge) ?: return
        val voiceNow = if (useApi) apiVoiceForChunk(chunkIndex) else edgeVoice
        var voiceList: List<String>? = null
        if (useApi) {
            val vl = ArrayList<String>(all.size)
            for (c in 0 until localChunks.size) {
                val v = apiVoiceForChunk(c)
                repeat(edgeTextsForChunk(c).size) { vl.add(v) }
            }
            voiceList = vl
        }
        speaker.syncQueue(
            "${currentNovelId}:${currentChapterId}", all, startIndex,
            voiceNow, speechRate, speechPitch, voiceList
        )
        var following: String? = null
        var k = startIndex + 1
        while (k < all.size) {
            if (all[k].any { it.isLetterOrDigit() }) {
                following = all[k]
                break
            }
            k++
        }
        if (following != null) {
            val followingVoice = if (useApi) voiceList?.getOrNull(k) ?: voiceNow else edgeVoice
            speaker.warmNext(following, followingVoice, speechRate, speechPitch)
        }
    }

    /** Turns "download the whole chapter on any network" into "only on Wi-Fi / unmetered networks". */
    fun setEdgeWifiOnly(enabled: Boolean) {
        edgeWifiOnly = enabled
        edge?.wifiOnly = enabled
        apiRef?.wifiOnly = enabled
    }

    /** Deletes the downloaded audio of the chapter being read. */
    fun clearEdgeChapter() {
        edge?.clearChapter()
        apiRef?.clearChapter()
    }

    /** Size of all downloaded Edge and online API audio in bytes. Reads the disk directly without initializing speakers. */
    fun edgeCacheSize(): Long {
        val cacheRoot = context.applicationContext.cacheDir
        val folders = listOf("edge_tts" to ".mp3", "api_tts_openai" to ".mp3", "api_tts_gemini" to ".wav")
        return folders.sumOf { (folder, ext) ->
            try {
                val dir = File(cacheRoot, folder)
                (dir.listFiles() ?: emptyArray())
                    .filter { it.name.endsWith(ext) }
                    .sumOf { it.length() }
            } catch (_: Exception) {
                0L
            }
        }
    }

    /**
     * Switches between the phone's own voice and Edge neural voices. If something is being read
     * right now, the current sentence restarts with the new voice.
     */
    fun setEdgeMode(enabled: Boolean, voice: String) {
        val nextEngine = when {
            enabled -> "edge"
            useApi -> "api"
            else -> ""
        }
        configureEngines(
            engine = nextEngine,
            edgeVoice = voice,
            apiType = apiType,
            apiUrl = apiUrl,
            apiKey = apiKey,
            apiModel = apiModel,
            apiVoice = apiVoice
        )
    }

    /** Removes downloaded Edge and online API audio from all cache folders without initializing unused speakers. */
    fun clearEdgeCache() {
        edge?.clearCache()
        apiRef?.clearCache()
        val cacheRoot = context.applicationContext.cacheDir
        mainScope.launch(Dispatchers.IO) {
            listOf("edge_tts", "api_tts_openai", "api_tts_gemini").forEach { folder ->
                try {
                    File(cacheRoot, folder).listFiles()?.forEach { it.delete() }
                } catch (_: Exception) {
                    // best effort
                }
            }
            _edgeProgress.value = EdgeProgress()
        }
    }

    private fun speakCurrentChunk() {
        prepareAndSpeakChunk(currentChunkIndex, 0)
    }

    fun playFromSentence(paraIndex: Int, startCharOffset: Int) {
        val localChunks = chunks
        if (localChunks.isEmpty() || paraIndex !in localChunks.indices) return
        val paragraphText = localChunks[paraIndex]
        val sentences = chapterSentences.getOrNull(paraIndex) ?: SentenceSplitter.splitIntoSentences(paragraphText)
        val targetSentence = SentenceSplitter.findSentence(sentences, startCharOffset)
        val effectiveStartOffset = targetSentence?.start ?: startCharOffset

        AppLogger.i("TtsManager", "start-from-sentence: para=$paraIndex, charOffset=$effectiveStartOffset, sentence='${targetSentence?.text?.take(30)}...'")

        chapterTransitionJob?.cancel()
        chapterTransitionJob = null
        speakGeneration++
        activeUtteranceId = null
        activeSilenceId = null
        consecutiveErrors = 0
        currentChunkIndex = paraIndex
        lastAdvancedChunk = paraIndex - 1
        _playbackInfo.value = _playbackInfo.value.copy(
            state = TtsState.PLAYING,
            currentChunkIndex = paraIndex,
            errorMessage = null
        )

        if (targetSentence != null) {
            _highlightState.value = TtsHighlightState(
                paragraphIndex = paraIndex,
                sentenceStart = targetSentence.start,
                sentenceEnd = targetSentence.end,
                isSentenceLevel = true,
                paragraphLength = paragraphText.length,
                chapterId = currentChapterId.orEmpty()
            )
        }

        val genAtPlay = speakGeneration
        ensureReady {
            if (genAtPlay != speakGeneration) return@ensureReady
            if (requestAudioFocus()) {
                configureLanguageForText(paragraphText.take(600))
                isSpeakingActive = true
                TtsPlaybackService.start(context)
                prepareAndSpeakChunk(paraIndex, effectiveStartOffset)
            } else {
                AppLogger.w("TtsManager", "playFromSentence: audio focus denied")
                isSpeakingActive = false
                _playbackInfo.value = _playbackInfo.value.copy(state = TtsState.PAUSED)
            }
        }
    }

    fun pause() {
        AppLogger.i("TtsManager", "pause() called")
        chapterTransitionJob?.cancel()
        chapterTransitionJob = null
        speakGeneration++
        activeUtteranceId = null
        activeSilenceId = null
        isSpeakingActive = false
        try {
            tts?.stop()
        } catch (e: Exception) {
            AppLogger.w("TtsManager", "Error during tts.stop on pause: ${e.localizedMessage}")
        }
        edge?.stop()
        apiRef?.stop()
        abandonAudioFocus()
        _playbackInfo.value = _playbackInfo.value.copy(state = TtsState.PAUSED)
        AppLogger.i("TtsManager", "Playback state: PAUSED")
        // The app is often closed or killed right after pausing, so write the position now.
        saveProgressInBackground(currentChunkIndex)
    }

    fun resume() {
        AppLogger.i("TtsManager", "resume() called")
        if (chunks.isEmpty()) return

        speakGeneration++
        val genAtResume = speakGeneration
        ensureReady {
            if (genAtResume != speakGeneration) return@ensureReady
            if (requestAudioFocus()) {
                isSpeakingActive = true
                consecutiveErrors = 0
                _playbackInfo.value = _playbackInfo.value.copy(
                    state = TtsState.PLAYING,
                    errorMessage = null
                )
                AppLogger.i("TtsManager", "Playback state: PLAYING, chunk=$currentChunkIndex")
                TtsPlaybackService.start(context)
                val resumeOffset = if (resumeChunkIndex == currentChunkIndex) resumeCharOffset else 0
                prepareAndSpeakChunk(currentChunkIndex, resumeOffset)
            } else {
                AppLogger.w("TtsManager", "resume() failed: audio focus denied")
            }
        }
    }

    fun stop(triggerServiceStop: Boolean = true) {
        AppLogger.i("TtsManager", "stop() called (triggerServiceStop=$triggerServiceStop)")
        cancelSleepTimer()
        chapterTransitionJob?.cancel()
        chapterTransitionJob = null
        speakGeneration++
        activeUtteranceId = null
        activeSilenceId = null
        consecutiveErrors = 0
        isSpeakingActive = false
        lastAdvancedChunk = -1
        try {
            tts?.stop()
        } catch (e: Exception) {
            AppLogger.w("TtsManager", "Error during tts.stop: ${e.localizedMessage}")
        }
        edge?.stop()
        edge?.stopQueue()
        apiRef?.stop()
        apiRef?.stopQueue()
        _edgeProgress.value = EdgeProgress()
        stopPreviewPlayer()
        fallbackNotice = null
        abandonAudioFocus()
        _playbackInfo.value = _playbackInfo.value.copy(
            state = TtsState.IDLE,
            currentChunkIndex = 0,
            errorMessage = null
        )
        _highlightState.value = TtsHighlightState()
        AppLogger.i("TtsManager", "Playback state: IDLE")
        if (triggerServiceStop) {
            TtsPlaybackService.stop(context)
        }
    }

    fun seekToChunk(index: Int) {
        val localChunks = chunks
        if (localChunks.isEmpty()) return
        val target = index.coerceIn(0, localChunks.size - 1)
        AppLogger.i("TtsManager", "seekToChunk: target=$target")
        lastAdvancedChunk = target - 1
        currentChunkIndex = target
        resumeChunkIndex = target
        resumeCharOffset = 0
        _playbackInfo.value = _playbackInfo.value.copy(
            currentChunkIndex = target
        )
        if (isSpeakingActive || _playbackInfo.value.state == TtsState.PLAYING) {
            val genAtSeek = speakGeneration
            ensureReady {
                if (isSpeakingActive && genAtSeek == speakGeneration) {
                    speakCurrentChunk()
                }
            }
        } else {
            val paragraphText = localChunks[target]
            val firstSentence = chapterSentences.getOrNull(target)?.firstOrNull()
            _highlightState.value = TtsHighlightState(
                paragraphIndex = target,
                sentenceStart = firstSentence?.start ?: 0,
                sentenceEnd = firstSentence?.end ?: paragraphText.length,
                isSentenceLevel = true,
                paragraphLength = paragraphText.length,
                chapterId = currentChapterId.orEmpty()
            )
            saveProgressInBackground(target)
        }
    }

    fun previousChunk() {
        if (currentChunkIndex > 0) {
            seekToChunk(currentChunkIndex - 1)
        } else {
            skipToPreviousChapter()
        }
    }

    fun nextChunk() {
        if (currentChunkIndex < chunks.size - 1) {
            seekToChunk(currentChunkIndex + 1)
        } else {
            skipToNextChapter()
        }
    }

    private fun markChapterReadInBackground(chapterId: String?) {
        val id = chapterId ?: return
        val app = context.applicationContext as? MtlVaultApplication ?: return
        mainScope.launch {
            try {
                app.novelRepository.setChapterRead(id, true)
                AppLogger.i("TtsManager", "Marked chapter as read: $id")
            } catch (e: Exception) {
                AppLogger.w("TtsManager", "Failed to mark chapter read: ${e.message}")
            }
        }
    }

    /**
     * Remembers which chapter and paragraph TTS is on, independent of the reader screen. Without this,
     * when TTS moved to the next chapter on its own (reader closed / screen off) the novel still
     * pointed at the previous chapter, so Play on the novel page restarted the old chapter.
     */
    private fun saveProgressInBackground(chunkIndex: Int) {
        val novelId = currentNovelId ?: return
        val chapterId = currentChapterId ?: return
        val localChunks = chunks
        if (localChunks.isEmpty()) return
        val paragraph = chunkIndex.coerceIn(0, localChunks.size - 1)
        val app = context.applicationContext as? MtlVaultApplication ?: return
        mainScope.launch {
            try {
                app.novelRepository.updateLastChapter(novelId, chapterId)
                app.novelRepository.updateReadingPosition(chapterId, paragraph)
            } catch (e: Exception) {
                AppLogger.w("TtsManager", "Failed to save TTS position: ${e.message}")
            }
        }
    }

    fun skipToNextChapter() {
        // Skipping forward (notification/headset "next") counts as finishing the chapter,
        // same as the on-screen Next button does.
        markChapterReadInBackground(currentChapterId)
        if (onNextChapterRequested != null) {
            onNextChapterRequested?.invoke()
        } else {
            loadAndPlayAdjacentChapter(forward = true)
        }
    }

    fun skipToPreviousChapter() {
        if (onPrevChapterRequested != null) {
            onPrevChapterRequested?.invoke()
        } else {
            loadAndPlayAdjacentChapter(forward = false)
        }
    }

    private fun loadAndPlayAdjacentChapter(forward: Boolean) {
        val novelId = currentNovelId ?: return
        val chapterId = currentChapterId ?: return
        val app = context.applicationContext as? MtlVaultApplication ?: return
        val shouldAutoPlay = isSpeakingActive || _playbackInfo.value.state == TtsState.PLAYING
        val genAtRequest = speakGeneration

        chapterTransitionJob?.cancel()
        chapterTransitionJob = mainScope.launch {
            val repository = app.novelRepository
            val currentChapter = repository.getChapterByIdSync(chapterId) ?: return@launch
            val targetChapter = if (forward) {
                repository.getNextChapter(novelId, currentChapter.orderIndex)
            } else {
                repository.getPrevChapter(novelId, currentChapter.orderIndex)
            }

            if (genAtRequest != speakGeneration) return@launch
            if (targetChapter != null) {
                val rendered = withContext(Dispatchers.Default) {
                    repository.getRenderedChapterContent(novelId, targetChapter)
                }
                if (genAtRequest != speakGeneration) return@launch
                if (shouldAutoPlay && !isSpeakingActive) return@launch
                playChapter(
                    novelId = novelId,
                    chapterId = targetChapter.id,
                    chapterTitle = targetChapter.title,
                    content = rendered,
                    startFromChunkIndex = 0,
                    maxChars = currentMaxChars,
                    startPaused = !shouldAutoPlay
                )
            } else {
                stop(triggerServiceStop = true)
            }
        }
    }

    fun isPlaying(): Boolean {
        return _playbackInfo.value.state == TtsState.PLAYING
    }

    fun isPlayingChapter(novelId: String, chapterId: String): Boolean {
        return (_playbackInfo.value.state == TtsState.PLAYING || _playbackInfo.value.state == TtsState.PAUSED) &&
                currentNovelId == novelId &&
                currentChapterId == chapterId
    }

    // ---- Sleep timer: pauses reading after N minutes, or when the current chapter ends ----
    private val _sleepTimer = MutableStateFlow(SleepTimerState())
    val sleepTimer: StateFlow<SleepTimerState> = _sleepTimer.asStateFlow()
    private var sleepJob: Job? = null

    fun setSleepTimerMinutes(minutes: Int) {
        sleepJob?.cancel()
        if (minutes <= 0) {
            _sleepTimer.value = SleepTimerState()
            sleepJob = null
            return
        }
        val endAt = System.currentTimeMillis() + minutes * 60_000L
        _sleepTimer.value = SleepTimerState(endAtMs = endAt, minutes = minutes)
        AppLogger.i("TtsManager", "Sleep timer set: $minutes min")
        sleepJob = mainScope.launch {
            // Poll wall-clock remaining time in short slices so deep sleep doesn't drift far from endAtMs
            while (true) {
                val remaining = endAt - System.currentTimeMillis()
                if (remaining <= 0L) break
                delay(minOf(remaining, 15_000L))
            }
            onSleepTimerExpired()
        }
    }

    fun setSleepAtChapterEnd() {
        sleepJob?.cancel()
        sleepJob = null
        _sleepTimer.value = SleepTimerState(atChapterEnd = true)
        AppLogger.i("TtsManager", "Sleep timer set: end of chapter")
    }

    fun cancelSleepTimer() {
        sleepJob?.cancel()
        sleepJob = null
        if (_sleepTimer.value.active) AppLogger.i("TtsManager", "Sleep timer cancelled")
        _sleepTimer.value = SleepTimerState()
    }

    private fun onSleepTimerExpired() {
        AppLogger.i("TtsManager", "Sleep timer expired: pausing")
        _sleepTimer.value = SleepTimerState()
        sleepJob = null
        if (_playbackInfo.value.state == TtsState.PLAYING) pause()
    }

    /** After an end-of-chapter sleep, make Play on the novel page continue with the NEXT chapter. */
    private fun pointToNextChapterInBackground() {
        val novelId = currentNovelId ?: return
        val chapterId = currentChapterId ?: return
        val app = context.applicationContext as? MtlVaultApplication ?: return
        mainScope.launch {
            try {
                val repo = app.novelRepository
                val current = repo.getChapterByIdSync(chapterId) ?: return@launch
                val next = repo.getNextChapter(novelId, current.orderIndex) ?: return@launch
                repo.updateLastChapter(novelId, next.id)
                repo.updateReadingPosition(next.id, 0)
            } catch (e: Exception) {
                AppLogger.w("TtsManager", "Failed to point to next chapter: ${e.message}")
            }
        }
    }

    /** Rough time left in the chapter, from the remaining characters and the speech rate. */
    fun estimatedRemainingSeconds(): Int {
        val localChunks = chunks
        if (localChunks.isEmpty()) return 0
        val from = currentChunkIndex.coerceIn(0, localChunks.size)
        var chars = 0
        for (i in from until localChunks.size) chars += localChunks[i].length
        return (chars / (15f * speechRate.coerceAtLeast(0.1f))).toInt()
    }

    /** Current speech rate (1.0 = normal); used to estimate how long a sentence takes to speak. */
    fun currentSpeechRate(): Float = speechRate

    fun setSpeechRate(rate: Float) {
        if (rate == speechRate) return
        speechRate = rate
        tts?.setSpeechRate(rate)
        apiRef?.updatePlaybackParams(rate, speechPitch)
        edge?.updatePlaybackParams(rate, speechPitch)
        if (useEdge && !useApi && isSpeakingActive && chunks.isNotEmpty()) {
            queueUpcoming(currentChunkIndex)
        }
    }

    fun setSpeechPitch(pitch: Float) {
        if (pitch == speechPitch) return
        speechPitch = pitch
        tts?.setPitch(pitch)
        apiRef?.updatePlaybackParams(speechRate, pitch)
        edge?.updatePlaybackParams(speechRate, pitch)
        if (useEdge && !useApi && isSpeakingActive && chunks.isNotEmpty()) {
            queueUpcoming(currentChunkIndex)
        }
    }

    /**
     * Gives the paragraph its speaker's voice (or the narrator's voice for narration) before it is
     * spoken. Characters without an assigned voice use the narrator's voice.
     */
    private fun applyVoiceForChunk(engine: TextToSpeech, chunkIndex: Int) {
        val cast = currentCast
        val speaker = chunkSpeakers.getOrNull(chunkIndex)
        val base = cast.narrator.ifBlank { selectedVoiceName ?: defaultVoiceName ?: "" }
        val wanted = if (speaker != null) cast.voiceFor(speaker).ifBlank { base } else base
        if (wanted.isBlank() || wanted == appliedVoiceName) return
        try {
            val voice = findVoice(engine, wanted)
            if (voice == null) {
                AppLogger.w("TtsManager", "Voice not found: '$wanted' (speaker=${speaker ?: "narration"}, chunk=$chunkIndex). Keeping '${appliedVoiceName}'")
                return
            }
            val res = engine.setVoice(voice)
            if (res == TextToSpeech.SUCCESS) {
                appliedVoiceName = wanted
            } else {
                appliedVoiceName = null
            }
            AppLogger.i("TtsManager", "Voice switch: speaker=${speaker ?: "narration"}, chunk=$chunkIndex, voice='$wanted', result=$res")
        } catch (e: Exception) {
            appliedVoiceName = null
            AppLogger.w("TtsManager", "Could not switch to voice $wanted: ${e.localizedMessage}")
        }
    }

    /**
     * Finds a voice by name. The list is cached, but voices can be added while the app is open
     * (for example a cloned voice), so a miss re-reads the engine's list once before giving up.
     */
    private fun findVoice(engine: TextToSpeech, name: String): android.speech.tts.Voice? {
        voiceByName?.get(name)?.let { return it }
        val fresh = engine.voices?.associateBy { it.name } ?: emptyMap()
        voiceByName = fresh
        return fresh[name]
    }

    /** Re-reads the voice cast of a novel after it was edited, so the change applies straight away. */
    fun reloadCast(novelId: String) {
        if (novelId == currentNovelId) {
            currentCast = voiceCastStore.load(novelId)
            apiCast = castStoreForApi(apiType).load(novelId)
        }
    }

    /** A speech engine installed on the phone: its package name and display name. */
    data class PhoneEngineInfo(val packageName: String, val label: String)

    /** A voice offered by the current phone speech engine. */
    data class PhoneVoiceInfo(val name: String, val label: String)

    /** Picks the speech engine for the phone voice ("" = the system default). */
    fun setPhoneEngine(packageName: String) {
        if (packageName == requestedEngine) return
        requestedEngine = packageName
        activeEngine = packageName
        selectedVoiceName = null
        mainScope.launch {
            val wasActive = isSpeakingActive
            try {
                tts?.stop()
            } catch (e: Exception) {
                AppLogger.w("TtsManager", "Error stopping TTS while switching engine: ${e.localizedMessage}")
            }
            if (isInitializing) {
                resumeAfterReinit = wasActive
                reinitRequested = true
            } else {
                initEngine {
                    if (wasActive && !useEdge && !useApi && isSpeakingActive) {
                        val resumeOffset = if (resumeChunkIndex == currentChunkIndex) resumeCharOffset else 0
                        prepareAndSpeakChunk(currentChunkIndex, resumeOffset)
                    }
                }
            }
        }
    }

    /** The speech engines installed on the phone (empty until the current engine has started). */
    fun getPhoneEngines(): List<PhoneEngineInfo> {
        return try {
            tts?.engines?.map { PhoneEngineInfo(it.name, it.label ?: it.name) } ?: emptyList()
        } catch (e: Exception) {
            AppLogger.w("TtsManager", "Could not list engines: ${e.localizedMessage}")
            emptyList()
        }
    }

    /** The voices of the current phone speech engine, English first. */
    fun getPhoneVoices(): List<PhoneVoiceInfo> {
        return try {
            val voices = tts?.voices ?: return emptyList()
            voiceByName = voices.associateBy { it.name }
            voices
                .sortedWith(
                    compareBy<android.speech.tts.Voice>({ !it.locale.language.equals("en", ignoreCase = true) }, { it.locale.toString() }, { it.name })
                )
                .map { PhoneVoiceInfo(it.name, it.name + "  (" + it.locale.displayName + ")") }
        } catch (e: Exception) {
            // Some engines throw when asked for their voices
            AppLogger.w("TtsManager", "Could not list voices: ${e.localizedMessage}")
            emptyList()
        }
    }

    /** Speaks a short sample with the phone engine and current voice. Does nothing while reading. */
    fun previewPhoneVoice(text: String, voiceName: String = "") {
        if (isSpeakingActive) return
        val engine = tts ?: return
        if (!isInitialized) return
        try {
            val targetName = voiceName.ifBlank { selectedVoiceName ?: defaultVoiceName.orEmpty() }
            if (targetName.isNotBlank()) {
                val voice = findVoice(engine, targetName)
                if (voice == null) {
                    AppLogger.w("TtsManager", "Preview: voice not found: '$targetName'")
                } else {
                    val res = engine.setVoice(voice)
                    appliedVoiceName = if (res == TextToSpeech.SUCCESS) targetName else null
                    AppLogger.i("TtsManager", "Preview voice='$targetName' result=$res")
                }
            }
            engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "preview_" + System.currentTimeMillis())
        } catch (e: Exception) {
            AppLogger.w("TtsManager", "Preview failed: ${e.localizedMessage}")
        }
    }

    /**
     * Changes the phone voice from the player and applies it right away: the sentence being read restarts
     * with the new voice. A narrator voice picked on this novel's Voices screen would override the choice,
     * so the choice replaces it. An empty name goes back to the default voice.
     */
    fun changePhoneVoiceNow(voiceName: String) {
        setVoice(voiceName)
        val novelId = currentNovelId
        if (novelId != null) try {
            val cast = voiceCastStore.load(novelId)
            if (cast.narrator.isNotBlank() && cast.narrator != voiceName) {
                val updated = cast.copy(narrator = voiceName)
                voiceCastStore.save(novelId, updated)
                currentCast = updated
            }
        } catch (e: Exception) {
            AppLogger.w("TtsManager", "Could not update narrator voice: ${e.localizedMessage}")
        }
        appliedVoiceName = null // make the next sentence set the voice again
        AppLogger.i("TtsManager", "Phone voice changed from the player: '${voiceName.ifBlank { "default" }}'")
        if (isSpeakingActive && !useEdge && !useApi) {
            mainScope.launch {
                try { tts?.stop() } catch (e: Exception) { }
                if (isSpeakingActive) {
                    val resumeOffset = if (resumeChunkIndex == currentChunkIndex) resumeCharOffset else 0
                    prepareAndSpeakChunk(currentChunkIndex, resumeOffset)
                }
            }
        }
    }

    fun setVoice(voiceName: String) {
        val normalized = voiceName.ifBlank { null }
        if (normalized == selectedVoiceName) return
        selectedVoiceName = normalized
        if (normalized == null) {
            appliedVoiceName = null
            val engine = tts ?: return
            val fallback = defaultVoiceName ?: return
            try {
                findVoice(engine, fallback)?.let {
                    engine.voice = it
                    appliedVoiceName = fallback
                }
            } catch (e: Exception) {
                AppLogger.w("TtsManager", "Could not restore default voice: ${e.localizedMessage}")
            }
            return
        }
        val engine = tts ?: return
        try {
            val target = findVoice(engine, normalized)
            if (target != null) {
                engine.voice = target
                appliedVoiceName = normalized
            }
        } catch (e: Exception) {
            AppLogger.w("TtsManager", "Could not set voice: ${e.localizedMessage}")
        }
    }

    fun sanitizeSpeechText(raw: String): String {
        var s = raw
        if (s.isEmpty()) return ""

        // 1. Safety check that input isn't absurdly long (truncate per chunk if > 4000 chars)
        if (s.length > 4000) {
            s = s.take(4000)
        }

        // 2. Strip residual HTML/XML tags
        s = s.replace(Regex("<[^>]+>"), " ")

        // 3. Unescape entities
        s = s.replace("&nbsp;", " ")
            .replace("&amp;", " and ")
            .replace("&lt;", " ")
            .replace("&gt;", " ")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&#39;", "'")
            .replace("&mdash;", " — ")
            .replace("&ndash;", " – ")
            .replace("&hellip;", " ... ")

        // 4. Remove unprintable control characters and zero-width spaces
        s = s.filter { ch ->
            val c = ch.code
            c == 0xA || c == 0xD || c == 0x9 ||
                    (c in 0x20..0xD7FF) ||
                    (c in 0xE000..0xFFFD)
        }

        // 5. Remove runs of repeated punctuation (e.g. ".....", "!!!!!", "????", ",,,,")
        s = s.replace(Regex("\\.{2,}"), ".")
        s = s.replace(Regex("!{2,}"), "!")
        s = s.replace(Regex("\\?{2,}"), "?")
        s = s.replace(Regex(",{2,}"), ",")

        // 6. Remove runs of decorative symbols that make TTS engines fail with ERROR_SYNTHESIS
        s = s.replace(Regex("[-*=_~]{2,}"), " ")

        // 7. Common abbreviations so TTS doesn't stumble
        s = replaceCommonAbbreviations(s)

        // 8. Roman numerals in chapter/volume titles or parentheses (e.g. "Chapter IV" -> "Chapter 4")
        s = replaceRomanNumerals(s)

        return s.trim()
    }

    private fun replaceCommonAbbreviations(text: String): String {
        var s = text
        s = s.replace(Regex("""\bMr\."""), "Mister")
        s = s.replace(Regex("""\bMrs\."""), "Missus")
        s = s.replace(Regex("""\bMs\."""), "Miss")
        s = s.replace(Regex("""\bDr\."""), "Doctor")
        s = s.replace(Regex("""\bProf\."""), "Professor")
        s = s.replace(Regex("""\bSt\."""), "Saint")
        s = s.replace(Regex("""\bvs\.""", RegexOption.IGNORE_CASE), "versus")
        s = s.replace(Regex("""\betc\.""", RegexOption.IGNORE_CASE), "etcetera")
        s = s.replace(Regex("""\be\.g\.""", RegexOption.IGNORE_CASE), "for example")
        s = s.replace(Regex("""\bi\.e\.""", RegexOption.IGNORE_CASE), "that is")
        s = s.replace(Regex("""\bCh\.(\s*\d+)""", RegexOption.IGNORE_CASE), "Chapter $1")
        s = s.replace(Regex("""\bVol\.(\s*\d+)""", RegexOption.IGNORE_CASE), "Volume $1")
        s = s.replace(Regex("""\bNo\.(\s*\d+)""", RegexOption.IGNORE_CASE), "Number $1")
        return s
    }

    private fun replaceRomanNumerals(text: String): String {
        val headingRegex = Regex("""(?i)\b(Chapter|Volume|Vol|Book|Part|Act|Scene|Section|Episode)\s+([IVXLCDM]+)\b""")
        var s = headingRegex.replace(text) { match ->
            val prefix = match.groupValues[1]
            val roman = match.groupValues[2]
            val dec = romanToDecimal(roman)
            if (dec != null) "$prefix $dec" else match.value
        }

        val parenRegex = Regex("""\(([IVXLCDM]+)\)""")
        s = parenRegex.replace(s) { match ->
            val roman = match.groupValues[1]
            val dec = romanToDecimal(roman)
            if (dec != null) "($dec)" else match.value
        }
        return s
    }

    private fun romanToDecimal(roman: String): Int? {
        val upper = roman.uppercase()
        val values = mapOf('I' to 1, 'V' to 5, 'X' to 10, 'L' to 50, 'C' to 100, 'D' to 500, 'M' to 1000)
        var total = 0
        var prev = 0
        for (i in upper.length - 1 downTo 0) {
            val v = values[upper[i]] ?: return null
            if (v < prev) {
                total -= v
            } else {
                total += v
                prev = v
            }
        }
        return if (total in 1..4999) total else null
    }

    private fun requestAudioFocus(): Boolean {
        val am = audioManager ?: return true
        val granted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val playbackAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(playbackAttributes)
                .setOnAudioFocusChangeListener(audioFocusChangeListener)
                .build()
            val result = am.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            if (result) audioFocusRequest = request
            result
        } else {
            @Suppress("DEPRECATION")
            am.requestAudioFocus(
                audioFocusChangeListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN
            ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
        AppLogger.i("TtsManager", "requestAudioFocus result: granted=$granted")
        return granted
    }

    private fun abandonAudioFocus() {
        val am = audioManager ?: return
        AppLogger.i("TtsManager", "abandonAudioFocus called")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
            audioFocusRequest = null
        } else {
            @Suppress("DEPRECATION")
            am.abandonAudioFocus(audioFocusChangeListener)
        }
    }

    fun releaseEngineIfIdle() {
        if (_playbackInfo.value.state == TtsState.IDLE) {
            AppLogger.i("TtsManager", "releaseEngineIfIdle: releasing TTS engine while idle")
            try {
                tts?.shutdown()
            } catch (e: Exception) {
                AppLogger.w("TtsManager", "TTS shutdown warning: ${e.localizedMessage}")
            }
            tts = null
            isInitialized = false
        }
    }

    fun shutdown() {
        AppLogger.i("TtsManager", "shutdown called")
        stop(triggerServiceStop = true)
        edge?.release()
        edge = null
        apiRef?.release()
        apiRef = null
        if (geminiClientCreated) {
            try { geminiClientInst.close() } catch (_: Exception) {}
        }
        if (openAiClientCreated) {
            try { openAiClientInst.close() } catch (_: Exception) {}
        }
        try {
            tts?.shutdown()
        } catch (e: Exception) {
            AppLogger.w("TtsManager", "TTS shutdown warning: ${e.localizedMessage}")
        }
        tts = null
        isInitialized = false
    }
}
