package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.model.ReaderSettings
import com.example.ui.theme.LoraFontFamily
import com.example.ui.theme.PlusJakartaSansFontFamily
import com.example.ui.theme.ReaderAmberBg
import com.example.ui.theme.ReaderAmberText
import com.example.ui.theme.ReaderDarkBg
import com.example.ui.theme.ReaderDarkText
import com.example.ui.theme.ReaderEinkBg
import com.example.ui.theme.ReaderEinkText
import com.example.ui.theme.ReaderLightBg
import com.example.ui.theme.ReaderLightText
import com.example.ui.theme.ReaderMistBg
import com.example.ui.theme.ReaderMistText
import com.example.ui.theme.ReaderNightBg
import com.example.ui.theme.ReaderNightText
import com.example.ui.theme.ReaderSageBg
import com.example.ui.theme.ReaderSageText
import com.example.ui.theme.ReaderSepiaBg
import com.example.ui.theme.ReaderSepiaText

private data class PaperThemeOption(
    val id: String,
    val label: String,
    val bg: Color,
    val fg: Color
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReaderSettingsBottomSheet(
    settings: ReaderSettings,
    onUpdateSettings: (ReaderSettings) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .navigationBarsPadding()
                .padding(bottom = 24.dp)
        ) {
            Text(
                text = "Reading Room",
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = "Paper tone, warmth, typeface, and rhythm",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(modifier = Modifier.height(18.dp))

            // Visual Paper Theme Swatches (4x2 Eye-Comfort Grid)
            Text(
                text = "PAPER THEME",
                style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 1.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(10.dp))

            val themes = listOf(
                PaperThemeOption("light", "Linen", ReaderLightBg, ReaderLightText),
                PaperThemeOption("sage", "Sage", ReaderSageBg, ReaderSageText),
                PaperThemeOption("mist", "Mist", ReaderMistBg, ReaderMistText),
                PaperThemeOption("eink", "E-Ink", ReaderEinkBg, ReaderEinkText),
                PaperThemeOption("sepia", "Sepia", ReaderSepiaBg, ReaderSepiaText),
                PaperThemeOption("dark", "Study", ReaderDarkBg, ReaderDarkText),
                PaperThemeOption("amber", "Amber", ReaderAmberBg, ReaderAmberText),
                PaperThemeOption("night", "Night", ReaderNightBg, ReaderNightText)
            )

            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                themes.chunked(4).forEach { rowThemes ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        rowThemes.forEach { theme ->
                            val isSelected = settings.theme == theme.id
                            Surface(
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("reader_theme_${theme.id}")
                                    .clickable { onUpdateSettings(settings.copy(theme = theme.id)) },
                                shape = RoundedCornerShape(14.dp),
                                color = theme.bg,
                                border = BorderStroke(
                                    width = if (isSelected) 2.5.dp else 1.dp,
                                    color = if (isSelected) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)
                                    }
                                )
                            ) {
                                Column(
                                    modifier = Modifier.padding(vertical = 9.dp, horizontal = 4.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally
                                ) {
                                    Text(
                                        text = "Aa",
                                        fontFamily = LoraFontFamily,
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 17.sp,
                                        color = theme.fg
                                    )
                                    Spacer(modifier = Modifier.height(2.dp))
                                    Text(
                                        text = theme.label,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = theme.fg.copy(alpha = if (isSelected) 1f else 0.72f),
                                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(18.dp))

            // Typeface Choice
            Text(
                text = "TYPEFACE",
                style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 1.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(8.dp))

            val fontOptions = listOf(
                Triple("serif", "Lora Serif", LoraFontFamily),
                Triple("sans", "Jakarta Sans", PlusJakartaSansFontFamily),
                Triple("system", "System", FontFamily.Default)
            )
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                fontOptions.forEachIndexed { index, (key, label, family) ->
                    val selected = if (key == "serif") {
                        settings.fontFamily == "serif" || (settings.fontFamily != "sans" && settings.fontFamily != "system")
                    } else {
                        settings.fontFamily == key
                    }
                    SegmentedButton(
                        selected = selected,
                        onClick = { onUpdateSettings(settings.copy(fontFamily = key)) },
                        shape = SegmentedButtonDefaults.itemShape(index = index, count = fontOptions.size)
                    ) {
                        Text(
                            text = label,
                            fontFamily = family,
                            fontSize = 12.sp,
                            maxLines = 1
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(18.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            Spacer(modifier = Modifier.height(14.dp))

            // Font Size Slider
            var fontSizeDraft by remember(settings.fontSize) {
                mutableFloatStateOf(settings.fontSize.toFloat())
            }
            val displayFontSize = kotlin.math.round(fontSizeDraft).toInt()
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Text Size",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "$displayFontSize sp",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold
                )
            }
            Slider(
                value = fontSizeDraft,
                onValueChange = { fontSizeDraft = it },
                onValueChangeFinished = {
                    val committed = kotlin.math.round(fontSizeDraft).toInt()
                    if (committed != settings.fontSize) {
                        onUpdateSettings(settings.copy(fontSize = committed))
                    }
                },
                valueRange = 12f..32f,
                steps = 9
            )

            Spacer(modifier = Modifier.height(6.dp))

            // Line Height Slider
            var lineHeightDraft by remember(settings.lineHeight) {
                mutableFloatStateOf(settings.lineHeight)
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Line Spacing",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = String.format("%.2f×", lineHeightDraft),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold
                )
            }
            Slider(
                value = lineHeightDraft,
                onValueChange = { lineHeightDraft = it },
                onValueChangeFinished = {
                    if (lineHeightDraft != settings.lineHeight) {
                        onUpdateSettings(settings.copy(lineHeight = lineHeightDraft))
                    }
                },
                valueRange = 1.2f..2.4f,
                steps = 11
            )

            Spacer(modifier = Modifier.height(10.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            Spacer(modifier = Modifier.height(14.dp))

            // Eye Comfort Section
            Text(
                text = "EYE COMFORT",
                style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 1.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(10.dp))

            // Reader Warmth Tint Slider (0%..30%)
            var warmthDraft by remember(settings.readerWarmth) {
                mutableFloatStateOf(settings.readerWarmth.coerceIn(0f, 0.30f))
            }
            val warmthPercent = kotlin.math.round(warmthDraft * 100f).toInt()
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Warmth Tint",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = if (warmthPercent == 0) "Off" else "$warmthPercent%",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold
                )
            }
            Slider(
                value = warmthDraft,
                onValueChange = { warmthDraft = it },
                onValueChangeFinished = {
                    val committed = (kotlin.math.round(warmthDraft * 100f) / 100f).coerceIn(0f, 0.30f)
                    if (committed != settings.readerWarmth) {
                        onUpdateSettings(settings.copy(readerWarmth = committed))
                    }
                },
                valueRange = 0f..0.30f,
                steps = 5,
                modifier = Modifier.testTag("reader_warmth_slider")
            )

            Spacer(modifier = Modifier.height(6.dp))

            // TTS Spotlight Toggle
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(
                        text = "TTS Spotlight",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "Gently dim surrounding paragraphs while listening",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = settings.ttsSpotlight,
                    onCheckedChange = { onUpdateSettings(settings.copy(ttsSpotlight = it)) },
                    modifier = Modifier.testTag("reader_tts_spotlight_switch")
                )
            }
        }
    }
}
