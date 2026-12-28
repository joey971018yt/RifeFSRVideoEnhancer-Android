package com.rifefsr.videoenhancer.engine

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

enum class FsrScaleOption(val factor: Double, val title: String) {
    X1_5(1.5, "1.5x"),
    X2_0(2.0, "2.0x")
}

enum class HdrFormat(val shortLabel: String, val displayLabel: String) {
    SDR("SDR", "SDR"),
    HLG("HLG", "HLG"),
    HDR10("HDR10", "HDR10 (PQ)"),
    HDR10_PLUS("HDR10+", "HDR10+ (PQ)"),
    DOLBY_VISION("DV", "Dolby Vision")
}

data class VideoColorInfo(
    val colorStandard: Int?,
    val colorTransfer: Int?,
    val colorRange: Int?,
    val bitDepth: Int,
    val hdrFormat: HdrFormat,
    val hdrStaticInfo: ByteArray? = null
) {
    val isHdr: Boolean
        get() = hdrFormat != HdrFormat.SDR

    val is10BitOrHigher: Boolean
        get() = bitDepth >= 10 || isHdr

    val effectiveBitDepth: Int
        get() = if (isHdr && bitDepth < 10) 10 else bitDepth

    val colorStandardLabel: String
        get() = when (colorStandard) {
            MediaFormat.COLOR_STANDARD_BT2020 -> "BT.2020"
            MediaFormat.COLOR_STANDARD_BT709 -> "BT.709"
            MediaFormat.COLOR_STANDARD_BT601_PAL,
            MediaFormat.COLOR_STANDARD_BT601_NTSC -> "BT.601"
            else -> if (isHdr) "BT.2020" else "BT.709"
        }

    val colorTransferLabel: String
        get() = when (colorTransfer) {
            MediaFormat.COLOR_TRANSFER_ST2084 -> "PQ"
            MediaFormat.COLOR_TRANSFER_HLG -> "HLG"
            MediaFormat.COLOR_TRANSFER_SDR_VIDEO -> "SDR"
            MediaFormat.COLOR_TRANSFER_LINEAR -> "Linear"
            else -> when (hdrFormat) {
                HdrFormat.HLG -> "HLG"
                HdrFormat.HDR10, HdrFormat.HDR10_PLUS -> "PQ"
                HdrFormat.DOLBY_VISION -> "PQ"
                HdrFormat.SDR -> "SDR"
            }
        }

    val colorRangeLabel: String?
        get() = when (colorRange) {
            MediaFormat.COLOR_RANGE_FULL -> "Full"
            MediaFormat.COLOR_RANGE_LIMITED -> "Limited"
            else -> null
        }

    val dynamicRangeBadge: String
        get() = when (hdrFormat) {
            HdrFormat.SDR -> "${effectiveBitDepth}-bit SDR"
            HdrFormat.HLG -> "${effectiveBitDepth}-bit HLG"
            HdrFormat.HDR10 -> "${effectiveBitDepth}-bit HDR10"
            HdrFormat.HDR10_PLUS -> "${effectiveBitDepth}-bit HDR10+"
            HdrFormat.DOLBY_VISION -> "${effectiveBitDepth}-bit DV"
        }

    val colorSpaceSummary: String
        get() = if (isHdr) {
            "$colorStandardLabel · $colorTransferLabel"
        } else {
            colorStandardLabel
        }

    val effectiveOutputColorStandard: Int
        get() = when {
            isHdr -> MediaFormat.COLOR_STANDARD_BT2020
            colorStandard != null && colorStandard > 0 -> colorStandard
            else -> MediaFormat.COLOR_STANDARD_BT709
        }

    val effectiveOutputColorTransfer: Int
        get() = when {
            !isHdr -> MediaFormat.COLOR_TRANSFER_SDR_VIDEO
            colorTransfer == MediaFormat.COLOR_TRANSFER_HLG || hdrFormat == HdrFormat.HLG -> MediaFormat.COLOR_TRANSFER_HLG
            else -> MediaFormat.COLOR_TRANSFER_ST2084
        }

    val effectiveOutputColorRange: Int
        get() = when (colorRange) {
            MediaFormat.COLOR_RANGE_FULL -> MediaFormat.COLOR_RANGE_FULL
            else -> MediaFormat.COLOR_RANGE_LIMITED
        }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is VideoColorInfo) return false
        return colorStandard == other.colorStandard &&
            colorTransfer == other.colorTransfer &&
            colorRange == other.colorRange &&
            bitDepth == other.bitDepth &&
            hdrFormat == other.hdrFormat &&
            hdrStaticInfo.contentEquals(other.hdrStaticInfo)
    }

    override fun hashCode(): Int {
        var result = colorStandard ?: 0
        result = 31 * result + (colorTransfer ?: 0)
        result = 31 * result + (colorRange ?: 0)
        result = 31 * result + bitDepth
        result = 31 * result + hdrFormat.hashCode()
        result = 31 * result + (hdrStaticInfo?.contentHashCode() ?: 0)
        return result
    }

    companion object {
        // Explicit profile constants so detection works identically across API 26-35
        private const val HEVC_PROFILE_MAIN10 = MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
        private const val HEVC_PROFILE_MAIN10_HDR10 = MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10
        private const val HEVC_PROFILE_MAIN10_HDR10_PLUS = 0x2000 // HEVCProfileMain10HDR10Plus (API 29)

        private const val AVC_PROFILE_HIGH10 = MediaCodecInfo.CodecProfileLevel.AVCProfileHigh10

        private const val VP9_PROFILE_2 = MediaCodecInfo.CodecProfileLevel.VP9Profile2
        private const val VP9_PROFILE_2_HDR = MediaCodecInfo.CodecProfileLevel.VP9Profile2HDR
        private const val VP9_PROFILE_2_HDR10_PLUS = 0x4000 // VP9Profile2HDR10Plus (API 29)
        private const val VP9_PROFILE_3 = MediaCodecInfo.CodecProfileLevel.VP9Profile3
        private const val VP9_PROFILE_3_HDR = MediaCodecInfo.CodecProfileLevel.VP9Profile3HDR
        private const val VP9_PROFILE_3_HDR10_PLUS = 0x8000 // VP9Profile3HDR10Plus (API 29)

        private const val AV1_PROFILE_MAIN10 = 0x2 // AV1ProfileMain10 (API 29)
        private const val AV1_PROFILE_MAIN10_HDR10 = 0x1000 // AV1ProfileMain10HDR10 (API 29)
        private const val AV1_PROFILE_MAIN10_HDR10_PLUS = 0x2000 // AV1ProfileMain10HDR10Plus (API 29)

        fun detect(
            videoMime: String,
            profile: Int?,
            colorStandard: Int?,
            colorTransfer: Int?,
            colorRange: Int?,
            bitsPerSample: Int?,
            hdrStaticInfo: ByteArray?,
            hasHdr10PlusInfo: Boolean
        ): VideoColorInfo {
            val mimeLower = videoMime.lowercase(Locale.US)
            val isDolbyVision = mimeLower == MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION

            val isHdr10PlusProfile = when (mimeLower) {
                MediaFormat.MIMETYPE_VIDEO_HEVC -> profile == HEVC_PROFILE_MAIN10_HDR10_PLUS
                "video/x-vnd.on2.vp9" -> profile == VP9_PROFILE_2_HDR10_PLUS || profile == VP9_PROFILE_3_HDR10_PLUS
                "video/av01" -> profile == AV1_PROFILE_MAIN10_HDR10_PLUS
                else -> false
            }

            val isHdr10Profile = when (mimeLower) {
                MediaFormat.MIMETYPE_VIDEO_HEVC -> profile == HEVC_PROFILE_MAIN10_HDR10
                "video/x-vnd.on2.vp9" -> profile == VP9_PROFILE_2_HDR || profile == VP9_PROFILE_3_HDR
                "video/av01" -> profile == AV1_PROFILE_MAIN10_HDR10
                else -> false
            }

            val profileBitDepth = when (mimeLower) {
                MediaFormat.MIMETYPE_VIDEO_HEVC -> when (profile) {
                    HEVC_PROFILE_MAIN10,
                    HEVC_PROFILE_MAIN10_HDR10,
                    HEVC_PROFILE_MAIN10_HDR10_PLUS -> 10
                    else -> null
                }
                MediaFormat.MIMETYPE_VIDEO_AVC -> if (profile == AVC_PROFILE_HIGH10) 10 else null
                "video/x-vnd.on2.vp9" -> when (profile) {
                    VP9_PROFILE_2, VP9_PROFILE_2_HDR, VP9_PROFILE_2_HDR10_PLUS -> 10
                    VP9_PROFILE_3, VP9_PROFILE_3_HDR, VP9_PROFILE_3_HDR10_PLUS -> 12
                    else -> null
                }
                "video/av01" -> when (profile) {
                    AV1_PROFILE_MAIN10, AV1_PROFILE_MAIN10_HDR10, AV1_PROFILE_MAIN10_HDR10_PLUS -> 10
                    else -> null
                }
                MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION -> 10
                else -> null
            }

            val hdrFormat = when {
                isDolbyVision -> HdrFormat.DOLBY_VISION
                hasHdr10PlusInfo || isHdr10PlusProfile -> HdrFormat.HDR10_PLUS
                colorTransfer == MediaFormat.COLOR_TRANSFER_HLG -> HdrFormat.HLG
                colorTransfer == MediaFormat.COLOR_TRANSFER_ST2084 || isHdr10Profile || hdrStaticInfo != null -> HdrFormat.HDR10
                else -> HdrFormat.SDR
            }

            val bitDepth = when {
                bitsPerSample != null && bitsPerSample in 8..16 -> bitsPerSample
                profileBitDepth != null -> profileBitDepth
                hdrFormat != HdrFormat.SDR -> 10
                else -> 8
            }

            return VideoColorInfo(
                colorStandard = colorStandard,
                colorTransfer = colorTransfer,
                colorRange = colorRange,
                bitDepth = bitDepth,
                hdrFormat = hdrFormat,
                hdrStaticInfo = hdrStaticInfo
            )
        }
    }
}

data class HdrDeviceCapabilities(
    val supports10BitHevcEncode: Boolean,
    val supportsHdr10Encode: Boolean,
    val supportsHdr10PlusEncode: Boolean,
    val preferred10BitEncoderName: String?
) {
    companion object {
        private const val HEVC_PROFILE_MAIN10_HDR10_PLUS = 0x2000

        fun probe(): HdrDeviceCapabilities {
            return try {
                val codecList = MediaCodecList(MediaCodecList.REGULAR_CODECS)
                var hasMain10 = false
                var hasHdr10 = false
                var hasHdr10Plus = false
                var bestName: String? = null
                var bestIsHardware = false

                for (info in codecList.codecInfos) {
                    if (!info.isEncoder) continue
                    if (!info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true) }) {
                        continue
                    }
                    val caps = try {
                        info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC)
                    } catch (_: Exception) {
                        null
                    } ?: continue

                    val profiles = caps.profileLevels?.map { it.profile }?.toSet() ?: emptySet()
                    val supportsMain10 = profiles.contains(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10)
                    val supportsHdr10 = profiles.contains(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10)
                    val supportsHdr10Plus = profiles.contains(HEVC_PROFILE_MAIN10_HDR10_PLUS)

                    if (supportsMain10 || supportsHdr10 || supportsHdr10Plus) {
                        hasMain10 = true
                        if (supportsHdr10) hasHdr10 = true
                        if (supportsHdr10Plus) hasHdr10Plus = true

                        val isHw = isHardwareCodec(info)
                        if (bestName == null || (isHw && !bestIsHardware)) {
                            bestName = info.name
                            bestIsHardware = isHw
                        }
                    }
                }

                HdrDeviceCapabilities(
                    supports10BitHevcEncode = hasMain10,
                    supportsHdr10Encode = hasHdr10,
                    supportsHdr10PlusEncode = hasHdr10Plus,
                    preferred10BitEncoderName = bestName
                )
            } catch (_: Exception) {
                HdrDeviceCapabilities(
                    supports10BitHevcEncode = false,
                    supportsHdr10Encode = false,
                    supportsHdr10PlusEncode = false,
                    preferred10BitEncoderName = null
                )
            }
        }

        fun isHardwareCodec(info: MediaCodecInfo): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                return !info.isSoftwareOnly
            }
            val name = info.name.lowercase(Locale.US)
            return !name.startsWith("omx.google.") && !name.startsWith("c2.android.")
        }
    }
}

enum class BitratePreset(val title: String) {
    LOW("低"),
    MEDIUM("中"),
    HIGH("高"),
    CUSTOM("自訂")
}

data class RecommendedBitrates(
    val lowMbps: Float,
    val mediumMbps: Float,
    val highMbps: Float
)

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
    val thumbnail: Bitmap?,
    val videoMime: String = MediaFormat.MIMETYPE_VIDEO_AVC,
    val videoCodecLabel: String = "H.264",
    val videoProfile: Int? = null,
    val colorInfo: VideoColorInfo = VideoColorInfo(
        colorStandard = MediaFormat.COLOR_STANDARD_BT709,
        colorTransfer = MediaFormat.COLOR_TRANSFER_SDR_VIDEO,
        colorRange = MediaFormat.COLOR_RANGE_LIMITED,
        bitDepth = 8,
        hdrFormat = HdrFormat.SDR
    ),
    val bitrateBps: Long? = null,
    val fileSizeBytes: Long? = null,
    val audioMime: String? = null,
    val audioCodecLabel: String? = null,
    val audioSampleRateHz: Int? = null,
    val audioChannelCount: Int? = null,
    val audioBitrateBps: Long? = null
) {
    val formattedFps: String
        get() = formatFpsValue(nominalFps)

    val formattedBitrate: String?
        get() = bitrateBps?.takeIf { it > 0L }?.let { formatBitrateValue(it) }

    val formattedFileSize: String?
        get() = fileSizeBytes?.takeIf { it > 0L }?.let { formatFileSizeValue(it) }

    val formattedDuration: String
        get() = formatDurationValue(durationSeconds)

    val formattedAudioSummary: String
        get() {
            if (!hasAudio) return "無音軌"
            val parts = mutableListOf<String>()
            parts.add(audioCodecLabel ?: "音訊")
            audioSampleRateHz?.takeIf { it > 0 }?.let { sr ->
                val khz = sr / 1000.0
                parts.add(
                    if (abs(khz - khz.roundToInt()) < 0.05) "${khz.roundToInt()}kHz"
                    else String.format(Locale.US, "%.1fkHz", khz)
                )
            }
            audioChannelCount?.takeIf { it > 0 }?.let { ch ->
                parts.add(
                    when (ch) {
                        1 -> "單聲道"
                        2 -> "2.0"
                        6 -> "5.1"
                        8 -> "7.1"
                        else -> "${ch}ch"
                    }
                )
            }
            return parts.joinToString(" ")
        }

    companion object {
        fun videoCodecDisplayName(mime: String?): String = when (mime?.lowercase(Locale.US)) {
            MediaFormat.MIMETYPE_VIDEO_HEVC -> "HEVC"
            MediaFormat.MIMETYPE_VIDEO_AVC -> "H.264"
            "video/av01" -> "AV1"
            "video/x-vnd.on2.vp9" -> "VP9"
            "video/x-vnd.on2.vp8" -> "VP8"
            MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION -> "Dolby Vision"
            MediaFormat.MIMETYPE_VIDEO_MPEG4 -> "MPEG-4"
            null -> "未知"
            else -> mime.substringAfter('/').uppercase(Locale.US)
        }

        fun audioCodecDisplayName(mime: String?): String? = when (mime?.lowercase(Locale.US)) {
            null -> null
            MediaFormat.MIMETYPE_AUDIO_AAC -> "AAC"
            MediaFormat.MIMETYPE_AUDIO_OPUS -> "Opus"
            MediaFormat.MIMETYPE_AUDIO_VORBIS -> "Vorbis"
            MediaFormat.MIMETYPE_AUDIO_MPEG -> "MP3"
            MediaFormat.MIMETYPE_AUDIO_FLAC -> "FLAC"
            MediaFormat.MIMETYPE_AUDIO_AC3 -> "AC-3"
            MediaFormat.MIMETYPE_AUDIO_EAC3 -> "E-AC-3"
            MediaFormat.MIMETYPE_AUDIO_RAW -> "PCM"
            else -> mime.substringAfter('/').uppercase(Locale.US)
        }

        fun formatFpsValue(fps: Double): String {
            val rounded = fps.roundToInt().toDouble()
            return if (abs(fps - rounded) < 0.015) {
                "${rounded.toInt()} fps"
            } else {
                String.format(Locale.US, "%.2f fps", fps)
            }
        }

        fun formatBitrateValue(bps: Long): String {
            return if (bps >= 1_000_000L) {
                String.format(Locale.US, "%.1f Mbps", bps / 1_000_000.0)
            } else {
                String.format(Locale.US, "%d kbps", max(1L, bps / 1_000L))
            }
        }

        fun formatFileSizeValue(bytes: Long): String {
            val mb = bytes / (1024.0 * 1024.0)
            return if (mb >= 1024.0) {
                String.format(Locale.US, "%.2f GB", mb / 1024.0)
            } else {
                String.format(Locale.US, "%.1f MB", mb)
            }
        }

        fun formatDurationValue(seconds: Double): String {
            val totalSec = max(0, seconds.roundToInt())
            val hours = totalSec / 3600
            val mins = (totalSec % 3600) / 60
            val secs = totalSec % 60
            return if (hours > 0) {
                String.format(Locale.US, "%d:%02d:%02d", hours, mins, secs)
            } else {
                String.format(Locale.US, "%02d:%02d", mins, secs)
            }
        }

        private fun readIntOrNull(format: MediaFormat, key: String): Int? {
            if (!format.containsKey(key)) return null
            return try {
                format.getInteger(key)
            } catch (_: Exception) {
                null
            }
        }

        private fun readLongOrNull(format: MediaFormat, key: String): Long? {
            if (!format.containsKey(key)) return null
            return try {
                format.getLong(key)
            } catch (_: Exception) {
                try {
                    format.getInteger(key).toLong()
                } catch (_: Exception) {
                    null
                }
            }
        }

        private fun queryFileSizeBytes(context: Context, uri: Uri): Long? {
            try {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst() && !cursor.isNull(0)) {
                        val sz = cursor.getLong(0)
                        if (sz > 0L) return sz
                    }
                }
            } catch (_: Exception) {}

            return try {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                    afd.length.takeIf { it > 0L }
                }
            } catch (_: Exception) {
                null
            }
        }

        fun load(context: Context, uri: Uri, displayName: String): VideoMetadata {
            val retriever = MediaMetadataRetriever()
            val extractor = MediaExtractor()
            try {
                retriever.setDataSource(context, uri)
                extractor.setDataSource(context, uri, null)

                var videoTrackFormat: MediaFormat? = null
                var audioTrackFormat: MediaFormat? = null
                for (i in 0 until extractor.trackCount) {
                    val fmt = extractor.getTrackFormat(i)
                    val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                    if (mime.startsWith("video/") && videoTrackFormat == null) {
                        videoTrackFormat = fmt
                    } else if (mime.startsWith("audio/") && audioTrackFormat == null) {
                        audioTrackFormat = fmt
                    }
                }
                if (videoTrackFormat == null) {
                    throw EnhancementException("找不到影片視訊軌道，請選擇有效的影片檔。")
                }

                val hasAudio = audioTrackFormat != null
                val videoMime = videoTrackFormat.getString(MediaFormat.KEY_MIME) ?: MediaFormat.MIMETYPE_VIDEO_AVC
                val videoProfile = readIntOrNull(videoTrackFormat, MediaFormat.KEY_PROFILE)

                val metaWidth = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
                val metaHeight = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
                val fmtWidth = readIntOrNull(videoTrackFormat, MediaFormat.KEY_WIDTH) ?: 0
                val fmtHeight = readIntOrNull(videoTrackFormat, MediaFormat.KEY_HEIGHT) ?: 0

                val rawW = max(2, metaWidth ?: fmtWidth)
                val rawH = max(2, metaHeight ?: fmtHeight)

                val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                    ?.toIntOrNull()
                    ?: readIntOrNull(videoTrackFormat, MediaFormat.KEY_ROTATION)
                    ?: 0
                val normalizedRot = ((rotation % 360) + 360) % 360

                val isRotated = (normalizedRot == 90 || normalizedRot == 270)
                val dispW = if (isRotated) rawH else rawW
                val dispH = if (isRotated) rawW else rawH

                val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull()
                    ?: readLongOrNull(videoTrackFormat, MediaFormat.KEY_DURATION)?.div(1000L)
                    ?: 0L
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

                // Extract color space / transfer / range / static HDR metadata
                var colorStandard = readIntOrNull(videoTrackFormat, MediaFormat.KEY_COLOR_STANDARD)
                var colorTransfer = readIntOrNull(videoTrackFormat, MediaFormat.KEY_COLOR_TRANSFER)
                var colorRange = readIntOrNull(videoTrackFormat, MediaFormat.KEY_COLOR_RANGE)

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    if (colorStandard == null || colorStandard <= 0) {
                        colorStandard = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_COLOR_STANDARD)
                            ?.toIntOrNull()?.takeIf { it > 0 }
                    }
                    if (colorTransfer == null || colorTransfer <= 0) {
                        colorTransfer = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_COLOR_TRANSFER)
                            ?.toIntOrNull()?.takeIf { it > 0 }
                    }
                    if (colorRange == null || colorRange <= 0) {
                        colorRange = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_COLOR_RANGE)
                            ?.toIntOrNull()?.takeIf { it > 0 }
                    }
                }

                val bitsPerSample = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITS_PER_SAMPLE)
                        ?.toIntOrNull()?.takeIf { it > 0 }
                } else {
                    null
                }

                val hdrStaticInfo: ByteArray? = if (videoTrackFormat.containsKey(MediaFormat.KEY_HDR_STATIC_INFO)) {
                    try {
                        videoTrackFormat.getByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO)?.let { bb ->
                            val dup = bb.duplicate()
                            val bytes = ByteArray(dup.remaining())
                            dup.get(bytes)
                            bytes.takeIf { it.isNotEmpty() }
                        }
                    } catch (_: Exception) {
                        null
                    }
                } else {
                    null
                }

                val hasHdr10PlusInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    videoTrackFormat.containsKey(MediaFormat.KEY_HDR10_PLUS_INFO)
                } else {
                    false
                }

                val colorInfo = VideoColorInfo.detect(
                    videoMime = videoMime,
                    profile = videoProfile,
                    colorStandard = colorStandard,
                    colorTransfer = colorTransfer,
                    colorRange = colorRange,
                    bitsPerSample = bitsPerSample,
                    hdrStaticInfo = hdrStaticInfo,
                    hasHdr10PlusInfo = hasHdr10PlusInfo
                )

                val fileSizeBytes = queryFileSizeBytes(context, uri)
                val fmtBitrate = readLongOrNull(videoTrackFormat, MediaFormat.KEY_BIT_RATE)?.takeIf { it > 0L }
                val metaBitrate = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)
                    ?.toLongOrNull()?.takeIf { it > 0L }
                val estBitrate = if (fileSizeBytes != null && fileSizeBytes > 0L && durationSec > 0.1) {
                    ((fileSizeBytes.toDouble() * 8.0) / durationSec).toLong().takeIf { it > 0L }
                } else {
                    null
                }
                val bitrateBps = fmtBitrate ?: metaBitrate ?: estBitrate

                val audioMime = audioTrackFormat?.getString(MediaFormat.KEY_MIME)
                val audioSampleRate = audioTrackFormat?.let { readIntOrNull(it, MediaFormat.KEY_SAMPLE_RATE) }
                val audioChannels = audioTrackFormat?.let { readIntOrNull(it, MediaFormat.KEY_CHANNEL_COUNT) }
                val audioBitrate = audioTrackFormat?.let { readLongOrNull(it, MediaFormat.KEY_BIT_RATE) }?.takeIf { it > 0L }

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
                    thumbnail = thumb,
                    videoMime = videoMime,
                    videoCodecLabel = videoCodecDisplayName(videoMime),
                    videoProfile = videoProfile,
                    colorInfo = colorInfo,
                    bitrateBps = bitrateBps,
                    fileSizeBytes = fileSizeBytes,
                    audioMime = audioMime,
                    audioCodecLabel = audioCodecDisplayName(audioMime),
                    audioSampleRateHz = audioSampleRate,
                    audioChannelCount = audioChannels,
                    audioBitrateBps = audioBitrate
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
    val fsrScale: FsrScaleOption = FsrScaleOption.X2_0,
    val enableHdr10BitPipeline: Boolean = true,
    val bitratePreset: BitratePreset = BitratePreset.MEDIUM,
    val customBitrateMbps: Float = 14.0f,
    val hasUserEditedCustomBitrate: Boolean = false
) {
    val isAnyEnabled: Boolean
        get() = enableRife || enableFsr

    fun shouldUse10BitPipeline(metadata: VideoMetadata?): Boolean {
        return enableHdr10BitPipeline && (metadata?.colorInfo?.is10BitOrHigher == true)
    }

    fun shouldUseHdrPipeline(metadata: VideoMetadata?): Boolean {
        return enableHdr10BitPipeline && (metadata?.colorInfo?.isHdr == true)
    }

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

    fun recommendedBitrates(metadata: VideoMetadata?): RecommendedBitrates {
        if (metadata == null) {
            return RecommendedBitrates(lowMbps = 8.0f, mediumMbps = 14.0f, highMbps = 24.0f)
        }
        val (outW, outH) = outputRawDimensions(metadata.rawWidth, metadata.rawHeight)
        val outFps = outputFps(metadata.nominalFps)
        val is10Bit = shouldUse10BitPipeline(metadata)
        return recommendedBitratesFor(outW, outH, outFps, is10Bit)
    }

    fun resolvedBitrateMbps(metadata: VideoMetadata?): Float {
        val rec = recommendedBitrates(metadata)
        return when (bitratePreset) {
            BitratePreset.LOW -> rec.lowMbps
            BitratePreset.MEDIUM -> rec.mediumMbps
            BitratePreset.HIGH -> rec.highMbps
            BitratePreset.CUSTOM -> customBitrateMbps.coerceIn(MIN_CUSTOM_BITRATE_MBPS, MAX_CUSTOM_BITRATE_MBPS)
        }
    }

    fun resolvedBitrateBps(metadata: VideoMetadata?): Int {
        return (resolvedBitrateMbps(metadata) * 1_000_000.0)
            .roundToInt()
            .coerceIn(
                (MIN_CUSTOM_BITRATE_MBPS * 1_000_000f).roundToInt(),
                (MAX_CUSTOM_BITRATE_MBPS * 1_000_000f).roundToInt()
            )
    }

    fun estimatedOutputFileSizeBytes(metadata: VideoMetadata?): Long? {
        val meta = metadata ?: return null
        return estimateOutputFileSizeBytes(
            videoBitrateBps = resolvedBitrateBps(meta).toLong(),
            durationSeconds = meta.durationSeconds,
            hasAudio = meta.hasAudio,
            audioBitrateBps = meta.audioBitrateBps,
            audioChannelCount = meta.audioChannelCount
        )
    }

    fun colorPipelinePrefix(metadata: VideoMetadata?): String? {
        val color = metadata?.colorInfo ?: return null
        return when {
            color.isHdr && enableHdr10BitPipeline -> {
                "10-bit HDR（${color.hdrFormat.shortLabel} · ${color.colorStandardLabel}）管線"
            }
            color.isHdr && !enableHdr10BitPipeline -> {
                "HDR → 8-bit SDR（BT.709）色調映射"
            }
            color.is10BitOrHigher && enableHdr10BitPipeline -> {
                "10-bit SDR（${color.colorStandardLabel}）管線"
            }
            else -> "8-bit SDR（${color.colorStandardLabel}）管線"
        }
    }

    fun pipelineSummary(metadata: VideoMetadata?): String {
        val coreSummary = when {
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
                return "請至少開啟「補幀」或「超分」其中一項"
            }
        }
        val colorPrefix = colorPipelinePrefix(metadata)
        return if (colorPrefix != null) "$colorPrefix：$coreSummary" else coreSummary
    }

    companion object {
        const val MAX_SUPPORTED_FPS = 120.0
        const val MIN_CUSTOM_BITRATE_MBPS = 1.0f
        const val MAX_CUSTOM_BITRATE_MBPS = 150.0f
        val CANDIDATE_MULTIPLIERS = listOf(2, 3, 4, 5, 6, 8)

        fun validMultipliers(sourceFps: Double?): List<Int> {
            if (sourceFps == null || sourceFps <= 0.0) {
                return listOf(2, 3, 4)
            }
            return CANDIDATE_MULTIPLIERS.filter { mult ->
                sourceFps * mult <= (MAX_SUPPORTED_FPS + 0.5)
            }
        }

        private fun snapMbps(rawMbps: Double): Float {
            val clamped = rawMbps.coerceIn(
                MIN_CUSTOM_BITRATE_MBPS.toDouble(),
                MAX_CUSTOM_BITRATE_MBPS.toDouble()
            )
            return if (clamped < 10.0) {
                ((clamped * 2.0).roundToInt() / 2.0f)
            } else {
                clamped.roundToInt().toFloat()
            }
        }

        fun recommendedBitratesFor(
            outputWidth: Int,
            outputHeight: Int,
            outputFps: Double,
            is10Bit: Boolean
        ): RecommendedBitrates {
            val pixelsPerSec = max(2, outputWidth).toDouble() *
                max(2, outputHeight).toDouble() *
                min(max(1.0, outputFps), MAX_SUPPORTED_FPS)
            val depthScale = if (is10Bit) 1.25 else 1.0

            val low = snapMbps(pixelsPerSec * 0.06 * depthScale / 1_000_000.0)
            val medRaw = snapMbps(pixelsPerSec * 0.10 * depthScale / 1_000_000.0)
            val med = max(low + 0.5f, medRaw).coerceAtMost(MAX_CUSTOM_BITRATE_MBPS)
            val highRaw = snapMbps(pixelsPerSec * 0.16 * depthScale / 1_000_000.0)
            val high = max(med + 1.0f, highRaw).coerceAtMost(MAX_CUSTOM_BITRATE_MBPS)
            return RecommendedBitrates(lowMbps = low, mediumMbps = med, highMbps = high)
        }

        fun estimateOutputFileSizeBytes(
            videoBitrateBps: Long,
            durationSeconds: Double,
            hasAudio: Boolean,
            audioBitrateBps: Long?,
            audioChannelCount: Int?
        ): Long {
            val dur = max(0.01, durationSeconds)
            val videoBytes = (max(100_000L, videoBitrateBps).toDouble() / 8.0) * dur
            val estAudioBps = when {
                !hasAudio -> 0L
                audioBitrateBps != null && audioBitrateBps > 0L -> audioBitrateBps
                audioChannelCount != null && audioChannelCount >= 6 -> 256_000L
                audioChannelCount == 1 -> 64_000L
                else -> 128_000L
            }
            val audioBytes = (estAudioBps.toDouble() / 8.0) * dur
            // Include ~1.5% MP4 container muxing overhead
            return max(1024L, ((videoBytes + audioBytes) * 1.015).roundToLong())
        }

        fun formatMbpsLabel(mbps: Float): String {
            return if (abs(mbps - mbps.roundToInt()) < 0.05f) {
                "${mbps.roundToInt()} Mbps"
            } else {
                String.format(Locale.US, "%.1f Mbps", mbps)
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
    val fileSizeBytes: Long,
    val outputCodecLabel: String = "HEVC",
    val outputColorSummary: String = "8-bit SDR · BT.709",
    val is10BitOutput: Boolean = false,
    val isHdrOutput: Boolean = false,
    val targetBitrateBps: Int = 0,
    val pipelineNotice: String? = null
)

class EnhancementException(message: String, cause: Throwable? = null) : Exception(message, cause)

class EnhancementCancelledException : Exception("已取消影片處理。")

