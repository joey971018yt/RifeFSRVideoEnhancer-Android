package com.rifefsr.videoenhancer.ui

import android.net.Uri
import android.widget.MediaController
import android.widget.VideoView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.HdrOn
import androidx.compose.material.icons.rounded.HighQuality
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.SaveAlt
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.rifefsr.videoenhancer.engine.BitratePreset
import com.rifefsr.videoenhancer.engine.EnhancementOptions
import com.rifefsr.videoenhancer.engine.EnhancementResult
import com.rifefsr.videoenhancer.engine.FsrScaleOption
import com.rifefsr.videoenhancer.engine.VideoMetadata
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private val HdrBadgeBg = Color(0xFFF59E0B).copy(alpha = 0.20f)
private val HdrBadgeFg = Color(0xFFD97706)
private val TenBitSdrBadgeBg = Color(0xFF0D9488).copy(alpha = 0.18f)
private val TenBitSdrBadgeFg = Color(0xFF0F766E)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EnhancerScreen(
    state: EnhancerUiState,
    onPickFromGallery: () -> Unit,
    onPickFromFiles: () -> Unit,
    onToggleHdr10Bit: (Boolean) -> Unit,
    onToggleRife: (Boolean) -> Unit,
    onSelectRifeMultiplier: (Int) -> Unit,
    onToggleFsr: (Boolean) -> Unit,
    onSelectFsrScale: (FsrScaleOption) -> Unit,
    onSelectBitratePreset: (BitratePreset) -> Unit,
    onChangeCustomBitrateMbps: (Float) -> Unit,
    onStartEnhancement: () -> Unit,
    onCancelEnhancement: () -> Unit,
    onSaveToGallery: () -> Unit,
    onShareResult: () -> Unit
) {
    Scaffold(
        topBar = {
            Column(modifier = Modifier.fillMaxWidth()) {
                TopAppBar(
                    title = {
                        Text(
                            text = "RIFE + FSR 1.0 影音增強",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surface
                    )
                )
                VideoFormatStatusBar(
                    metadata = state.sourceMetadata,
                    isLoading = state.isLoadingSource
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            }
        },
        containerColor = MaterialTheme.colorScheme.surfaceContainerLowest
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            SourceSelectionCard(
                state = state,
                onPickFromGallery = onPickFromGallery,
                onPickFromFiles = onPickFromFiles
            )

            HdrPipelineCard(
                state = state,
                onToggleHdr10Bit = onToggleHdr10Bit
            )

            RifeControlCard(
                state = state,
                onToggleRife = onToggleRife,
                onSelectMultiplier = onSelectRifeMultiplier
            )

            FsrControlCard(
                state = state,
                onToggleFsr = onToggleFsr,
                onSelectScale = onSelectFsrScale
            )

            BitrateControlCard(
                state = state,
                onSelectPreset = onSelectBitratePreset,
                onCustomBitrateChange = onChangeCustomBitrateMbps
            )

            PipelineOverviewBanner(state = state)

            ActionAndProgressSection(
                state = state,
                onStart = onStartEnhancement,
                onCancel = onCancelEnhancement
            )

            state.result?.let { res ->
                ResultPreviewCard(
                    result = res,
                    onSaveToGallery = onSaveToGallery,
                    onShare = onShareResult
                )
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
private fun VideoFormatStatusBar(
    metadata: VideoMetadata?,
    isLoading: Boolean
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth()
    ) {
        when {
            isLoading -> {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                    Text(
                        text = "正在解析匯入影片格式參數...",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            metadata == null -> {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Info,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(15.dp)
                    )
                    Text(
                        text = "尚未匯入影片 · 支援 8-bit SDR / 10-bit HDR (HLG・HDR10・Dolby Vision)",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            else -> {
                val color = metadata.colorInfo
                val badgeBg = when {
                    color.isHdr -> HdrBadgeBg
                    color.is10BitOrHigher -> TenBitSdrBadgeBg
                    else -> MaterialTheme.colorScheme.secondaryContainer
                }
                val badgeFg = when {
                    color.isHdr -> HdrBadgeFg
                    color.is10BitOrHigher -> TenBitSdrBadgeFg
                    else -> MaterialTheme.colorScheme.onSecondaryContainer
                }

                val colorDetail = buildString {
                    append(color.colorSpaceSummary)
                    color.colorRangeLabel?.let { append(" · $it") }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 14.dp, vertical = 7.dp)
                ) {
                    StatusParamPill(
                        text = color.dynamicRangeBadge,
                        containerColor = badgeBg,
                        contentColor = badgeFg,
                        bold = true
                    )
                    StatusParamPill(text = "${metadata.displayWidth}×${metadata.displayHeight}")
                    StatusParamPill(text = metadata.formattedFps)
                    StatusParamPill(text = metadata.videoCodecLabel)
                    StatusParamPill(text = colorDetail)
                    metadata.formattedBitrate?.let { br ->
                        StatusParamPill(text = br)
                    }
                    StatusParamPill(text = metadata.formattedAudioSummary)
                    StatusParamPill(text = metadata.formattedDuration)
                    metadata.formattedFileSize?.let { sz ->
                        StatusParamPill(text = sz)
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusParamPill(
    text: String,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerHighest,
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
    bold: Boolean = false
) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = containerColor
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = if (bold) FontWeight.Bold else FontWeight.Medium,
            color = contentColor,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
        )
    }
}

@Composable
private fun SourceSelectionCard(
    state: EnhancerUiState,
    onPickFromGallery: () -> Unit,
    onPickFromFiles: () -> Unit
) {
    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Icon(
                    imageVector = Icons.Rounded.Movie,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text("來源影片", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Spacer(modifier = Modifier.weight(1f))
                if (state.isLoadingSource) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                }
            }

            val meta = state.sourceMetadata
            if (meta != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    val thumb = meta.thumbnail
                    if (thumb != null) {
                        Image(
                            bitmap = thumb.asImageBitmap(),
                            contentDescription = "影片縮圖",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .size(84.dp)
                                .clip(RoundedCornerShape(10.dp))
                        )
                    } else {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(84.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                        ) {
                            Icon(Icons.Rounded.VideoLibrary, contentDescription = null)
                        }
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(3.dp), modifier = Modifier.weight(1f)) {
                        Text(
                            text = meta.displayName,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = "${meta.displayWidth} × ${meta.displayHeight}",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold
                            )
                            val color = meta.colorInfo
                            StatusParamPill(
                                text = color.dynamicRangeBadge,
                                containerColor = when {
                                    color.isHdr -> HdrBadgeBg
                                    color.is10BitOrHigher -> TenBitSdrBadgeBg
                                    else -> MaterialTheme.colorScheme.surfaceContainerHighest
                                },
                                contentColor = when {
                                    color.isHdr -> HdrBadgeFg
                                    color.is10BitOrHigher -> TenBitSdrBadgeFg
                                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                bold = color.is10BitOrHigher
                            )
                        }
                        Text(
                            text = String.format(
                                Locale.US,
                                "%s · %.2f FPS · %s",
                                meta.videoCodecLabel,
                                meta.nominalFps,
                                meta.colorInfo.colorSpaceSummary
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = String.format(
                                Locale.US,
                                "長度：%s（約 %d 幀） · %s",
                                meta.formattedDuration,
                                meta.estimatedFrameCount,
                                if (meta.hasAudio) "保留原音軌 (${meta.formattedAudioSummary})" else "無音軌"
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            } else {
                Text(
                    text = "請從相簿或檔案選擇要進行補幀或超分的影片",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                FilledTonalButton(
                    onClick = onPickFromGallery,
                    enabled = !state.isProcessing,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Rounded.PhotoLibrary, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("從相簿選擇")
                }

                OutlinedButton(
                    onClick = onPickFromFiles,
                    enabled = !state.isProcessing,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("從檔案匯入")
                }
            }
        }
    }
}

@Composable
private fun HdrPipelineCard(
    state: EnhancerUiState,
    onToggleHdr10Bit: (Boolean) -> Unit
) {
    val meta = state.sourceMetadata
    val caps = state.deviceHdrCapabilities
    val hdrEnabled = state.options.enableHdr10BitPipeline

    val statusText: String
    val statusBg: Color
    val statusFg: Color

    when {
        meta != null && meta.colorInfo.isHdr && hdrEnabled -> {
            if (caps != null && !caps.supports10BitHevcEncode) {
                statusText = "裝置不支援 10-bit HEVC 硬體編碼，輸出時將自動色調映射為 8-bit SDR"
                statusBg = Color(0xFFE67E22).copy(alpha = 0.16f)
                statusFg = Color(0xFFD35400)
            } else {
                statusText = "啟用中：10-bit/FP16 GPU 管線 + HEVC Main10，完整保留 ${meta.colorInfo.hdrFormat.displayLabel} · ${meta.colorInfo.colorStandardLabel}"
                statusBg = HdrBadgeBg
                statusFg = HdrBadgeFg
            }
        }
        meta != null && meta.colorInfo.isHdr && !hdrEnabled -> {
            statusText = "已關閉 HDR 保留：將自動色調映射為 8-bit SDR（BT.709）輸出"
            statusBg = MaterialTheme.colorScheme.surfaceContainerHigh
            statusFg = MaterialTheme.colorScheme.onSurfaceVariant
        }
        meta != null && meta.colorInfo.is10BitOrHigher && hdrEnabled -> {
            statusText = "啟用中：保留 10-bit 色彩深度（${meta.colorInfo.colorStandardLabel} · HEVC Main10）"
            statusBg = TenBitSdrBadgeBg
            statusFg = TenBitSdrBadgeFg
        }
        meta != null -> {
            statusText = "待命中：來源為 8-bit SDR，將以 8-bit SDR（${meta.colorInfo.colorStandardLabel}）處理"
            statusBg = MaterialTheme.colorScheme.surfaceContainerHigh
            statusFg = MaterialTheme.colorScheme.onSurfaceVariant
        }
        caps != null && caps.supports10BitHevcEncode -> {
            statusText = "裝置已就緒：支援 HEVC Main10 10-bit HDR 硬體管線（匯入 HDR 影片自動啟用）"
            statusBg = HdrBadgeBg
            statusFg = HdrBadgeFg
        }
        caps != null -> {
            statusText = "此裝置未偵測到 10-bit HEVC 編碼器，匯入 HDR 影片時將自動轉為 8-bit SDR"
            statusBg = Color(0xFFE67E22).copy(alpha = 0.16f)
            statusFg = Color(0xFFD35400)
        }
        else -> {
            statusText = "正在偵測裝置 10-bit HDR 編碼能力..."
            statusBg = MaterialTheme.colorScheme.surfaceContainerHigh
            statusFg = MaterialTheme.colorScheme.onSurfaceVariant
        }
    }

    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Rounded.HdrOn,
                            contentDescription = null,
                            tint = if (meta?.colorInfo?.isHdr == true && hdrEnabled) HdrBadgeFg else MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(22.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "10-bit HDR 色彩管線",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Text(
                        text = "保留 BT.2020 廣色域與 HLG / HDR10（關閉則轉 8-bit SDR）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = hdrEnabled,
                    onCheckedChange = onToggleHdr10Bit,
                    enabled = !state.isProcessing
                )
            }

            Surface(
                shape = RoundedCornerShape(10.dp),
                color = statusBg,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Medium,
                    color = statusFg,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)
                )
            }
        }
    }
}

@Composable
private fun RifeControlCard(
    state: EnhancerUiState,
    onToggleRife: (Boolean) -> Unit,
    onSelectMultiplier: (Int) -> Unit
) {
    val validMults = state.availableRifeMultipliers
    val sourceExceedsCap = (state.sourceMetadata != null && validMults.isEmpty())

    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Rounded.AutoAwesome,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("RIFE AI 補幀", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    }
                    Text(
                        text = "RIFE v4.7 光流模型（最高支援 120 FPS）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = state.options.enableRife,
                    onCheckedChange = onToggleRife,
                    enabled = !state.isProcessing && !sourceExceedsCap
                )
            }

            if (sourceExceedsCap && state.sourceMetadata != null) {
                Text(
                    text = String.format(
                        Locale.US,
                        "原影片已達 %.1f FPS，2x 補幀將超過 120 FPS 上限。",
                        state.sourceMetadata.nominalFps
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFFE67E22)
                )
            } else if (state.options.enableRife) {
                HorizontalDivider()
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Text("補幀倍率", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium)
                        Spacer(modifier = Modifier.weight(1f))
                        state.sourceMetadata?.let { meta ->
                            val outFps = state.options.outputFps(meta.nominalFps)
                            Surface(
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.primaryContainer
                            ) {
                                Text(
                                    text = String.format(Locale.US, "輸出：%.0f FPS", outFps),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                                )
                            }
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        val effectiveMult = state.options.effectiveRifeMultiplier(state.sourceMetadata?.nominalFps)
                        validMults.forEach { mult ->
                            val selected = (effectiveMult == mult)
                            Button(
                                onClick = { onSelectMultiplier(mult) },
                                enabled = !state.isProcessing,
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(vertical = 8.dp, horizontal = 4.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh,
                                    contentColor = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface
                                ),
                                modifier = Modifier.weight(1f)
                            ) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text("${mult}x", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelLarge)
                                    state.sourceMetadata?.let { meta ->
                                        val fps = min(EnhancementOptions.MAX_SUPPORTED_FPS, meta.nominalFps * mult)
                                        Text(
                                            text = String.format(Locale.US, "%.0f FPS", fps),
                                            style = MaterialTheme.typography.labelSmall
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FsrControlCard(
    state: EnhancerUiState,
    onToggleFsr: (Boolean) -> Unit,
    onSelectScale: (FsrScaleOption) -> Unit
) {
    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Rounded.HighQuality,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("AMD FSR 1.0 超分", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    }
                    Text(
                        text = "OpenGL ES GPU 加速（EASU 邊緣放大 + RCAS 去噪銳化）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = state.options.enableFsr,
                    onCheckedChange = onToggleFsr,
                    enabled = !state.isProcessing
                )
            }

            if (state.options.enableFsr) {
                HorizontalDivider()
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Text("超分倍率", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium)
                        Spacer(modifier = Modifier.weight(1f))
                        state.sourceMetadata?.let { meta ->
                            val (outW, outH) = state.options.outputDisplayDimensions(meta.displayWidth, meta.displayHeight)
                            Surface(
                                shape = CircleShape,
                                color = Color(0xFF1B5E20).copy(alpha = 0.16f)
                            ) {
                                Text(
                                    text = "輸出：$outW × $outH",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Color(0xFF2E7D32),
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                                )
                            }
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                        FsrScaleOption.entries.forEach { scaleOpt ->
                            val selected = (state.options.fsrScale == scaleOpt)
                            Button(
                                onClick = { onSelectScale(scaleOpt) },
                                enabled = !state.isProcessing,
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(vertical = 8.dp, horizontal = 6.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh,
                                    contentColor = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface
                                ),
                                modifier = Modifier.weight(1f)
                            ) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text(scaleOpt.title, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelLarge)
                                    state.sourceMetadata?.let { meta ->
                                        val w = max(2, (meta.displayWidth * scaleOpt.factor).roundToInt() and 1.inv())
                                        val h = max(2, (meta.displayHeight * scaleOpt.factor).roundToInt() and 1.inv())
                                        Text("${w}×${h}", style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun formatEditableMbps(mbps: Float): String {
    return if (abs(mbps - mbps.roundToInt()) < 0.05f) {
        mbps.roundToInt().toString()
    } else {
        String.format(Locale.US, "%.1f", mbps)
    }
}

private fun formatCompactMbps(mbps: Float): String {
    return if (abs(mbps - mbps.roundToInt()) < 0.05f) {
        "${mbps.roundToInt()}M"
    } else {
        String.format(Locale.US, "%.1fM", mbps)
    }
}

@Composable
private fun BitrateControlCard(
    state: EnhancerUiState,
    onSelectPreset: (BitratePreset) -> Unit,
    onCustomBitrateChange: (Float) -> Unit
) {
    val meta = state.sourceMetadata
    val rec = state.options.recommendedBitrates(meta)
    val activeMbps = state.options.resolvedBitrateMbps(meta)
    val estimatedBytes = state.options.estimatedOutputFileSizeBytes(meta)
    val isCustom = (state.options.bitratePreset == BitratePreset.CUSTOM)

    val focusManager = LocalFocusManager.current
    var textInput by remember { mutableStateOf(formatEditableMbps(state.options.customBitrateMbps)) }
    var isFieldFocused by remember { mutableStateOf(false) }

    LaunchedEffect(state.options.customBitrateMbps, isFieldFocused) {
        if (!isFieldFocused) {
            textInput = formatEditableMbps(state.options.customBitrateMbps)
        }
    }

    val parsedTyped = textInput.toFloatOrNull()
    val isOutOfRangeError = isFieldFocused && textInput.isNotEmpty() && (
        parsedTyped == null ||
            parsedTyped < EnhancementOptions.MIN_CUSTOM_BITRATE_MBPS ||
            parsedTyped > EnhancementOptions.MAX_CUSTOM_BITRATE_MBPS
        )

    fun commitTextInput() {
        val v = textInput.toFloatOrNull()
        if (v != null) {
            val clamped = v.coerceIn(
                EnhancementOptions.MIN_CUSTOM_BITRATE_MBPS,
                EnhancementOptions.MAX_CUSTOM_BITRATE_MBPS
            )
            onCustomBitrateChange(clamped)
            textInput = formatEditableMbps(clamped)
        } else {
            textInput = formatEditableMbps(state.options.customBitrateMbps)
        }
    }

    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Rounded.Tune,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "成品碼率設定",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Text(
                        text = "依輸出解析度、幀率與色彩深度自動推薦碼率",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primaryContainer
                ) {
                    Text(
                        text = EnhancementOptions.formatMbpsLabel(activeMbps),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            }

            // Preset selector: 低 / 中 / 高 / 自訂
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                BitratePreset.entries.forEach { preset ->
                    val selected = (state.options.bitratePreset == preset)
                    val subLabel = when (preset) {
                        BitratePreset.LOW -> formatCompactMbps(rec.lowMbps)
                        BitratePreset.MEDIUM -> formatCompactMbps(rec.mediumMbps)
                        BitratePreset.HIGH -> formatCompactMbps(rec.highMbps)
                        BitratePreset.CUSTOM -> formatCompactMbps(state.options.customBitrateMbps)
                    }
                    Button(
                        onClick = {
                            focusManager.clearFocus()
                            onSelectPreset(preset)
                        },
                        enabled = !state.isProcessing,
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(vertical = 8.dp, horizontal = 4.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh,
                            contentColor = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface
                        ),
                        modifier = Modifier.weight(1f)
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(preset.title, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelLarge)
                            Text(subLabel, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }

            if (isCustom) {
                HorizontalDivider()
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "自訂碼率（拉桿或鍵盤輸入）",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = "可輸入 ${EnhancementOptions.MIN_CUSTOM_BITRATE_MBPS.roundToInt()} ~ ${EnhancementOptions.MAX_CUSTOM_BITRATE_MBPS.roundToInt()} Mbps",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (isOutOfRangeError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        OutlinedTextField(
                            value = textInput,
                            onValueChange = { raw ->
                                // Allow digits and at most one decimal point with 1 fractional digit
                                val filtered = buildString {
                                    var seenDot = false
                                    var decimals = 0
                                    for (ch in raw) {
                                        if (ch.isDigit()) {
                                            if (seenDot) {
                                                if (decimals < 1) {
                                                    append(ch)
                                                    decimals++
                                                }
                                            } else if (length < 3) {
                                                append(ch)
                                            }
                                        } else if (ch == '.' && !seenDot && isNotEmpty()) {
                                            append(ch)
                                            seenDot = true
                                        }
                                    }
                                }
                                textInput = filtered
                                val parsed = filtered.toFloatOrNull()
                                if (parsed != null &&
                                    parsed >= EnhancementOptions.MIN_CUSTOM_BITRATE_MBPS &&
                                    parsed <= EnhancementOptions.MAX_CUSTOM_BITRATE_MBPS
                                ) {
                                    onCustomBitrateChange(parsed)
                                }
                            },
                            enabled = !state.isProcessing,
                            singleLine = true,
                            isError = isOutOfRangeError,
                            suffix = {
                                Text(
                                    text = "Mbps",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            },
                            textStyle = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Decimal,
                                imeAction = ImeAction.Done
                            ),
                            keyboardActions = KeyboardActions(
                                onDone = {
                                    commitTextInput()
                                    focusManager.clearFocus()
                                }
                            ),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier
                                .width(136.dp)
                                .onFocusChanged { focusState ->
                                    val wasFocused = isFieldFocused
                                    isFieldFocused = focusState.isFocused
                                    if (wasFocused && !focusState.isFocused) {
                                        commitTextInput()
                                    }
                                }
                        )
                    }

                    Slider(
                        value = state.options.customBitrateMbps.coerceIn(
                            EnhancementOptions.MIN_CUSTOM_BITRATE_MBPS,
                            EnhancementOptions.MAX_CUSTOM_BITRATE_MBPS
                        ),
                        onValueChange = { rawVal ->
                            if (isFieldFocused) {
                                focusManager.clearFocus()
                            }
                            val snapped = if (rawVal < 20f) {
                                (rawVal * 2f).roundToInt() / 2f
                            } else {
                                rawVal.roundToInt().toFloat()
                            }
                            onCustomBitrateChange(snapped)
                        },
                        valueRange = EnhancementOptions.MIN_CUSTOM_BITRATE_MBPS..EnhancementOptions.MAX_CUSTOM_BITRATE_MBPS,
                        enabled = !state.isProcessing,
                        modifier = Modifier.fillMaxWidth()
                    )

                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "${EnhancementOptions.MIN_CUSTOM_BITRATE_MBPS.roundToInt()} Mbps",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.weight(1f))
                        Text(
                            text = "推薦：${EnhancementOptions.formatMbpsLabel(rec.lowMbps)} ~ ${EnhancementOptions.formatMbpsLabel(rec.highMbps)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.weight(1f))
                        Text(
                            text = "${EnhancementOptions.MAX_CUSTOM_BITRATE_MBPS.roundToInt()} Mbps",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // Live estimated output file size strip
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Storage,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "預估成品檔案大小",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Medium
                        )
                        if (meta != null) {
                            val subInfo = buildString {
                                append("時長 ${meta.formattedDuration}")
                                meta.formattedFileSize?.let { append(" · 原檔 $it") }
                                if (meta.hasAudio) append(" · 含原音軌")
                            }
                            Text(
                                text = subInfo,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        } else {
                            Text(
                                text = "匯入影片後將依片長與目標碼率即時估算",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    Text(
                        text = estimatedBytes?.let { "約 ${VideoMetadata.formatFileSizeValue(it)}" } ?: "--",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = if (estimatedBytes != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun PipelineOverviewBanner(state: EnhancerUiState) {
    val enabled = state.options.isAnyEnabled
    Card(
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.padding(14.dp)
        ) {
            Icon(
                imageVector = if (enabled) Icons.Rounded.Bolt else Icons.Rounded.WarningAmber,
                contentDescription = null,
                tint = if (enabled) MaterialTheme.colorScheme.primary else Color(0xFFE67E22)
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "目前執行流程",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = state.options.pipelineSummary(state.sourceMetadata),
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
}

@Composable
private fun ActionAndProgressSection(
    state: EnhancerUiState,
    onStart: () -> Unit,
    onCancel: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
        state.errorMessage?.let { err ->
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.errorContainer,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.Top,
                    modifier = Modifier.padding(12.dp)
                ) {
                    Icon(Icons.Rounded.ErrorOutline, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                    Text(err, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onErrorContainer)
                }
            }
        }

        state.statusBanner?.let { banner ->
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = Color(0xFF1B5E20).copy(alpha = 0.14f),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(12.dp)
                ) {
                    Icon(Icons.Rounded.CheckCircle, contentDescription = null, tint = Color(0xFF2E7D32))
                    Text(banner, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                }
            }
        }

        if (state.isProcessing && state.progress != null) {
            val prog = state.progress
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("處理進度", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Spacer(modifier = Modifier.weight(1f))
                        Text(
                            text = String.format(Locale.US, "%.1f%%", prog.fractionCompleted * 100f),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                    }

                    LinearProgressIndicator(
                        progress = { prog.fractionCompleted.coerceIn(0f, 1f) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(8.dp)
                            .clip(CircleShape)
                    )

                    Row(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = "已輸出 ${prog.processedOutputFrames} / 約 ${prog.estimatedTotalOutputFrames} 幀",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.weight(1f))
                        if (prog.currentProcessingFps > 0.0) {
                            Text(
                                text = String.format(Locale.US, "%.1f FPS", prog.currentProcessingFps),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    Text(
                        text = "請保持 App 於畫面前景以維持 GPU 加速處理",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    OutlinedButton(
                        onClick = onCancel,
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Rounded.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("取消處理", fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        } else {
            Button(
                onClick = onStart,
                enabled = state.canStartProcessing,
                shape = RoundedCornerShape(14.dp),
                contentPadding = PaddingValues(vertical = 14.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Rounded.AutoAwesome, contentDescription = null)
                Spacer(modifier = Modifier.width(8.dp))
                Text("開始處理影片", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun ResultPreviewCard(
    result: EnhancementResult,
    onSaveToGallery: () -> Unit,
    onShare: () -> Unit
) {
    val sizeMb = result.fileSizeBytes.toDouble() / (1024.0 * 1024.0)

    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Rounded.CheckCircle, contentDescription = null, tint = Color(0xFF2E7D32))
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "輸出成果預覽",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFF2E7D32)
                )
                Spacer(modifier = Modifier.weight(1f))
                Text(
                    text = String.format(Locale.US, "%.1f MB", sizeMb),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            AndroidView(
                factory = { ctx ->
                    val targetUri = Uri.fromFile(result.outputFile)
                    VideoView(ctx).apply {
                        tag = targetUri.toString()
                        val controller = MediaController(ctx)
                        controller.setAnchorView(this)
                        setMediaController(controller)
                        setVideoURI(targetUri)
                        setOnPreparedListener { mp ->
                            mp.isLooping = true
                            start()
                        }
                    }
                },
                update = { view ->
                    val targetUri = Uri.fromFile(result.outputFile)
                    if (view.tag != targetUri.toString()) {
                        view.tag = targetUri.toString()
                        view.setVideoURI(targetUri)
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(230.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.Black)
            )

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
            ) {
                StatusParamPill(
                    text = result.outputColorSummary,
                    containerColor = when {
                        result.isHdrOutput -> HdrBadgeBg
                        result.is10BitOutput -> TenBitSdrBadgeBg
                        else -> MaterialTheme.colorScheme.surfaceContainerHighest
                    },
                    contentColor = when {
                        result.isHdrOutput -> HdrBadgeFg
                        result.is10BitOutput -> TenBitSdrBadgeFg
                        else -> MaterialTheme.colorScheme.onSurface
                    },
                    bold = result.is10BitOutput
                )
                StatusParamPill(text = result.outputCodecLabel)
                StatusParamPill(text = "${result.outputDisplayWidth}×${result.outputDisplayHeight}")
                StatusParamPill(text = String.format(Locale.US, "%.0f fps", result.outputFps))
                if (result.targetBitrateBps > 0) {
                    StatusParamPill(text = VideoMetadata.formatBitrateValue(result.targetBitrateBps.toLong()))
                }
            }

            result.pipelineNotice?.let { notice ->
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = Color(0xFFE67E22).copy(alpha = 0.14f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.Top,
                        modifier = Modifier.padding(10.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.WarningAmber,
                            contentDescription = null,
                            tint = Color(0xFFD35400),
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = notice,
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFFD35400)
                        )
                    }
                }
            }

            Row(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = String.format(Locale.US, "共輸出 %d 幀", result.totalFramesWritten),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.weight(1f))
                Text(
                    text = String.format(Locale.US, "總耗時：%.1f 秒", result.elapsedSeconds),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                Button(
                    onClick = onSaveToGallery,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Rounded.SaveAlt, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("儲存至相簿", fontWeight = FontWeight.SemiBold)
                }

                FilledTonalButton(
                    onClick = onShare,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Rounded.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("分享 / 存檔", fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}
