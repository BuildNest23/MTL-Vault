package com.example.tts.edge

import android.content.Context
import android.media.AudioAttributes
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.media.MediaPlayer
import android.os.Looper
import android.os.PowerManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/**
 * Speaks one sentence at a time with Edge neural voices, a bit like Android's TextToSpeech.speak():
 * calling [speak] cancels whatever was playing, and the callback reports start / done / error.
 *
 * Audio is downloaded as MP3, cached on disk (so re-reading a sentence is instant and works
 * offline) and played with MediaPlayer.
 *
 * [syncQueue] keeps a background queue that downloads the whole rest of the chapter in reading
 * order, starting with the sentence being spoken, so playback almost never waits for the network.
 * When the chapter (or the voice / speed / pitch) changes, audio of the previous chapter is deleted.
 */
private const val QUEUE_PARALLEL = 3
private const val QUEUE_MAX_FAILURES = 3

/** How many sentences are downloaded ahead when the full-chapter download is switched off. */
private const val RESTRICTED_LOOKAHEAD = 3

/** What the download ring in the player bar shows about the current chapter. */
data class EdgeProgress(
    /** Total sentences the voice will speak in this chapter (0 = nothing to show). */
    val total: Int = 0,
    /** Sentences whose audio is on disk. */
    val done: Int = 0,
    /** Disk space used by this chapter's audio. */
    val bytes: Long = 0L,
    /** Position of the sentence being spoken, 0..total. */
    val currentIndex: Int = 0,
    /** The download gave up (probably offline). It tries again at the next sentence. */
    val stalled: Boolean = false,
    /** Only a few sentences ahead are downloaded because "Wi-Fi only" is on and Wi-Fi is not available. */
    val waitingForWifi: Boolean = false
)

class EdgeSpeaker(
    context: Context,
    private val progressSink: MutableStateFlow<EdgeProgress>? = null,
    /** Folder (inside the app cache) for downloaded sentence audio. */
    private val cacheFolder: String = "edge_tts",
    /** File extension of the downloaded audio. */
    private val extension: String = ".mp3",
    /**
     * Another speech service to download from instead of Edge (Gemini uses this). Gets the text and
     * the voice, and returns the audio file's bytes. Speed is then applied by the player only, so
     * changing the speed never downloads anything again.
     */
    private val customSynth: (suspend (text: String, voice: String) -> ByteArray)? = null,
    private val customClose: (() -> Unit)? = null,
    /** Extra scope key (e.g., model + server URL) hashed into cache filenames so config changes invalidate hits. */
    private val cacheScopeKey: () -> String = { "" },
    /** Max concurrent background prefetch downloads. Lower for rate-limited APIs like Gemini. */
    private val maxParallel: Int = QUEUE_PARALLEL
) {

    interface Callback {
        fun onStart(id: String)
        fun onDone(id: String)
        fun onError(id: String, message: String)
    }

    private data class Params(val voice: String, val rate: String, val pitch: String, val scope: String = "")

    private data class QueueCacheEntry(
        val chapterKey: String,
        val params: Params,
        val textsIdentity: Int,
        val textsSize: Int,
        val voicesHash: Int,
        val speakable: List<String>,
        val files: List<File>,
        val itemParams: List<Params>,
        val speakableIndexBefore: IntArray
    )

    private val appContext = context.applicationContext
    private val client: EdgeTtsClient? = if (customSynth == null) EdgeTtsClient() else null
    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val netGate = Semaphore(4)
    private val cacheDir = File(appContext.cacheDir, cacheFolder).apply { mkdirs() }
    private val inFlight = HashMap<String, Deferred<File>>()

    private val generation = AtomicInteger(0)
    private val cacheGeneration = AtomicInteger(0)
    private var job: Job? = null
    private var player: MediaPlayer? = null

    @Volatile private var liveRate = 1.0f
    @Volatile private var livePitch = 1.0f

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainScope.launch { block() }
        }
    }

    // "Standby" player: the NEXT sentence's MediaPlayer, already prepared and waiting. Preparing a
    // MediaPlayer takes ~100-300 ms, which was audible as a gap between sentences. All of these
    // are only touched on the main thread.
    private var standby: MediaPlayer? = null
    private var standbyPath: String? = null
    private var standbyReady = false
    private var warmJob: Job? = null

    // Chapter download queue (see syncQueue). queueChapter / queueParams are main-thread only;
    // trackedFiles is guarded by its own lock and holds the cache files that belong to the chapter.
    @Volatile private var queueJob: Job? = null
    private var queueChapter: String? = null
    private var queueParams: Params? = null
    private val trackedFiles = HashSet<String>()
    private var pendingCleanup = false
    @Volatile private var queueCache: QueueCacheEntry? = null

    /** When true, the full-chapter download only runs on an unmetered network (Wi-Fi). */
    @Volatile
    var wifiOnly = false

    // The chapter the user cleared by hand: only a few sentences ahead are downloaded for it.
    private var suspendedChapter: String? = null

    // Data behind the progress ring.
    @Volatile private var progressFiles: List<File> = emptyList()
    @Volatile private var progressStart = 0
    @Volatile private var progressStalled = false
    @Volatile private var progressWaitingForWifi = false
    private var progressJob: Job? = null

    // Small file that remembers which cached sentences belong to the chapter being read, so the
    // old chapter can still be cleaned up after the app was closed or killed.
    private val manifestFile = File(cacheDir, "chapter.manifest")

    init {
        loadManifest()
        ioScope.launch { pruneCache() }
    }

    private fun cancelInFlight() {
        val toCancel = synchronized(inFlight) {
            ArrayList(inFlight.values).also { inFlight.clear() }
        }
        for (d in toCancel) {
            d.cancel()
        }
    }

    private fun effectiveSpeed(rate: Float): Float =
        if (customSynth != null) rate.coerceIn(0.5f, 2.5f) else if (rate > 2f) rate / 2f else 1f

    private fun effectivePitch(pitch: Float): Float =
        if (customSynth != null) pitch.coerceIn(0.5f, 2.0f) else 1f

    /** Speaks [text]. Anything that is currently playing is stopped first. */
    fun speak(id: String, text: String, voice: String, rate: Float, pitch: Float, callback: Callback) {
        val gen = generation.incrementAndGet()
        liveRate = rate
        livePitch = pitch
        runOnMain {
            if (gen != generation.get()) return@runOnMain
            stopPlaybackOnMain()

            if (text.none { it.isLetterOrDigit() }) {
                // Nothing the voice could say (just punctuation): treat as instantly finished.
                mainScope.launch { if (gen == generation.get()) callback.onDone(id) }
                return@runOnMain
            }

            val params = Params(voice, rateString(rate), pitchString(pitch), cacheScopeKey())

            // If this sentence was pre-warmed, take its ready player right now (before anything else
            // can replace it).
            var warm: MediaPlayer? = claimStandby(cacheFile(text, params))

            val launched = mainScope.launch {
                try {
                    val file = awaitAudio(text, params)
                    if (gen != generation.get()) return@launch
                    val handedOver = warm
                    warm = null
                    val currentSpeed = effectiveSpeed(liveRate)
                    val currentPitch = effectivePitch(livePitch)
                    play(file, id, gen, currentSpeed, currentPitch, callback, handedOver)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (gen == generation.get()) {
                        callback.onError(id, e.message ?: e.javaClass.simpleName)
                    }
                }
            }
            // If the job ended without using the warm player, don't leak it.
            launched.invokeOnCompletion {
                warm?.let { unused -> releasePlayer(unused) }
                warm = null
            }
            job = launched
        }
    }

    /**
     * Keeps the chapter downloading in the background, in reading order.
     * [texts] is the WHOLE chapter in reading order and [startIndex] is the sentence being spoken
     * now. Everything from there to the end is downloaded. Call it for every sentence: it restarts
     * the queue from the current position (so jumps, voice / speed changes and new chapters are
     * handled automatically), and sentences that are already on disk are skipped in a blink.
     *
     * When [chapterKey] or the voice / rate / pitch changes, audio of the previous chapter that
     * is not needed any more is deleted. The same call keeps the progress ring up to date.
     */
    fun syncQueue(
        chapterKey: String, texts: List<String>, startIndex: Int,
        voice: String, rate: Float, pitch: Float,
        /** Optional voice for each text (same order as [texts]); null = [voice] for all. */
        voices: List<String>? = null
    ) {
        runOnMain {
            val scope = cacheScopeKey()
            // For multi-speaker chapters, keep a stable marker in queueParams so speaker changes
            // between paragraphs don't trigger manifest thrashing or cache cleanup.
            val queueVoiceKey = if (voices != null) "multi" else voice
            val params = Params(queueVoiceKey, rateString(rate), pitchString(pitch), scope)
            if (chapterKey != queueChapter) suspendedChapter = null
            val chapterOrParamsChanged = chapterKey != queueChapter || params != queueParams
            if (chapterOrParamsChanged) {
                synchronized(trackedFiles) { pendingCleanup = true }
                cancelInFlight()
                queueCache = null
            }
            queueChapter = chapterKey
            queueParams = params
            val clearedByUser = chapterKey == suspendedChapter
            queueJob?.cancel()
            queueJob = ioScope.launch {
                val textsHash = texts.hashCode()
                val voicesHash = voices?.hashCode() ?: 0
                val cached = queueCache
                val entry = if (
                    cached != null &&
                    cached.chapterKey == chapterKey &&
                    cached.params == params &&
                    cached.textsSize == texts.size &&
                    cached.textsIdentity == textsHash &&
                    cached.voicesHash == voicesHash
                ) {
                    cached
                } else {
                    val speakable = ArrayList<String>(texts.size)
                    val files = ArrayList<File>(texts.size)
                    val itemParams = ArrayList<Params>(texts.size)
                    val prefixCounts = IntArray(texts.size + 1)
                    var count = 0
                    for ((i, t) in texts.withIndex()) {
                        prefixCounts[i] = count
                        if (t.none { it.isLetterOrDigit() }) continue
                        val itemVoice = if (voices != null && i < voices.size) voices[i] else voice
                        val p = Params(itemVoice, params.rate, params.pitch, scope)
                        speakable.add(t)
                        itemParams.add(p)
                        files.add(cacheFile(t, p))
                        count++
                    }
                    prefixCounts[texts.size] = count
                    QueueCacheEntry(
                        chapterKey = chapterKey,
                        params = params,
                        textsIdentity = textsHash,
                        textsSize = texts.size,
                        voicesHash = voicesHash,
                        speakable = speakable,
                        files = files,
                        itemParams = itemParams,
                        speakableIndexBefore = prefixCounts
                    ).also { queueCache = it }
                }

                val speakable = entry.speakable
                val files = entry.files
                val itemParams = entry.itemParams
                val clampedStart = startIndex.coerceIn(0, texts.size)
                val startSpeakable = entry.speakableIndexBefore[clampedStart]

                val names = HashSet<String>(files.size * 2)
                for (f in files) names.add(f.name)
                synchronized(trackedFiles) {
                    var cleaned = false
                    if (pendingCleanup) {
                        pendingCleanup = false
                        cleaned = true
                        for (name in trackedFiles) {
                            if (name !in names) File(cacheDir, name).delete()
                        }
                        trackedFiles.clear()
                    }
                    val grew = trackedFiles.addAll(names)
                    if (cleaned || grew) saveManifest(chapterKey, params)
                }

                val waitingForWifi = wifiOnly && !isUnmetered()
                progressFiles = files
                progressStart = startSpeakable
                progressStalled = false
                progressWaitingForWifi = waitingForWifi

                val end = if (waitingForWifi || clearedByUser) {
                    minOf(files.size, startSpeakable + RESTRICTED_LOOKAHEAD)
                } else {
                    files.size
                }
                runQueue(speakable, files, itemParams, startSpeakable, end)
            }
            startProgressLoop()
        }
    }

    /** Stops the background chapter download (the files already downloaded are kept). */
    fun stopQueue() {
        runOnMain {
            queueJob?.cancel()
            queueJob = null
            progressJob?.cancel()
            progressJob = null
            cancelInFlight()
        }
    }

    private suspend fun runQueue(texts: List<String>, files: List<File>, params: List<Params>, from: Int, to: Int) {
        val gate = Semaphore(maxParallel.coerceAtLeast(1))
        val failures = AtomicInteger(0)
        coroutineScope {
            for (i in from until to) {
                val file = files[i]
                if (file.exists() && file.length() > 0L) continue
                gate.acquire()
                if (failures.get() >= QUEUE_MAX_FAILURES) {
                    // Probably offline. The queue is restarted at the next sentence.
                    gate.release()
                    progressStalled = true
                    break
                }
                launch {
                    try {
                        startSynthesis(texts[i], params[i]).await()
                        failures.set(0)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        failures.incrementAndGet()
                    } finally {
                        gate.release()
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ progress ring

    /** Publishes progress twice a second while the queue is working, then once more when it ends. */
    private fun startProgressLoop() {
        if (progressSink == null) return
        progressJob?.cancel()
        progressJob = ioScope.launch {
            while (true) {
                val running = queueJob?.isActive == true
                publishProgress()
                if (!running) break
                delay(500)
            }
        }
    }

    private fun publishProgress() {
        val sink = progressSink ?: return
        val files = progressFiles
        var done = 0
        var bytes = 0L
        val seen = HashSet<String>()
        for (f in files) {
            val len = f.length()
            if (len > 0L) {
                done++
                if (seen.add(f.name)) bytes += len
            }
        }
        sink.value = EdgeProgress(
            total = files.size,
            done = done,
            bytes = bytes,
            currentIndex = progressStart.coerceIn(0, files.size),
            stalled = progressStalled && done < files.size,
            waitingForWifi = progressWaitingForWifi && done < files.size
        )
    }

    private fun isUnmetered(): Boolean {
        return try {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val net = cm.activeNetwork ?: return true // offline: the normal failure handling deals with it
            val caps = cm.getNetworkCapabilities(net) ?: return true
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        } catch (e: Exception) {
            true
        }
    }

    /** Total size of all downloaded Edge audio. Reads the disk, so call it off the main thread. */
    fun cacheSizeBytes(): Long {
        return try {
            (cacheDir.listFiles() ?: emptyArray()).filter { it.name.endsWith(extension) }.sumOf { it.length() }
        } catch (e: Exception) {
            0L
        }
    }

    /** Deletes the audio of the chapter being read. Only a few sentences ahead are fetched for it afterwards. */
    fun clearChapter() {
        runOnMain {
            val key = queueChapter
            val params = queueParams
            suspendedChapter = key
            cacheGeneration.incrementAndGet()
            queueJob?.cancel()
            queueJob = null
            progressJob?.cancel()
            progressJob = null
            warmJob?.cancel()
            warmJob = null
            cancelInFlight()
            discardStandby()
            ioScope.launch {
                synchronized(trackedFiles) {
                    for (name in trackedFiles) File(cacheDir, name).delete()
                    trackedFiles.clear()
                    if (key != null && params != null) saveManifest(key, params)
                }
                publishProgress()
            }
        }
    }

    /** Reads the saved chapter list. Runs once at start-up (the file is small). */
    private fun loadManifest() {
        try {
            if (!manifestFile.exists()) return
            val lines = manifestFile.readLines()
            if (lines.size < 2) return
            val bits = lines[1].split("|")
            if (bits.size < 3) return
            queueChapter = lines[0]
            queueParams = Params(bits[0], bits[1], bits[2], bits.getOrElse(3) { "" })
            synchronized(trackedFiles) {
                for (i in 2 until lines.size) {
                    if (lines[i].isNotBlank()) trackedFiles.add(lines[i].trim())
                }
            }
        } catch (e: Exception) {
            // A damaged manifest only means old audio is cleaned up by the size limit instead.
        }
    }

    /** Saves which chapter / settings the cached sentences belong to. Call while holding the trackedFiles lock. */
    private fun saveManifest(chapterKey: String, params: Params) {
        try {
            val tmp = File(cacheDir, "chapter.manifest.tmp")
            val sb = StringBuilder()
            sb.append(chapterKey).append('\n')
            sb.append(params.voice).append('|').append(params.rate).append('|').append(params.pitch)
                .append('|').append(params.scope).append('\n')
            for (name in trackedFiles) sb.append(name).append('\n')
            tmp.writeText(sb.toString())
            if (!tmp.renameTo(manifestFile)) {
                manifestFile.writeText(sb.toString())
                tmp.delete()
            }
        } catch (e: Exception) {
            // best effort
        }
    }

    /** Prepares a player for the very next sentence so it can start with no delay. */
    fun warmNext(text: String, voice: String, rate: Float, pitch: Float) {
        if (text.none { it.isLetterOrDigit() }) return
        runOnMain {
            warmUp(text, Params(voice, rateString(rate), pitchString(pitch), cacheScopeKey()))
        }
    }

    /** Waits for [text]'s audio, then prepares a MediaPlayer for it and keeps it on standby. */
    private fun warmUp(text: String, params: Params) {
        val target = cacheFile(text, params).absolutePath
        if (standbyPath == target) return
        warmJob?.cancel()
        warmJob = mainScope.launch {
            try {
                val file = awaitAudio(text, params)
                if (standbyPath == file.absolutePath) return@launch
                discardStandby()
                val mp = MediaPlayer()
                standby = mp
                standbyPath = file.absolutePath
                standbyReady = false
                try {
                    configurePlayer(mp)
                    mp.setDataSource(file.absolutePath)
                    mp.setOnPreparedListener { p -> if (standby === p) standbyReady = true }
                    mp.setOnErrorListener { p, _, _ ->
                        file.delete()
                        if (standby === p) discardStandby() else releasePlayer(p)
                        true
                    }
                    mp.prepareAsync()
                } catch (e: Exception) {
                    file.delete()
                    discardStandby()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Warm-up is an optimisation only; speak() still works without it.
            }
        }
    }

    private fun claimStandby(file: File): MediaPlayer? {
        val mp = standby ?: return null
        if (!standbyReady || standbyPath != file.absolutePath) return null
        standby = null
        standbyPath = null
        standbyReady = false
        mp.setOnPreparedListener(null)
        mp.setOnErrorListener(null)
        return mp
    }

    private fun discardStandby() {
        val mp = standby
        standby = null
        standbyPath = null
        standbyReady = false
        if (mp != null) releasePlayer(mp)
    }

    private fun configurePlayer(mp: MediaPlayer) {
        mp.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        mp.setWakeMode(appContext, PowerManager.PARTIAL_WAKE_LOCK)
    }

    private fun stopPlaybackOnMain() {
        job?.cancel()
        job = null
        val current = player
        if (current != null) releasePlayer(current)
    }

    /** Applies updated speed/pitch immediately to the currently playing sentence when supported. */
    fun updatePlaybackParams(rate: Float, pitch: Float) {
        liveRate = rate
        livePitch = pitch
        val speed = effectiveSpeed(rate)
        val pitchVal = effectivePitch(pitch)
        runOnMain {
            val mp = player ?: return@runOnMain
            try {
                if (mp.isPlaying) {
                    val params = mp.playbackParams
                    params.speed = speed
                    params.pitch = pitchVal
                    mp.playbackParams = params
                }
            } catch (_: Exception) {
                // Next sentence will still apply the updated rate/pitch.
            }
        }
    }

    /** Stops playback immediately. Safe to call at any time. */
    fun stop() {
        generation.incrementAndGet()
        runOnMain { stopPlaybackOnMain() }
    }

    fun release() {
        generation.incrementAndGet()
        cacheGeneration.incrementAndGet()
        runOnMain {
            stopPlaybackOnMain()
            warmJob?.cancel()
            warmJob = null
            queueJob?.cancel()
            queueJob = null
            progressJob?.cancel()
            progressJob = null
            cancelInFlight()
            discardStandby()
            mainScope.cancel()
            ioScope.cancel()
            client?.close()
            customClose?.invoke()
        }
    }

    // ------------------------------------------------------------------ audio files

    private suspend fun awaitAudio(text: String, params: Params): File {
        val file = cacheFile(text, params)
        if (file.exists() && file.length() > 0L) {
            file.setLastModified(System.currentTimeMillis())
            return file
        }
        return startSynthesis(text, params).await()
    }

    private fun startSynthesis(text: String, params: Params): Deferred<File> {
        val file = cacheFile(text, params)
        val key = file.name
        val startCacheGen = cacheGeneration.get()
        return synchronized(inFlight) {
            val existing = inFlight[key]
            if (existing != null && existing.isActive) {
                existing
            } else {
                val deferred = ioScope.async {
                    try {
                        netGate.withPermit {
                            if (file.exists() && file.length() > 0L) {
                                file
                            } else {
                                val bytes = customSynth?.invoke(text, params.voice)
                                    ?: client!!.synthesize(text, params.voice, params.rate, params.pitch)
                                if (cacheGeneration.get() != startCacheGen) {
                                    throw CancellationException("Cache cleared during synthesis")
                                }
                                cacheDir.mkdirs()
                                val tmp = File(cacheDir, "$key.tmp")
                                tmp.writeBytes(bytes)
                                if (!tmp.renameTo(file)) {
                                    file.writeBytes(bytes)
                                    tmp.delete()
                                }
                                file
                            }
                        }
                    } finally {
                        synchronized(inFlight) { inFlight.remove(key) }
                    }
                }
                inFlight[key] = deferred
                deferred
            }
        }
    }

    private fun cacheFile(text: String, params: Params): File {
        val raw = if (params.scope.isNotEmpty()) {
            params.scope + "|" + params.voice + "|" + params.rate + "|" + params.pitch + "|" + text
        } else {
            params.voice + "|" + params.rate + "|" + params.pitch + "|" + text
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        val digits = "0123456789abcdef"
        val hex = StringBuilder(digest.size * 2 + 4)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            hex.append(digits[v shr 4]).append(digits[v and 0x0F])
        }
        return File(cacheDir, hex.toString() + extension)
    }

    private fun pruneCache() {
        try {
            val files = cacheDir.listFiles() ?: return
            for (f in files) {
                if (f.name.endsWith(".tmp")) f.delete()
            }
            val mp3s = files.filter { it.name.endsWith(extension) && it.exists() }
            var total = mp3s.sumOf { it.length() }
            val maxBytes = 150L * 1024L * 1024L
            val targetBytes = 100L * 1024L * 1024L
            if (total <= maxBytes) return
            for (f in mp3s.sortedBy { it.lastModified() }) {
                if (total <= targetBytes) break
                val size = f.length()
                if (f.delete()) total -= size
            }
        } catch (e: Exception) {
            // Cache cleanup is best effort only.
        }
    }

    /** Deletes all downloaded sentence audio. */
    fun clearCache(suspendChapter: Boolean = true) {
        runOnMain {
            if (suspendChapter) suspendedChapter = queueChapter
            cacheGeneration.incrementAndGet()
            queueCache = null
            queueJob?.cancel()
            queueJob = null
            progressJob?.cancel()
            progressJob = null
            warmJob?.cancel()
            warmJob = null
            cancelInFlight()
            discardStandby()
            progressFiles = emptyList()
            progressStart = 0
            progressStalled = false
            progressWaitingForWifi = false
            progressSink?.value = EdgeProgress()
            ioScope.launch {
                try {
                    synchronized(trackedFiles) { trackedFiles.clear() }
                    cacheDir.listFiles()?.forEach { it.delete() }
                } catch (e: Exception) {
                    // ignore
                }
            }
        }
    }

    // ------------------------------------------------------------------ playback

    private suspend fun play(
        file: File, id: String, gen: Int, speed: Float, pitch: Float, callback: Callback, warm: MediaPlayer? = null
    ) {
        if (gen != generation.get()) {
            warm?.let { releasePlayer(it) }
            return
        }
        suspendCancellableCoroutine<Unit> { cont ->
            if (gen != generation.get()) {
                warm?.let { releasePlayer(it) }
                if (cont.isActive) cont.resume(Unit)
                return@suspendCancellableCoroutine
            }
            val mp = warm ?: MediaPlayer()
            player = mp
            var released = false

            fun cleanup() {
                if (released) return
                released = true
                releasePlayer(mp)
            }

            fun finish() {
                cleanup()
                if (cont.isActive) cont.resume(Unit)
            }

            cont.invokeOnCancellation {
                runOnMain { cleanup() }
            }

            fun begin(prepared: MediaPlayer) {
                if (gen != generation.get() || !cont.isActive) {
                    finish()
                } else {
                    prepared.start()
                    val activeSpeed = effectiveSpeed(liveRate)
                    val activePitch = effectivePitch(livePitch)
                    if (activeSpeed != 1f || activePitch != 1f) {
                        try {
                            val params = prepared.playbackParams
                            if (activeSpeed != 1f) params.speed = activeSpeed
                            if (activePitch != 1f) params.pitch = activePitch
                            prepared.playbackParams = params
                        } catch (e: Exception) {
                            // Player-side speed/pitch above hardware limits is optional; play normally.
                        }
                    }
                    callback.onStart(id)
                }
            }

            try {
                mp.setOnCompletionListener {
                    finish()
                    if (gen == generation.get()) callback.onDone(id)
                }
                mp.setOnErrorListener { _, what, extra ->
                    finish()
                    // Remove corrupt cached file so replays re-download instead of failing permanently.
                    file.delete()
                    if (gen == generation.get()) callback.onError(id, "Audio playback error ($what/$extra)")
                    true
                }
                if (warm != null) {
                    // Already prepared while the previous sentence was playing: start instantly.
                    begin(mp)
                } else {
                    configurePlayer(mp)
                    mp.setDataSource(file.absolutePath)
                    mp.setOnPreparedListener { prepared -> begin(prepared) }
                    mp.prepareAsync()
                }
            } catch (e: Exception) {
                finish()
                // A broken cached file would fail forever, so remove it.
                file.delete()
                if (gen == generation.get()) callback.onError(id, e.message ?: "Could not play audio")
            }
        }
    }

    private fun releasePlayer(mp: MediaPlayer) {
        try {
            mp.setOnPreparedListener(null)
            mp.setOnCompletionListener(null)
            mp.setOnErrorListener(null)
            mp.reset()
        } catch (e: Exception) {
            // already released
        }
        try {
            mp.release()
        } catch (e: Exception) {
            // already released
        }
        if (player === mp) player = null
    }

    // ------------------------------------------------------------------ rate and pitch

    /** App rate 0.5x..2.5x -> Edge percent. The service handles up to +100%; the rest is done by the player. */
    private fun rateString(rate: Float): String {
        if (customSynth != null) return "+0%"
        val percent = ((rate - 1f) * 100f).roundToInt().coerceIn(-50, 100)
        return String.format(Locale.US, "%+d%%", percent)
    }

    /** App pitch 0.5..2.0 (1.0 = normal) -> Edge Hertz offset. */
    private fun pitchString(pitch: Float): String {
        if (customSynth != null) return "+0Hz"
        val hertz = ((pitch - 1f) * 50f).roundToInt().coerceIn(-100, 100)
        return String.format(Locale.US, "%+dHz", hertz)
    }
}
