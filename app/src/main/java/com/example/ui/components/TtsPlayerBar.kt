package com.example.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.FastRewind
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.tts.SleepTimerState
import com.example.tts.TtsPlaybackInfo
import com.example.tts.TtsState
import com.example.tts.edge.EdgeProgress
import com.example.tts.edge.EdgeVoices
import com.example.tts.gemini.GeminiVoices
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TtsPlayerBar(
    playbackInfo: TtsPlaybackInfo,
    speechRate: Float,
    speechPitch: Float,
    onPlayPause: () -> Unit,
    onStop: () -> Unit,
    onPrevChapter: () -> Unit,
    onNextChapter: () -> Unit,
    onRateChange: (Float) -> Unit,
    onPitchChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    onPrevParagraph: () -> Unit = {},
    onNextParagraph: () -> Unit = {},
    onSeek: (Int) -> Unit = {},
    remainingSeconds: Int = 0,
    sleepTimer: SleepTimerState = SleepTimerState(),
    onSetSleepMinutes: (Int) -> Unit = {},
    onSetSleepAtChapterEnd: () -> Unit = {},
    onCancelSleep: () -> Unit = {},
    useEdge: Boolean = false,
    useApi: Boolean = false,
    useGemini: Boolean = false,
    edgeVoice: String = "",
    onUseEdgeChange: (Boolean) -> Unit = {},
    onEdgeVoiceChange: (String) -> Unit = {},
    edgeProgress: EdgeProgress = EdgeProgress(),
    edgeWifiOnly: Boolean = false,
    onEdgeWifiOnlyChange: (Boolean) -> Unit = {},
    onClearEdgeChapter: () -> Unit = {},
    onClearEdgeCache: () -> Unit = {},
    loadEdgeCacheSize: suspend () -> Long = { 0L },
    phoneVoice: String = "",
    apiVoice: String = "",
    apiType: String = "openai",
    apiConfigured: Boolean = false,
    onEngineChange: (String) -> Unit = {},
    onPhoneVoiceChange: (String) -> Unit = {},
    onApiVoiceChange: (String) -> Unit = {},
    /** Phone voices as (name, label) pairs. */
    loadPhoneVoices: () -> List<Pair<String, String>> = { emptyList() },
    /** Voices of the online API as (name, label) pairs. May ask a server, so it is a suspend call. */
    loadApiVoices: suspend () -> List<Pair<String, String>> = { emptyList() }
) {
    var showVoiceSheet by remember { mutableStateOf(false) }
    var showEdgeSheet by remember { mutableStateOf(false) }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("tts_player_bar"),
        shape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        shadowElevation = 8.dp
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 10.dp)
        ) {
            val isApiActive = useApi || useGemini
            val showStatus = playbackInfo.state == TtsState.PLAYING || playbackInfo.state == TtsState.PAUSED
            val showRing = (useEdge || isApiActive) && edgeProgress.total > 0

            if (showStatus || showRing) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (showStatus) {
                        val total = playbackInfo.totalChunks
                        val current = playbackInfo.currentChunkIndex.coerceIn(0, (total - 1).coerceAtLeast(0))
                        var dragValue by remember(playbackInfo.chapterId) { mutableStateOf<Float?>(null) }

                        Text(
                            text = if (total > 0) "¶ ${(dragValue?.toInt() ?: current) + 1} / $total" else "Speaking…",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(start = 4.dp)
                        )
                        if (total > 1) {
                            Slider(
                                value = dragValue ?: current.toFloat(),
                                onValueChange = { dragValue = it },
                                onValueChangeFinished = {
                                    dragValue?.let { onSeek(it.toInt().coerceIn(0, total - 1)) }
                                    dragValue = null
                                },
                                valueRange = 0f..(total - 1).toFloat(),
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(horizontal = 8.dp)
                                    .testTag("tts_seek")
                            )
                        } else {
                            Spacer(modifier = Modifier.weight(1f))
                        }
                        if (remainingSeconds > 0) {
                            Text(
                                text = if (remainingSeconds < 60) "<1 min" else "~${(remainingSeconds + 59) / 60} min",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(end = 6.dp)
                            )
                        }
                    } else {
                        Spacer(modifier = Modifier.weight(1f))
                    }
                    if (showRing) {
                        EdgeDownloadRing(
                            progress = edgeProgress,
                            onClick = { showEdgeSheet = true }
                        )
                    }
                }
            }

            // Main Transport Row
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                IconButton(
                    onClick = onPrevChapter,
                    modifier = Modifier.testTag("tts_prev_chapter")
                ) {
                    Icon(
                        imageVector = Icons.Default.SkipPrevious,
                        contentDescription = "Previous Chapter",
                        tint = MaterialTheme.colorScheme.onSurface
                    )
                }

                IconButton(
                    onClick = onPrevParagraph,
                    modifier = Modifier.testTag("tts_prev_paragraph")
                ) {
                    Icon(
                        imageVector = Icons.Default.FastRewind,
                        contentDescription = "Previous Paragraph",
                        tint = MaterialTheme.colorScheme.onSurface
                    )
                }

                val isPlaying = playbackInfo.state == TtsState.PLAYING
                FilledIconButton(
                    onClick = onPlayPause,
                    modifier = Modifier
                        .size(52.dp)
                        .testTag("tts_play_pause"),
                    shape = CircleShape,
                    colors = IconButtonDefaults.filledIconButtonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary
                    )
                ) {
                    Icon(
                        imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                        contentDescription = if (isPlaying) "Pause" else "Play",
                        modifier = Modifier.size(28.dp)
                    )
                }

                IconButton(
                    onClick = onNextParagraph,
                    modifier = Modifier.testTag("tts_next_paragraph")
                ) {
                    Icon(
                        imageVector = Icons.Default.FastForward,
                        contentDescription = "Next Paragraph",
                        tint = MaterialTheme.colorScheme.onSurface
                    )
                }

                IconButton(
                    onClick = onNextChapter,
                    modifier = Modifier.testTag("tts_next_chapter")
                ) {
                    Icon(
                        imageVector = Icons.Default.SkipNext,
                        contentDescription = "Next Chapter",
                        tint = MaterialTheme.colorScheme.onSurface
                    )
                }

                // Voice, Speed & Sleep Sheet Trigger (with subtle ochre dot when sleep timer is active)
                Box {
                    IconButton(
                        onClick = { showVoiceSheet = true },
                        modifier = Modifier.testTag("tts_toggle_settings")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Tune,
                            contentDescription = "TTS Voice and Sleep Settings",
                            tint = if (sleepTimer.active) MaterialTheme.colorScheme.secondary
                            else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (sleepTimer.active) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(top = 10.dp, end = 10.dp)
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.secondary)
                        )
                    }
                }
            }

            if (!playbackInfo.errorMessage.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = playbackInfo.errorMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.align(Alignment.CenterHorizontally)
                )
            }
        }
    }

    // Spacious Voice, Speed & Sleep Timer Modal Bottom Sheet
    if (showVoiceSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        val isApiActive = useApi || useGemini
        ModalBottomSheet(
            onDismissRequest = { showVoiceSheet = false },
            sheetState = sheetState,
            shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
            containerColor = MaterialTheme.colorScheme.surface
        ) {
            // false = Controls page (active engine, voice, speed, pitch, sleep); true = Engines page
            var enginePage by remember { mutableStateOf(false) }
            var rateDraft by remember(speechRate) { mutableFloatStateOf(speechRate) }
            var pitchDraft by remember(speechPitch) { mutableFloatStateOf(speechPitch) }
            val engineKey = if (useEdge) "edge" else if (isApiActive) "api" else ""
            val activeEngineShortLabel = when (engineKey) {
                "edge" -> "Edge neural"
                "api" -> if (apiType == "gemini") "Gemini API" else "Speech server"
                else -> "Phone voice"
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 24.dp)
            ) {
                // Header row: title + Stop action
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (enginePage) "Voice Engines" else "Narration & Sleep",
                            style = MaterialTheme.typography.headlineSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "${String.format("%.1fx", rateDraft)} speed • $activeEngineShortLabel",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    TextButton(
                        onClick = {
                            onStop()
                            showVoiceSheet = false
                        },
                        modifier = Modifier.testTag("tts_stop")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Stop,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Stop", color = MaterialTheme.colorScheme.error)
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                // Clean segmented page switcher (does not conflict with sliders or horizontal scroll)
                SingleChoiceSegmentedButtonRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("tts_sheet_switcher")
                ) {
                    SegmentedButton(
                        selected = !enginePage,
                        onClick = { enginePage = false },
                        shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                        modifier = Modifier.testTag("tts_engines_back")
                    ) {
                        Text("Controls", maxLines = 1)
                    }
                    SegmentedButton(
                        selected = enginePage,
                        onClick = { enginePage = true },
                        shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                        modifier = Modifier.testTag("tts_engines_open")
                    ) {
                        Text("Engines", maxLines = 1)
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))

                AnimatedContent(
                    targetState = enginePage,
                    transitionSpec = {
                        val direction = if (targetState) 1 else -1
                        (slideInHorizontally(animationSpec = tween(220)) { width -> direction * (width / 4) } +
                            fadeIn(animationSpec = tween(180))) togetherWith
                            (slideOutHorizontally(animationSpec = tween(200)) { width -> -direction * (width / 4) } +
                                fadeOut(animationSpec = tween(150)))
                    },
                    label = "tts_sheet_page_transition"
                ) { showEngines ->
                    if (showEngines) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 500.dp)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Text(
                                text = "Choose which speech engine reads aloud. Only one is active at a time.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            EngineOptionCard(
                                title = "Phone voice",
                                subtitle = "Your device's offline speech engine. Supports per-character casts.",
                                selected = engineKey == "",
                                enabled = true,
                                tag = "tts_engine_phone",
                                onSelect = { onEngineChange("") }
                            )
                            EngineOptionCard(
                                title = "Edge neural voice",
                                subtitle = "Natural Microsoft neural voices over the internet.",
                                selected = engineKey == "edge",
                                enabled = true,
                                tag = "tts_engine_edge",
                                onSelect = { onEngineChange("edge") }
                            )
                            EngineOptionCard(
                                title = "Online voice API",
                                subtitle = if (apiConfigured) {
                                    if (apiType == "gemini") {
                                        "Google Gemini 2.5 TTS • Ready"
                                    } else {
                                        "OpenAI-compatible server (Kokoro, etc.) • Ready"
                                    }
                                } else {
                                    if (apiType == "gemini") {
                                        "Not set up yet. Add your Gemini API key in Settings."
                                    } else {
                                        "Not set up yet. Add your server address in Settings."
                                    }
                                },
                                selected = engineKey == "api",
                                enabled = apiConfigured,
                                tag = "tts_engine_api",
                                onSelect = { onEngineChange("api") }
                            )
                        }
                    } else {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .verticalScroll(rememberScrollState())
                        ) {
                            // Active engine summary + voice picker
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(14.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f))
                            ) {
                                Column(modifier = Modifier.padding(14.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                                            Text(
                                                text = when (engineKey) {
                                                    "edge" -> "Edge neural voice"
                                                    "api" -> if (apiType == "gemini") "Online API (Google Gemini)" else "Online API (Kokoro / server)"
                                                    else -> "Phone voice"
                                                },
                                                style = MaterialTheme.typography.titleSmall,
                                                color = MaterialTheme.colorScheme.onSurface
                                            )
                                            Text(
                                                text = if (engineKey == "") "Speaking offline on your device" else "Streaming neural audio over internet",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        TextButton(
                                            onClick = { enginePage = true },
                                            modifier = Modifier.testTag("tts_switch_engine_link")
                                        ) {
                                            Text("Switch")
                                        }
                                    }

                                    Spacer(modifier = Modifier.height(10.dp))
                                    var voiceMenuOpen by remember { mutableStateOf(false) }
                                    var loadedVoices by remember(engineKey, apiType, voiceMenuOpen) {
                                        mutableStateOf<List<Pair<String, String>>?>(null)
                                    }
                                    LaunchedEffect(voiceMenuOpen, engineKey, apiType) {
                                        if (voiceMenuOpen) {
                                            loadedVoices = when (engineKey) {
                                                "api" -> loadApiVoices()
                                                "" -> loadPhoneVoices()
                                                else -> emptyList()
                                            }
                                        }
                                    }
                                    val currentVoiceLabel = when (engineKey) {
                                        "edge" -> EdgeVoices.labelFor(edgeVoice)
                                        "api" -> if (apiType == "gemini") {
                                            GeminiVoices.labelFor(apiVoice.ifBlank { GeminiVoices.DEFAULT })
                                        } else {
                                            apiVoice.ifBlank { "Default" }
                                        }
                                        else -> phoneVoice.ifBlank { "Default" }
                                    }
                                    Box(modifier = Modifier.fillMaxWidth()) {
                                        OutlinedButton(
                                            onClick = { voiceMenuOpen = true },
                                            shape = RoundedCornerShape(12.dp),
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .heightIn(min = 48.dp)
                                                .testTag("tts_voice_button")
                                        ) {
                                            Text("Voice: $currentVoiceLabel", maxLines = 1)
                                        }
                                        DropdownMenu(
                                            expanded = voiceMenuOpen,
                                            onDismissRequest = { voiceMenuOpen = false }
                                        ) {
                                            if (engineKey == "edge") {
                                                EdgeVoices.all.forEach { voice ->
                                                    DropdownMenuItem(
                                                        text = { Text(voice.label) },
                                                        onClick = {
                                                            onEdgeVoiceChange(voice.shortName)
                                                            voiceMenuOpen = false
                                                        }
                                                    )
                                                }
                                            } else {
                                                val list = loadedVoices
                                                DropdownMenuItem(
                                                    text = { Text("Default") },
                                                    onClick = {
                                                        if (engineKey == "api") onApiVoiceChange("") else onPhoneVoiceChange("")
                                                        voiceMenuOpen = false
                                                    }
                                                )
                                                if (list == null) {
                                                    DropdownMenuItem(text = { Text("Loading...") }, onClick = {})
                                                } else if (list.isEmpty()) {
                                                    DropdownMenuItem(
                                                        text = { Text("No voices found") },
                                                        onClick = { voiceMenuOpen = false }
                                                    )
                                                } else {
                                                    list.forEach { (name, label) ->
                                                        DropdownMenuItem(
                                                            text = { Text(label) },
                                                            onClick = {
                                                                if (engineKey == "api") onApiVoiceChange(name) else onPhoneVoiceChange(name)
                                                                voiceMenuOpen = false
                                                            }
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            Spacer(modifier = Modifier.height(16.dp))

                            // Speed Slider
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "Narration Speed",
                                    style = MaterialTheme.typography.titleSmall
                                )
                                Text(
                                    text = String.format("%.1fx", rateDraft),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            Slider(
                                value = rateDraft,
                                onValueChange = { rateDraft = it },
                                onValueChangeFinished = {
                                    if (rateDraft != speechRate) onRateChange(rateDraft)
                                },
                                valueRange = 0.5f..2.5f,
                                steps = 7
                            )

                            // Pitch Slider
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "Voice Pitch",
                                    style = MaterialTheme.typography.titleSmall
                                )
                                Text(
                                    text = String.format("%.1fx", pitchDraft),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            Slider(
                                value = pitchDraft,
                                onValueChange = { pitchDraft = it },
                                onValueChangeFinished = {
                                    if (pitchDraft != speechPitch) onPitchChange(pitchDraft)
                                },
                                valueRange = 0.5f..2.0f,
                                steps = 5
                            )

                            Spacer(modifier = Modifier.height(8.dp))
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                            Spacer(modifier = Modifier.height(14.dp))

                            // Sleep Timer
                            var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }
                            LaunchedEffect(sleepTimer.endAtMs) {
                                while (sleepTimer.endAtMs > 0L) {
                                    nowMs = System.currentTimeMillis()
                                    delay(15_000L)
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Bedtime,
                                        contentDescription = null,
                                        tint = if (sleepTimer.active) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Text(
                                        text = "Sleep Timer",
                                        style = MaterialTheme.typography.titleSmall
                                    )
                                }
                                Text(
                                    text = when {
                                        sleepTimer.endAtMs > 0L -> {
                                            val mins = ((sleepTimer.endAtMs - nowMs + 59_999L) / 60_000L).coerceAtLeast(1L)
                                            "Pauses in $mins min"
                                        }
                                        sleepTimer.atChapterEnd -> "Stops after chapter"
                                        else -> "Off"
                                    },
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (sleepTimer.active) MaterialTheme.colorScheme.secondary
                                    else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Spacer(modifier = Modifier.height(8.dp))
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                val chipColors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                                    selectedLabelColor = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                                FilterChip(
                                    selected = !sleepTimer.active,
                                    onClick = onCancelSleep,
                                    label = { Text("Off", fontSize = 12.sp) },
                                    shape = RoundedCornerShape(10.dp),
                                    colors = chipColors,
                                    modifier = Modifier.testTag("sleep_off")
                                )
                                listOf(15, 30, 45, 60).forEach { m ->
                                    FilterChip(
                                        selected = sleepTimer.endAtMs > 0L && sleepTimer.minutes == m,
                                        onClick = { onSetSleepMinutes(m) },
                                        label = { Text("$m min", fontSize = 12.sp) },
                                        shape = RoundedCornerShape(10.dp),
                                        colors = chipColors,
                                        modifier = Modifier.testTag("sleep_$m")
                                    )
                                }
                                FilterChip(
                                    selected = sleepTimer.atChapterEnd,
                                    onClick = onSetSleepAtChapterEnd,
                                    label = { Text("End of chapter", fontSize = 12.sp) },
                                    shape = RoundedCornerShape(10.dp),
                                    colors = chipColors,
                                    modifier = Modifier.testTag("sleep_chapter_end")
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showEdgeSheet) {
        EdgeDownloadSheet(
            progress = edgeProgress,
            wifiOnly = edgeWifiOnly,
            onWifiOnlyChange = onEdgeWifiOnlyChange,
            onClearChapter = onClearEdgeChapter,
            onClearCache = onClearEdgeCache,
            loadCacheSize = loadEdgeCacheSize,
            onDismiss = { showEdgeSheet = false }
        )
    }
}

/** Single-choice engine card on the "Engines" tab of the narration sheet. */
@Composable
private fun EngineOptionCard(
    title: String,
    subtitle: String,
    selected: Boolean,
    enabled: Boolean,
    tag: String,
    onSelect: () -> Unit
) {
    val borderColor = when {
        selected -> MaterialTheme.colorScheme.primary.copy(alpha = 0.75f)
        else -> MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)
    }
    val containerColor = when {
        selected -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f)
        !enabled -> MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.55f)
        else -> MaterialTheme.colorScheme.surfaceContainerLow
    }
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable(enabled = enabled, onClick = onSelect)
            .testTag(tag),
        shape = RoundedCornerShape(14.dp),
        color = containerColor,
        border = BorderStroke(if (selected) 1.5.dp else 1.dp, borderColor)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = if (enabled) MaterialTheme.colorScheme.onSurface
                        else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                    )
                    if (selected) {
                        Icon(
                            imageVector = Icons.Default.CheckCircle,
                            contentDescription = "Active engine",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (enabled) MaterialTheme.colorScheme.onSurfaceVariant
                    else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f)
                )
            }
            RadioButton(
                selected = selected,
                onClick = if (enabled) onSelect else null,
                enabled = enabled
            )
        }
    }
}
