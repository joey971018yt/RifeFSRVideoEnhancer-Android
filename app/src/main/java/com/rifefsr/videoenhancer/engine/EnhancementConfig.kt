package com.rifefsr.videoenhancer.engine

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class FsrScaleOption(val factor: Double, val title: String) {
    X1_5(1.5, "1.5x"),
    X2_0(2.0, "2.0x")
}

data class VideoMetadata(
    val uri: Uri,
    val displayName: String,
    val rawWidth: Int,
    val rawHeight: Int,
    val rotationDegrees: Int,
    val displayWidth: Int,
    val displayHeight: Int,
    val nominalFps: Double,
    val durationSeconds: Double,
    val estimatedFrameCount: Int,
    val hasAudio: Boolean,
    val thumbnail: Bitmap?
) {
    companion object {
        fun load(context: Context, uri: Uri, displayName: String): VideoMetadata {
            val retriever = MediaMetadataRetriever()
            val extractor = MediaExtractor()
            try {
                retriever.setDataSource(context, uri)
                extractor.setDataSource(context, uri, null)

                var videoTrackFormat: MediaFormat? = null
                var hasAudio = false
                for (i in 0 until extractor.trackCount) {
                    val fmt = extractor.getTrackFormat(i)
                    val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                    if (mime.startsWith("video/") && videoTrackFormat == null) {
                        videoTrackFormat = fmt
                    } else if (mime.startsWith("audio/")) {
                        hasAudio = true
                    }
                }
                if (videoTrackFormat == null) {
                    throw EnhancementException("找不到影片視訊軌道，請選擇有效的影片檔。")
                }

                val metaWidth = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
                val metaHeight = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
                val fmtWidth = if (videoTrackFormat.containsKey(MediaFormat.KEY_WIDTH)) {
                    videoTrackFormat.getInteger(MediaFormat.KEY_WIDTH)
                } else 0
                val fmtHeight = if (videoTrackFormat.containsKey(MediaFormat.KEY_HEIGHT)) {
                    videoTrackFormat.getInteger(MediaFormat.KEY_HEIGHT)
                } else 0

                val rawW = max(2, metaWidth ?: fmtWidth)
                val rawH = max(2, metaHeight ?: fmtHeight)

                val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                    ?.toIntOrNull()
                    ?: if (videoTrackFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                        videoTrackFormat.getInteger(MediaFormat.KEY_ROTATION)
                    } else 0
                val normalizedRot = ((rotation % 360) + 360) % 360

                val isRotated = (normalizedRot == 90 || normalizedRot == 270)
                val dispW = if (isRotated) rawH else rawW
                val dispH = if (isRotated) rawW else rawH

                val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull()
                    ?: if (videoTrackFormat.containsKey(MediaFormat.KEY_DURATION)) {
                        videoTrackFormat.getLong(MediaFormat.KEY_DURATION) / 1000L
                    } else 0L
                val durationSec = max(0.01, durationMs / 1000.0)

                val frameCountMeta = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)
                    ?.toIntOrNull()

                val fmtFps: Double? = when {
                    videoTrackFormat.containsKey(MediaFormat.KEY_FRAME_RATE) -> {
                        try {
                            videoTrackFormat.getInteger(MediaFormat.KEY_FRAME_RATE).toDouble()
                        } catch (_: Exception) {
                            try {
                                videoTrackFormat.getFloat(MediaFormat.KEY_FRAME_RATE).toDouble()
                            } catch (_: Exception) {
                                null
                            }
                        }
                    }
                    else -> null
                }

                val fps = when {
                    fmtFps != null && fmtFps in 1.0..240.0 -> fmtFps
                    frameCountMeta != null && frameCountMeta > 1 && durationSec > 0.1 -> {
                        (frameCountMeta / durationSec).coerceIn(1.0, 240.0)
                    }
                    else -> 30.0
                }

                val estFrames = when {
                    frameCountMeta != null && frameCountMeta > 0 -> frameCountMeta
                    else -> max(1, (durationSec * fps).roundToInt())
                }

                val thumb = try {
                    retriever.getFrameAtTime(100_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        ?: retriever.getFrameAtTime(0L)
                } catch (_: Exception) {
                    null
                }

                return VideoMetadata(
                    uri = uri,
                    displayName = displayName,
                    rawWidth = rawW,
                    rawHeight = rawH,
                    rotationDegrees = normalizedRot,
                    displayWidth = dispW,
                    displayHeight = dispH,
                    nominalFps = fps,
                    durationSeconds = durationSec,
                    estimatedFrameCount = estFrames,
                    hasAudio = hasAudio,
                    thumbnail = thumb
                )
            } catch (e: EnhancementException) {
                throw e
            } catch (e: Exception) {
                throw EnhancementException("無法讀取影片資訊：${e.localizedMessage ?: "未知錯誤"}", e)
            } finally {
                try { retriever.release() } catch (_: Exception) {}
                try { extractor.release() } catch (_: Exception) {}
            }
        }
    }
}

data class EnhancementOptions(
    val enableRife: Boolean = true,
    val rifeMultiplier: Int = 2,
    val enableFsr: Boolean = true,
    val fsrScale: FsrScaleOption = FsrScaleOption.X2_0
) {
    val isAnyEnabled: Boolean
        get() = enableRife || enableFsr

    fun effectiveRifeMultiplier(sourceFps: Double?): Int {
        if (!enableRife) return 1
        val valid = validMultipliers(sourceFps)
        if (valid.contains(rifeMultiplier)) return rifeMultiplier
        return valid.lastOrNull() ?: 1
    }

    fun outputFps(sourceFps: Double): Double {
        val mult = effectiveRifeMultiplier(sourceFps)
        return min(MAX_SUPPORTED_FPS, sourceFps * mult.toDouble())
    }

    fun outputRawDimensions(rawWidth: Int, rawHeight: Int): Pair<Int, Int> {
        if (!enableFsr) {
            return Pair(max(2, rawWidth and 1.inv()), max(2, rawHeight and 1.inv()))
        }
        val outW = max(2, (rawWidth * fsrScale.factor).roundToInt() and 1.inv())
        val outH = max(2, (rawHeight * fsrScale.factor).roundToInt() and 1.inv())
        return Pair(outW, outH)
    }

    fun outputDisplayDimensions(displayWidth: Int, displayHeight: Int): Pair<Int, Int> {
        if (!enableFsr) {
            return Pair(max(2, displayWidth and 1.inv()), max(2, displayHeight and 1.inv()))
        }
        val outW = max(2, (displayWidth * fsrScale.factor).roundToInt() and 1.inv())
        val outH = max(2, (displayHeight * fsrScale.factor).roundToInt() and 1.inv())
        return Pair(outW, outH)
    }

    fun pipelineSummary(metadata: VideoMetadata?): String {
        return when {
            enableRife && enableFsr -> {
                val mult = effectiveRifeMultiplier(metadata?.nominalFps)
                "先 RIFE ${mult}x 補幀（原解析度） → 後 AMD FSR 1.0 ${fsrScale.title} 超分"
            }
            enableRife && !enableFsr -> {
                val mult = effectiveRifeMultiplier(metadata?.nominalFps)
                "僅執行 RIFE ${mult}x AI 補幀"
            }
            !enableRife && enableFsr -> {
                "僅執行 AMD FSR 1.0 ${fsrScale.title} 超分"
            }
            else -> {
                "請至少開啟「補幀」或「超分」其中一項"
            }
        }
    }

    companion object {
        const val MAX_SUPPORTED_FPS = 120.0
        val CANDIDATE_MULTIPLIERS = listOf(2, 3, 4, 5, 6, 8)

        fun validMultipliers(sourceFps: Double?): List<Int> {
            if (sourceFps == null || sourceFps <= 0.0) {
                return listOf(2, 3, 4)
            }
            return CANDIDATE_MULTIPLIERS.filter { mult ->
                sourceFps * mult <= (MAX_SUPPORTED_FPS + 0.5)
            }
        }
    }
}

data class ProcessingProgress(
    val fractionCompleted: Float,
    val processedOutputFrames: Int,
    val estimatedTotalOutputFrames: Int,
    val currentProcessingFps: Double,
    val stageDescription: String
)

data class EnhancementResult(
    val outputFile: File,
    val outputDisplayWidth: Int,
    val outputDisplayHeight: Int,
    val outputFps: Double,
    val totalFramesWritten: Int,
    val elapsedSeconds: Double,
    val fileSizeBytes: Long
)

class EnhancementException(message: String, cause: Throwable? = null) : Exception(message, cause)

class EnhancementCancelledException : Exception("已取消影片處理。")
