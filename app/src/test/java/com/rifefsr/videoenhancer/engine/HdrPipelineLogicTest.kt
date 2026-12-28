package com.rifefsr.videoenhancer.engine

import android.media.MediaCodecInfo
import android.media.MediaFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HdrPipelineLogicTest {

    @Test
    fun detectHlg10BitVideo() {
        val info = VideoColorInfo.detect(
            videoMime = MediaFormat.MIMETYPE_VIDEO_HEVC,
            profile = MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10,
            colorStandard = MediaFormat.COLOR_STANDARD_BT2020,
            colorTransfer = MediaFormat.COLOR_TRANSFER_HLG,
            colorRange = MediaFormat.COLOR_RANGE_LIMITED,
            bitsPerSample = null,
            hdrStaticInfo = null,
            hasHdr10PlusInfo = false
        )
        assertTrue(info.isHdr)
        assertTrue(info.is10BitOrHigher)
        assertEquals(10, info.effectiveBitDepth)
        assertEquals(HdrFormat.HLG, info.hdrFormat)
        assertEquals("10-bit HLG", info.dynamicRangeBadge)
        assertEquals("BT.2020 · HLG", info.colorSpaceSummary)
        assertEquals("Limited", info.colorRangeLabel)
        assertEquals(MediaFormat.COLOR_STANDARD_BT2020, info.effectiveOutputColorStandard)
        assertEquals(MediaFormat.COLOR_TRANSFER_HLG, info.effectiveOutputColorTransfer)
    }

    @Test
    fun detectHdr10PqVideoWithStaticMetadata() {
        val staticInfo = ByteArray(25) { it.toByte() }
        val info = VideoColorInfo.detect(
            videoMime = MediaFormat.MIMETYPE_VIDEO_HEVC,
            profile = MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10,
            colorStandard = MediaFormat.COLOR_STANDARD_BT2020,
            colorTransfer = MediaFormat.COLOR_TRANSFER_ST2084,
            colorRange = MediaFormat.COLOR_RANGE_LIMITED,
            bitsPerSample = 10,
            hdrStaticInfo = staticInfo,
            hasHdr10PlusInfo = false
        )
        assertTrue(info.isHdr)
        assertEquals(HdrFormat.HDR10, info.hdrFormat)
        assertEquals("10-bit HDR10", info.dynamicRangeBadge)
        assertEquals("BT.2020 · PQ", info.colorSpaceSummary)
        assertEquals(MediaFormat.COLOR_TRANSFER_ST2084, info.effectiveOutputColorTransfer)
    }

    @Test
    fun detectHdr10PlusAndDolbyVision() {
        val hdr10Plus = VideoColorInfo.detect(
            videoMime = MediaFormat.MIMETYPE_VIDEO_HEVC,
            profile = 0x2000, // HEVCProfileMain10HDR10Plus
            colorStandard = MediaFormat.COLOR_STANDARD_BT2020,
            colorTransfer = MediaFormat.COLOR_TRANSFER_ST2084,
            colorRange = MediaFormat.COLOR_RANGE_LIMITED,
            bitsPerSample = null,
            hdrStaticInfo = null,
            hasHdr10PlusInfo = true
        )
        assertEquals(HdrFormat.HDR10_PLUS, hdr10Plus.hdrFormat)
        assertEquals("10-bit HDR10+", hdr10Plus.dynamicRangeBadge)

        // Dolby Vision Profile 8.4 (HLG compatible, e.g. iPhone/Xiaomi HDR video)
        val dvHlg = VideoColorInfo.detect(
            videoMime = MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION,
            profile = null,
            colorStandard = MediaFormat.COLOR_STANDARD_BT2020,
            colorTransfer = MediaFormat.COLOR_TRANSFER_HLG,
            colorRange = MediaFormat.COLOR_RANGE_LIMITED,
            bitsPerSample = null,
            hdrStaticInfo = null,
            hasHdr10PlusInfo = false
        )
        assertTrue(dvHlg.isHdr)
        assertEquals(HdrFormat.DOLBY_VISION, dvHlg.hdrFormat)
        assertEquals("10-bit DV", dvHlg.dynamicRangeBadge)
        assertEquals(MediaFormat.COLOR_TRANSFER_HLG, dvHlg.effectiveOutputColorTransfer)
    }

    @Test
    fun detect10BitSdrAnd8BitSdr() {
        val sdr10 = VideoColorInfo.detect(
            videoMime = MediaFormat.MIMETYPE_VIDEO_HEVC,
            profile = MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10,
            colorStandard = MediaFormat.COLOR_STANDARD_BT709,
            colorTransfer = MediaFormat.COLOR_TRANSFER_SDR_VIDEO,
            colorRange = MediaFormat.COLOR_RANGE_LIMITED,
            bitsPerSample = 10,
            hdrStaticInfo = null,
            hasHdr10PlusInfo = false
        )
        assertFalse(sdr10.isHdr)
        assertTrue(sdr10.is10BitOrHigher)
        assertEquals("10-bit SDR", sdr10.dynamicRangeBadge)
        assertEquals("BT.709", sdr10.colorSpaceSummary)

        val sdr8 = VideoColorInfo.detect(
            videoMime = MediaFormat.MIMETYPE_VIDEO_AVC,
            profile = MediaCodecInfo.CodecProfileLevel.AVCProfileHigh,
            colorStandard = MediaFormat.COLOR_STANDARD_BT709,
            colorTransfer = MediaFormat.COLOR_TRANSFER_SDR_VIDEO,
            colorRange = MediaFormat.COLOR_RANGE_LIMITED,
            bitsPerSample = 8,
            hdrStaticInfo = null,
            hasHdr10PlusInfo = false
        )
        assertFalse(sdr8.isHdr)
        assertFalse(sdr8.is10BitOrHigher)
        assertEquals("8-bit SDR", sdr8.dynamicRangeBadge)
    }

    @Test
    fun bt2020LimitedYuvToRgbMapsBlackWhiteAndPureRedAccurately() {
        val p = GlEnhancerContext.yuvToRgbParamsFor(
            colorStandard = MediaFormat.COLOR_STANDARD_BT2020,
            colorRange = MediaFormat.COLOR_RANGE_LIMITED
        )

        fun convert(y: Float, cb: Float, cr: Float): Triple<Float, Float, Float> {
            val y0 = y - p.offset[0]
            val u0 = cb - p.offset[1]
            val v0 = cr - p.offset[2]
            val r = p.rowR[0] * y0 + p.rowR[1] * u0 + p.rowR[2] * v0
            val g = p.rowG[0] * y0 + p.rowG[1] * u0 + p.rowG[2] * v0
            val b = p.rowB[0] * y0 + p.rowB[1] * u0 + p.rowB[2] * v0
            return Triple(r, g, b)
        }

        // Black (64/1024, 512/1024, 512/1024)
        val (br, bg, bb) = convert(64f / 1024f, 0.5f, 0.5f)
        assertEquals(0f, br, 1e-4f)
        assertEquals(0f, bg, 1e-4f)
        assertEquals(0f, bb, 1e-4f)

        // White (940/1024, 512/1024, 512/1024)
        val (wr, wg, wb) = convert(940f / 1024f, 0.5f, 0.5f)
        assertEquals(1f, wr, 1e-4f)
        assertEquals(1f, wg, 1e-4f)
        assertEquals(1f, wb, 1e-4f)

        // Pure BT.2020 Red (R=1, G=0, B=0)
        val yRed = 64f / 1024f + 0.2627f * (876f / 1024f)
        val cbRed = 0.5f - (0.2627f / (2f * (1f - 0.0593f))) * (896f / 1024f)
        val crRed = 0.5f + 0.5f * (896f / 1024f)
        val (rr, rg, rb) = convert(yRed, cbRed, crRed)
        assertEquals(1f, rr, 1e-3f)
        assertEquals(0f, rg, 1e-3f)
        assertEquals(0f, rb, 1e-3f)
    }

    @Test
    fun formatHelpersProduceConciseStatusBarLabels() {
        assertEquals("HEVC", VideoMetadata.videoCodecDisplayName(MediaFormat.MIMETYPE_VIDEO_HEVC))
        assertEquals("H.264", VideoMetadata.videoCodecDisplayName(MediaFormat.MIMETYPE_VIDEO_AVC))
        assertEquals("AV1", VideoMetadata.videoCodecDisplayName("video/av01"))
        assertEquals("AAC", VideoMetadata.audioCodecDisplayName(MediaFormat.MIMETYPE_AUDIO_AAC))
        assertEquals("60 fps", VideoMetadata.formatFpsValue(59.99))
        assertEquals("59.94 fps", VideoMetadata.formatFpsValue(59.94))
        assertEquals("29.97 fps", VideoMetadata.formatFpsValue(29.97))
        assertEquals("23.98 fps", VideoMetadata.formatFpsValue(23.976))
        assertEquals("42.5 Mbps", VideoMetadata.formatBitrateValue(42_500_000L))
        assertEquals("850 kbps", VideoMetadata.formatBitrateValue(850_000L))
        assertEquals("01:25", VideoMetadata.formatDurationValue(85.0))
        assertEquals("1:01:05", VideoMetadata.formatDurationValue(3665.0))
        assertEquals("128.0 MB", VideoMetadata.formatFileSizeValue(128L * 1024L * 1024L))
        assertEquals("12 Mbps", EnhancementOptions.formatMbpsLabel(12.0f))
        assertEquals("7.5 Mbps", EnhancementOptions.formatMbpsLabel(7.5f))
    }

    @Test
    fun recommendedBitratesScaleWithResolutionFpsAndBitDepth() {
        val sdr1080p60 = EnhancementOptions.recommendedBitratesFor(1920, 1080, 60.0, is10Bit = false)
        assertTrue(sdr1080p60.lowMbps < sdr1080p60.mediumMbps)
        assertTrue(sdr1080p60.mediumMbps < sdr1080p60.highMbps)
        assertEquals(7.5f, sdr1080p60.lowMbps, 0.01f)
        assertEquals(12.0f, sdr1080p60.mediumMbps, 0.01f)
        assertEquals(20.0f, sdr1080p60.highMbps, 0.01f)

        val hdr1080p60 = EnhancementOptions.recommendedBitratesFor(1920, 1080, 60.0, is10Bit = true)
        assertTrue(hdr1080p60.mediumMbps > sdr1080p60.mediumMbps)
        assertTrue(hdr1080p60.highMbps > sdr1080p60.highMbps)

        val hdr4k60 = EnhancementOptions.recommendedBitratesFor(3840, 2160, 60.0, is10Bit = true)
        assertTrue(hdr4k60.lowMbps < hdr4k60.mediumMbps)
        assertTrue(hdr4k60.mediumMbps < hdr4k60.highMbps)
        assertTrue(hdr4k60.highMbps <= EnhancementOptions.MAX_CUSTOM_BITRATE_MBPS)
    }

    @Test
    fun customBitrateAndEstimatedFileSizeCalculateAccurately() {
        val customOpt = EnhancementOptions(
            bitratePreset = BitratePreset.CUSTOM,
            customBitrateMbps = 25.5f
        )
        assertEquals(25.5f, customOpt.resolvedBitrateMbps(null), 0.01f)
        assertEquals(25_500_000, customOpt.resolvedBitrateBps(null))

        val clampedHigh = EnhancementOptions(
            bitratePreset = BitratePreset.CUSTOM,
            customBitrateMbps = 500.0f
        )
        assertEquals(EnhancementOptions.MAX_CUSTOM_BITRATE_MBPS, clampedHigh.resolvedBitrateMbps(null), 0.01f)

        // 16 Mbps video for 60s without audio => 16e6 / 8 * 60 * 1.015 = 121,800,000 bytes
        val noAudioBytes = EnhancementOptions.estimateOutputFileSizeBytes(
            videoBitrateBps = 16_000_000L,
            durationSeconds = 60.0,
            hasAudio = false,
            audioBitrateBps = null,
            audioChannelCount = null
        )
        assertEquals(121_800_000L, noAudioBytes)

        // With 128 kbps stereo audio => (16,000,000 + 128,000) / 8 * 60 * 1.015 = 122,774,400 bytes
        val withAudioBytes = EnhancementOptions.estimateOutputFileSizeBytes(
            videoBitrateBps = 16_000_000L,
            durationSeconds = 60.0,
            hasAudio = true,
            audioBitrateBps = 128_000L,
            audioChannelCount = 2
        )
        assertEquals(122_774_400L, withAudioBytes)
        assertTrue(withAudioBytes > noAudioBytes)
    }
}
