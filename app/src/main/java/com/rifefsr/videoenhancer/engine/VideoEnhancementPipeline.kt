package com.rifefsr.videoenhancer.engine

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

class PipelineCancelToken {
    private val cancelled = AtomicBoolean(false)
    val isCancelled: Boolean get() = cancelled.get()
    fun cancel() { cancelled.set(true) }
}

/**
 * Streaming hardware-accelerated Android video pipeline (8-bit SDR & 10-bit HDR):
 *   MediaExtractor -> MediaCodec Hardware Decode (SurfaceTexture / OES / GL_EXT_YUV_target)
 *     -> Optional RIFE v4.7 (ONNX Runtime flow + OpenGL ES 3.0 full-res 10-bit/FP16 warp & blend)
 *     -> Optional AMD FSR 1.0 (OpenGL ES 3.0 EASU + RCAS super-resolution at 10-bit/FP16 precision)
 *     -> MediaCodec Hardware Encode (HEVC Main10 HDR / HEVC / H.264 Input Surface)
 *     -> MediaMuxer (with BT.2020/PQ/HLG/HDRStaticInfo color boxes & interleaved audio passthrough)
 */
object VideoEnhancementPipeline {

    private const val HEVC_PROFILE_MAIN10 = MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
    private const val HEVC_PROFILE_MAIN10_HDR10 = MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10
    private const val HEVC_PROFILE_MAIN10_HDR10_PLUS = 0x2000 // API 29

    private data class ActiveEncoderAndGl(
        val encoderMime: String,
        val encoder: MediaCodec,
        val encoderInputSurface: Surface,
        val glCtx: GlEnhancerContext,
        val is10BitOutput: Boolean,
        val isHdrOutput: Boolean,
        val outputColorStandard: Int,
        val outputColorTransfer: Int,
        val outputColorRange: Int,
        val outputHdrStaticInfo: ByteArray?,
        val requestedHardwareToneMap: Boolean,
        val appliedBitrateBps: Int,
        val fallbackNotice: String?
    )

    private fun clampBitrateToCodec(codec: MediaCodec, mime: String, requestedBps: Int): Int {
        return try {
            val range = codec.codecInfo.getCapabilitiesForType(mime)?.videoCapabilities?.bitrateRange
            if (range != null) {
                requestedBps.coerceIn(range.lower, range.upper)
            } else {
                requestedBps
            }
        } catch (_: Exception) {
            requestedBps
        }
    }

    suspend fun processVideo(
        context: Context,
        metadata: VideoMetadata,
        options: EnhancementOptions,
        cancelToken: PipelineCancelToken,
        onProgress: (ProcessingProgress) -> Unit
    ): EnhancementResult = withContext(Dispatchers.Default) {
        if (!options.isAnyEnabled) {
            throw EnhancementException("請至少開啟「RIFE 補幀」或「AMD FSR 1.0 超分」。")
        }
        if (options.enableRife && EnhancementOptions.validMultipliers(metadata.nominalFps).isEmpty()) {
            throw EnhancementException(
                String.format(
                    "原影片幀率已達 %.1f FPS，2x 補幀將超過 120 FPS 上限。可單獨開啟超分處理。",
                    metadata.nominalFps
                )
            )
        }
        runSynchronousPipeline(context, metadata, options, cancelToken, onProgress)
    }

    private fun findTenBitHevcCandidates(
        width: Int,
        height: Int,
        preferredProfiles: List<Int>
    ): List<Pair<String, Int>> {
        val codecList = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        val hwMatches = mutableListOf<Pair<String, Int>>()
        val swMatches = mutableListOf<Pair<String, Int>>()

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

            val videoCaps = caps.videoCapabilities ?: continue
            if (!videoCaps.isSizeSupported(width, height)) continue

            val supportedProfiles = caps.profileLevels?.map { it.profile }?.toSet() ?: emptySet()
            val targetList = if (HdrDeviceCapabilities.isHardwareCodec(info)) hwMatches else swMatches
            for (profile in preferredProfiles) {
                if (supportedProfiles.contains(profile)) {
                    targetList.add(Pair(info.name, profile))
                }
            }
        }
        return hwMatches + swMatches
    }

    private fun selectSdrVideoEncoderCodec(width: Int, height: Int): Pair<String, MediaCodec> {
        val candidates = listOf(MediaFormat.MIMETYPE_VIDEO_HEVC, MediaFormat.MIMETYPE_VIDEO_AVC)
        val codecList = MediaCodecList(MediaCodecList.REGULAR_CODECS)

        for (mime in candidates) {
            val matchingInfos = codecList.codecInfos.filter { info ->
                info.isEncoder && info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
            }.sortedByDescending { HdrDeviceCapabilities.isHardwareCodec(it) }

            for (info in matchingInfos) {
                val caps = try {
                    info.getCapabilitiesForType(mime)?.videoCapabilities
                } catch (_: Exception) {
                    null
                }
                if (caps != null && caps.isSizeSupported(width, height)) {
                    try {
                        return Pair(mime, MediaCodec.createByCodecName(info.name))
                    } catch (_: Exception) {
                        // Try next encoder
                    }
                }
            }
        }

        // Fallback to platform default encoder by MIME
        for (mime in candidates) {
            try {
                return Pair(mime, MediaCodec.createEncoderByType(mime))
            } catch (_: Exception) {}
        }

        throw EnhancementException(
            "目標輸出解析度 (${width}×${height}) 超出此裝置硬體編碼器上限，請改選 1.5x 或關閉超分。"
        )
    }

    private fun tryInitTenBitEncoderAndGl(
        metadata: VideoMetadata,
        inW: Int,
        inH: Int,
        outW: Int,
        outH: Int,
        outFps: Double,
        requestedBitrateBps: Int,
        runRife: Boolean,
        runFsr: Boolean
    ): ActiveEncoderAndGl? {
        val color = metadata.colorInfo
        val outStd = color.effectiveOutputColorStandard
        val outTransfer = color.effectiveOutputColorTransfer
        val outRange = color.effectiveOutputColorRange
        val outIsHdr = color.isHdr
        val outHdrStaticInfo = if (outIsHdr && outTransfer == MediaFormat.COLOR_TRANSFER_ST2084) {
            color.hdrStaticInfo
        } else {
            null
        }

        val preferredProfiles = when {
            outIsHdr && color.hdrFormat == HdrFormat.HDR10_PLUS -> listOf(
                HEVC_PROFILE_MAIN10_HDR10_PLUS,
                HEVC_PROFILE_MAIN10_HDR10,
                HEVC_PROFILE_MAIN10
            )
            outIsHdr && outTransfer == MediaFormat.COLOR_TRANSFER_ST2084 -> listOf(
                HEVC_PROFILE_MAIN10_HDR10,
                HEVC_PROFILE_MAIN10
            )
            else -> listOf(HEVC_PROFILE_MAIN10)
        }

        val candidates = findTenBitHevcCandidates(outW, outH, preferredProfiles)
        if (candidates.isEmpty()) return null

        for ((codecName, profile) in candidates) {
            var enc: MediaCodec? = null
            var surface: Surface? = null
            var gl: GlEnhancerContext? = null
            try {
                enc = MediaCodec.createByCodecName(codecName)
                val appliedBitrate = clampBitrateToCodec(enc, MediaFormat.MIMETYPE_VIDEO_HEVC, requestedBitrateBps)
                val encFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, outW, outH).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, appliedBitrate)
                    setInteger(MediaFormat.KEY_FRAME_RATE, max(1, outFps.roundToInt()))
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                    setInteger(MediaFormat.KEY_PROFILE, profile)
                    setInteger(MediaFormat.KEY_COLOR_STANDARD, outStd)
                    setInteger(MediaFormat.KEY_COLOR_TRANSFER, outTransfer)
                    setInteger(MediaFormat.KEY_COLOR_RANGE, outRange)
                    if (outHdrStaticInfo != null) {
                        setByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO, ByteBuffer.wrap(outHdrStaticInfo))
                    }
                }
                enc.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                surface = enc.createInputSurface()
                enc.start()

                val glColorCfg = GlPipelineColorConfig(
                    use10BitPipeline = true,
                    inputColorStandard = outStd,
                    inputColorTransfer = outTransfer,
                    inputColorRange = outRange,
                    outputColorStandard = outStd,
                    outputColorTransfer = outTransfer,
                    toneMapHdrToSdrInGpu = false
                )
                gl = GlEnhancerContext(
                    encoderInputSurface = surface,
                    inputWidth = inW,
                    inputHeight = inH,
                    outputWidth = outW,
                    outputHeight = outH,
                    enableRife = runRife,
                    enableFsr = runFsr,
                    initialColorConfig = glColorCfg
                )

                return ActiveEncoderAndGl(
                    encoderMime = MediaFormat.MIMETYPE_VIDEO_HEVC,
                    encoder = enc,
                    encoderInputSurface = surface,
                    glCtx = gl,
                    is10BitOutput = true,
                    isHdrOutput = outIsHdr,
                    outputColorStandard = outStd,
                    outputColorTransfer = outTransfer,
                    outputColorRange = outRange,
                    outputHdrStaticInfo = outHdrStaticInfo,
                    requestedHardwareToneMap = false,
                    appliedBitrateBps = appliedBitrate,
                    fallbackNotice = null
                )
            } catch (e: TenBitEglUnsupportedException) {
                try { gl?.close() } catch (_: Exception) {}
                try { enc?.stop() } catch (_: Exception) {}
                try { enc?.release() } catch (_: Exception) {}
                try { surface?.release() } catch (_: Exception) {}
                // EGL itself doesn't support 10-bit RGB10_A2, no need to retry other encoders
                return null
            } catch (_: Exception) {
                try { gl?.close() } catch (_: Exception) {}
                try { enc?.stop() } catch (_: Exception) {}
                try { enc?.release() } catch (_: Exception) {}
                try { surface?.release() } catch (_: Exception) {}
                // Try next 10-bit profile or encoder
            }
        }
        return null
    }

    private fun initEncoderAndGl(
        metadata: VideoMetadata,
        options: EnhancementOptions,
        inW: Int,
        inH: Int,
        outW: Int,
        outH: Int,
        outFps: Double,
        runRife: Boolean,
        runFsr: Boolean
    ): ActiveEncoderAndGl {
        val want10Bit = options.shouldUse10BitPipeline(metadata)
        val requestedBitrateBps = options.resolvedBitrateBps(metadata)
        var fallbackNotice: String? = null

        if (want10Bit) {
            val tenBit = tryInitTenBitEncoderAndGl(
                metadata = metadata,
                inW = inW,
                inH = inH,
                outW = outW,
                outH = outH,
                outFps = outFps,
                requestedBitrateBps = requestedBitrateBps,
                runRife = runRife,
                runFsr = runFsr
            )
            if (tenBit != null) {
                return tenBit
            }
            fallbackNotice = if (metadata.colorInfo.isHdr) {
                "此裝置不支援該解析度的 10-bit HDR 硬體編碼或 10-bit EGL，已自動改用 8-bit SDR 色調映射輸出。"
            } else {
                "此裝置不支援該解析度的 10-bit HEVC 編碼，已自動改用 8-bit SDR 輸出。"
            }
        }

        // Standard 8-bit SDR path (or HDR -> SDR tone-mapped output)
        val (encoderMime, encoder) = selectSdrVideoEncoderCodec(outW, outH)
        val appliedBitrate = clampBitrateToCodec(encoder, encoderMime, requestedBitrateBps)

        val srcColor = metadata.colorInfo
        val sdrStd = if (!srcColor.isHdr && srcColor.colorStandard != null &&
            srcColor.colorStandard != MediaFormat.COLOR_STANDARD_BT2020 &&
            srcColor.colorStandard > 0
        ) {
            srcColor.colorStandard
        } else {
            MediaFormat.COLOR_STANDARD_BT709
        }
        val sdrRange = MediaFormat.COLOR_RANGE_LIMITED

        val encFormat = MediaFormat.createVideoFormat(encoderMime, outW, outH).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, appliedBitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, max(1, outFps.roundToInt()))
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_COLOR_STANDARD, sdrStd)
            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            setInteger(MediaFormat.KEY_COLOR_RANGE, sdrRange)
        }

        var encoderInputSurface: Surface? = null
        try {
            encoder.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoderInputSurface = encoder.createInputSurface()
            encoder.start()
        } catch (e: Exception) {
            try { encoder.release() } catch (_: Exception) {}
            try { encoderInputSurface?.release() } catch (_: Exception) {}
            throw EnhancementException(
                "目標輸出解析度 (${outW}×${outH}) 或幀率 (${outFps.roundToInt()} FPS) 超出此裝置硬體編碼器上限。",
                e
            )
        }

        val requestHwToneMap = srcColor.isHdr && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        val initialGpuToneMap = srcColor.isHdr && !requestHwToneMap
        val glColorCfg = GlPipelineColorConfig(
            use10BitPipeline = false,
            inputColorStandard = srcColor.effectiveOutputColorStandard,
            inputColorTransfer = srcColor.effectiveOutputColorTransfer,
            inputColorRange = srcColor.effectiveOutputColorRange,
            outputColorStandard = sdrStd,
            outputColorTransfer = MediaFormat.COLOR_TRANSFER_SDR_VIDEO,
            toneMapHdrToSdrInGpu = initialGpuToneMap
        )

        val glCtx = try {
            GlEnhancerContext(
                encoderInputSurface = encoderInputSurface,
                inputWidth = inW,
                inputHeight = inH,
                outputWidth = outW,
                outputHeight = outH,
                enableRife = runRife,
                enableFsr = runFsr,
                initialColorConfig = glColorCfg
            )
        } catch (e: Throwable) {
            try { encoder.stop() } catch (_: Exception) {}
            try { encoder.release() } catch (_: Exception) {}
            try { encoderInputSurface.release() } catch (_: Exception) {}
            throw e
        }

        return ActiveEncoderAndGl(
            encoderMime = encoderMime,
            encoder = encoder,
            encoderInputSurface = encoderInputSurface,
            glCtx = glCtx,
            is10BitOutput = false,
            isHdrOutput = false,
            outputColorStandard = sdrStd,
            outputColorTransfer = MediaFormat.COLOR_TRANSFER_SDR_VIDEO,
            outputColorRange = sdrRange,
            outputHdrStaticInfo = null,
            requestedHardwareToneMap = requestHwToneMap,
            appliedBitrateBps = appliedBitrate,
            fallbackNotice = fallbackNotice
        )
    }

    private fun createConfiguredDecoder(
        videoInputFormat: MediaFormat,
        decoderSurface: Surface,
        requestHardwareSdrToneMap: Boolean
    ): MediaCodec {
        val inputMime = videoInputFormat.getString(MediaFormat.KEY_MIME)
            ?: throw EnhancementException("影片格式無效。")

        // Clear rotation key so decoder outputs raw buffer pixels matching our MediaMuxer orientation hint
        if (videoInputFormat.containsKey(MediaFormat.KEY_ROTATION)) {
            videoInputFormat.setInteger(MediaFormat.KEY_ROTATION, 0)
        }
        if (requestHardwareSdrToneMap && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            videoInputFormat.setInteger(
                MediaFormat.KEY_COLOR_TRANSFER_REQUEST,
                MediaFormat.COLOR_TRANSFER_SDR_VIDEO
            )
        }

        return try {
            MediaCodec.createDecoderByType(inputMime).apply {
                configure(videoInputFormat, decoderSurface, null, 0)
                start()
            }
        } catch (primaryErr: Exception) {
            // Backward-compatible Dolby Vision (e.g. Profile 8.1/8.4 from iPhone/Xiaomi) can be decoded as HEVC Main10
            if (inputMime.equals(MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION, ignoreCase = true)) {
                videoInputFormat.setString(MediaFormat.KEY_MIME, MediaFormat.MIMETYPE_VIDEO_HEVC)
                MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_HEVC).apply {
                    configure(videoInputFormat, decoderSurface, null, 0)
                    start()
                }
            } else {
                throw primaryErr
            }
        }
    }

    private fun formatOutputColorSummary(
        is10Bit: Boolean,
        isHdr: Boolean,
        colorStandard: Int,
        colorTransfer: Int
    ): String {
        val depthLabel = if (is10Bit) "10-bit" else "8-bit"
        val stdLabel = when (colorStandard) {
            MediaFormat.COLOR_STANDARD_BT2020 -> "BT.2020"
            MediaFormat.COLOR_STANDARD_BT601_PAL,
            MediaFormat.COLOR_STANDARD_BT601_NTSC -> "BT.601"
            else -> "BT.709"
        }
        val hdrLabel = when {
            !isHdr -> "SDR"
            colorTransfer == MediaFormat.COLOR_TRANSFER_HLG -> "HLG"
            colorTransfer == MediaFormat.COLOR_TRANSFER_ST2084 -> "HDR10 (PQ)"
            else -> "HDR"
        }
        return "$depthLabel $hdrLabel · $stdLabel"
    }

    private fun runSynchronousPipeline(
        context: Context,
        metadata: VideoMetadata,
        options: EnhancementOptions,
        cancelToken: PipelineCancelToken,
        onProgress: (ProcessingProgress) -> Unit
    ): EnhancementResult {
        val startNs = System.nanoTime()
        val rifeMult = options.effectiveRifeMultiplier(metadata.nominalFps)
        val runRife = options.enableRife && rifeMult >= 2
        val runFsr = options.enableFsr

        val inW = metadata.rawWidth
        val inH = metadata.rawHeight
        val (outW, outH) = options.outputRawDimensions(inW, inH)
        val outFps = options.outputFps(metadata.nominalFps)

        val outDir = File(context.cacheDir, "enhanced").apply { mkdirs() }
        val outputFile = File(outDir, "Enhanced_${System.currentTimeMillis()}.mp4")
        if (outputFile.exists()) outputFile.delete()

        var videoExtractor: MediaExtractor? = null
        var preparedAudio: AudioTrackHelper.PreparedAudioSource? = null
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var encoderInputSurface: Surface? = null
        var decoderSurface: Surface? = null
        var surfaceTexture: SurfaceTexture? = null
        var frameThread: HandlerThread? = null
        var glCtx: GlEnhancerContext? = null
        var rifeRunner: RifeOnnxRunner? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false

        try {
            if (runRife) {
                rifeRunner = RifeOnnxRunner(context)
            }

            // 1. Setup Video & Audio Extractors
            videoExtractor = MediaExtractor().apply { setDataSource(context, metadata.uri, null) }
            var videoTrackIndex = -1
            var videoInputFormat: MediaFormat? = null
            var audioTrackSourceIndex = -1
            var audioInputFormat: MediaFormat? = null

            for (i in 0 until videoExtractor.trackCount) {
                val fmt = videoExtractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") && videoTrackIndex < 0) {
                    videoTrackIndex = i
                    videoInputFormat = fmt
                } else if (mime.startsWith("audio/") && audioTrackSourceIndex < 0) {
                    audioTrackSourceIndex = i
                    audioInputFormat = fmt
                }
            }
            if (videoTrackIndex < 0 || videoInputFormat == null) {
                throw EnhancementException("找不到影片視訊軌道。")
            }
            videoExtractor.selectTrack(videoTrackIndex)

            if (audioTrackSourceIndex >= 0 && audioInputFormat != null) {
                if (!AudioTrackHelper.canPassthroughAudioFormatToMp4(audioInputFormat)) {
                    onProgress(
                        ProcessingProgress(
                            fractionCompleted = 0f,
                            processedOutputFrames = 0,
                            estimatedTotalOutputFrames = max(1, metadata.estimatedFrameCount),
                            currentProcessingFps = 0.0,
                            stageDescription = "正在將原音軌轉碼為相容 AAC 格式..."
                        )
                    )
                }
                preparedAudio = AudioTrackHelper.prepareForMp4Muxing(
                    context = context,
                    uri = metadata.uri,
                    sourceAudioTrackIndex = audioTrackSourceIndex,
                    sourceAudioFormat = audioInputFormat,
                    tempDir = outDir,
                    cancelToken = cancelToken
                )
            }

            // 2 & 3. Setup Hardware Video Encoder + OpenGL ES 3.0 / EGL14 Context (10-bit HDR or 8-bit SDR)
            val activePipe = initEncoderAndGl(
                metadata = metadata,
                options = options,
                inW = inW,
                inH = inH,
                outW = outW,
                outH = outH,
                outFps = outFps,
                runRife = runRife,
                runFsr = runFsr
            )
            encoder = activePipe.encoder
            encoderInputSurface = activePipe.encoderInputSurface
            glCtx = activePipe.glCtx

            // 4. Setup SurfaceTexture on Dedicated HandlerThread & Hardware Video Decoder
            frameThread = HandlerThread("DecoderFrameSync").apply { start() }
            val frameSyncLock = Object()
            var frameAvailable = false

            surfaceTexture = SurfaceTexture(glCtx.oesTextureId).apply {
                setDefaultBufferSize(inW, inH)
                setOnFrameAvailableListener({
                    synchronized(frameSyncLock) {
                        frameAvailable = true
                        frameSyncLock.notifyAll()
                    }
                }, Handler(frameThread.looper))
            }
            decoderSurface = Surface(surfaceTexture)

            decoder = createConfiguredDecoder(
                videoInputFormat = videoInputFormat,
                decoderSurface = decoderSurface,
                requestHardwareSdrToneMap = activePipe.requestedHardwareToneMap
            )

            // 5. Setup MediaMuxer (starts automatically when encoder emits INFO_OUTPUT_FORMAT_CHANGED)
            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            if (metadata.rotationDegrees != 0) {
                muxer.setOrientationHint(metadata.rotationDegrees)
            }
            var muxerVideoTrack = -1
            var muxerAudioTrack = -1
            var audioEof = (preparedAudio == null)
            var audioCopyBuf = ByteBuffer.allocateDirect(preparedAudio?.maxBufferSize ?: (512 * 1024))
            val audioBufInfo = MediaCodec.BufferInfo()
            var lastWrittenAudioPtsUs = -1L
            var writtenAudioSamples = 0

            fun pumpAudioUpTo(maxPtsUs: Long) {
                val aExt = preparedAudio?.extractor ?: return
                if (!muxerStarted || muxerAudioTrack < 0 || audioEof) return
                while (true) {
                    val rawSampleTime = aExt.sampleTime
                    if (maxPtsUs >= 0L && rawSampleTime >= 0L && rawSampleTime > maxPtsUs) {
                        break
                    }
                    audioCopyBuf.clear()
                    val sampleSize = aExt.readSampleData(audioCopyBuf, 0)
                    if (sampleSize < 0) {
                        audioEof = true
                        break
                    }
                    if (sampleSize == 0) {
                        if (!aExt.advance()) {
                            audioEof = true
                            break
                        }
                        continue
                    }
                    audioCopyBuf.position(0)
                    audioCopyBuf.limit(sampleSize)
                    val ptsUs = AudioTrackHelper.normalizeAudioPtsUs(rawSampleTime, lastWrittenAudioPtsUs)
                    audioBufInfo.offset = 0
                    audioBufInfo.size = sampleSize
                    audioBufInfo.presentationTimeUs = ptsUs
                    audioBufInfo.flags = if ((aExt.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                        MediaCodec.BUFFER_FLAG_KEY_FRAME
                    } else {
                        0
                    }
                    muxer.writeSampleData(muxerAudioTrack, audioCopyBuf, audioBufInfo)
                    lastWrittenAudioPtsUs = ptsUs
                    writtenAudioSamples++
                    if (!aExt.advance()) {
                        audioEof = true
                        break
                    }
                }
            }

            val encOutInfo = MediaCodec.BufferInfo()
            fun drainEncoder(endOfStream: Boolean) {
                if (endOfStream) {
                    encoder.signalEndOfInputStream()
                }
                var eosIdleAttempts = 0
                while (true) {
                    val timeoutUs = if (endOfStream) 10_000L else 0L
                    val outIdx = encoder.dequeueOutputBuffer(encOutInfo, timeoutUs)
                    when {
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            if (!endOfStream) break
                            eosIdleAttempts++
                            if (eosIdleAttempts > 300) break
                        }
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            eosIdleAttempts = 0
                            if (!muxerStarted) {
                                val outFormat = encoder.outputFormat
                                // Ensure MP4 container writes accurate colr / mdcv / clli boxes for 10-bit HDR
                                if (!outFormat.containsKey(MediaFormat.KEY_COLOR_STANDARD)) {
                                    outFormat.setInteger(MediaFormat.KEY_COLOR_STANDARD, activePipe.outputColorStandard)
                                }
                                if (!outFormat.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                                    outFormat.setInteger(MediaFormat.KEY_COLOR_TRANSFER, activePipe.outputColorTransfer)
                                }
                                if (!outFormat.containsKey(MediaFormat.KEY_COLOR_RANGE)) {
                                    outFormat.setInteger(MediaFormat.KEY_COLOR_RANGE, activePipe.outputColorRange)
                                }
                                if (activePipe.outputHdrStaticInfo != null &&
                                    !outFormat.containsKey(MediaFormat.KEY_HDR_STATIC_INFO)
                                ) {
                                    outFormat.setByteBuffer(
                                        MediaFormat.KEY_HDR_STATIC_INFO,
                                        ByteBuffer.wrap(activePipe.outputHdrStaticInfo)
                                    )
                                }

                                muxerVideoTrack = muxer.addTrack(outFormat)
                                val audioSrc = preparedAudio
                                if (audioSrc != null) {
                                    try {
                                        muxerAudioTrack = muxer.addTrack(audioSrc.format)
                                    } catch (_: Exception) {
                                        // Retry once by transcoding passthrough audio into clean AAC-LC
                                        if (!audioSrc.wasTranscoded && audioInputFormat != null && audioTrackSourceIndex >= 0) {
                                            try { audioSrc.close() } catch (_: Exception) {}
                                            val transcoded = AudioTrackHelper.transcodeToAacTempMp4(
                                                context = context,
                                                uri = metadata.uri,
                                                sourceAudioTrackIndex = audioTrackSourceIndex,
                                                sourceAudioFormat = audioInputFormat,
                                                tempDir = outDir,
                                                cancelToken = cancelToken
                                            )
                                            preparedAudio = transcoded
                                            if (transcoded != null) {
                                                if (transcoded.maxBufferSize > audioCopyBuf.capacity()) {
                                                    audioCopyBuf = ByteBuffer.allocateDirect(transcoded.maxBufferSize)
                                                }
                                                try {
                                                    muxerAudioTrack = muxer.addTrack(transcoded.format)
                                                    audioEof = false
                                                } catch (_: Exception) {
                                                    muxerAudioTrack = -1
                                                    audioEof = true
                                                }
                                            } else {
                                                muxerAudioTrack = -1
                                                audioEof = true
                                            }
                                        } else {
                                            muxerAudioTrack = -1
                                            audioEof = true
                                        }
                                    }
                                }
                                muxer.start()
                                muxerStarted = true
                            }
                        }
                        outIdx >= 0 -> {
                            eosIdleAttempts = 0
                            val encodedData = encoder.getOutputBuffer(outIdx)
                            if (encodedData != null && encOutInfo.size > 0 && (encOutInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                                if (muxerStarted && muxerVideoTrack >= 0) {
                                    encodedData.position(encOutInfo.offset)
                                    encodedData.limit(encOutInfo.offset + encOutInfo.size)
                                    muxer.writeSampleData(muxerVideoTrack, encodedData, encOutInfo)
                                    pumpAudioUpTo(encOutInfo.presentationTimeUs)
                                }
                            }
                            encoder.releaseOutputBuffer(outIdx, false)
                            if ((encOutInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                break
                            }
                        }
                    }
                }
            }

            // 6. Decoder pull helper -> captures next decoded frame into `targetFbo`, returns PTS in microseconds or null on EOS
            val decOutInfo = MediaCodec.BufferInfo()
            var extractorEof = false
            var decoderEof = false
            val stMatrix = FloatArray(16)

            fun readFormatInt(fmt: MediaFormat, key: String, fallback: Int): Int {
                return if (fmt.containsKey(key)) {
                    try {
                        fmt.getInteger(key).takeIf { it > 0 } ?: fallback
                    } catch (_: Exception) {
                        fallback
                    }
                } else {
                    fallback
                }
            }

            fun decodeNextFrameInto(targetFbo: GlEnhancerContext.FboTarget): Long? {
                if (decoderEof) return null
                while (true) {
                    if (cancelToken.isCancelled) throw EnhancementCancelledException()

                    // Feed input packets to hardware decoder
                    if (!extractorEof) {
                        val inIdx = decoder.dequeueInputBuffer(5_000L)
                        if (inIdx >= 0) {
                            val inBuf = decoder.getInputBuffer(inIdx)!!
                            val sampleSize = videoExtractor.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                extractorEof = true
                            } else {
                                val ptsUs = videoExtractor.sampleTime
                                decoder.queueInputBuffer(inIdx, 0, sampleSize, ptsUs, 0)
                                videoExtractor.advance()
                            }
                        }
                    }

                    val outIdx = decoder.dequeueOutputBuffer(decOutInfo, 10_000L)
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val decFmt = decoder.outputFormat
                        val srcColor = metadata.colorInfo
                        val decStd = readFormatInt(
                            decFmt,
                            MediaFormat.KEY_COLOR_STANDARD,
                            if (activePipe.requestedHardwareToneMap) MediaFormat.COLOR_STANDARD_BT709
                            else srcColor.effectiveOutputColorStandard
                        )
                        val decTransfer = readFormatInt(
                            decFmt,
                            MediaFormat.KEY_COLOR_TRANSFER,
                            if (activePipe.requestedHardwareToneMap) MediaFormat.COLOR_TRANSFER_SDR_VIDEO
                            else srcColor.effectiveOutputColorTransfer
                        )
                        val decRange = readFormatInt(
                            decFmt,
                            MediaFormat.KEY_COLOR_RANGE,
                            srcColor.effectiveOutputColorRange
                        )
                        val decOutputsHdr = decTransfer == MediaFormat.COLOR_TRANSFER_ST2084 ||
                            decTransfer == MediaFormat.COLOR_TRANSFER_HLG
                        val needGpuToneMap = !activePipe.isHdrOutput && decOutputsHdr
                        glCtx.updateInputColorConfig(
                            inputColorStandard = decStd,
                            inputColorTransfer = decTransfer,
                            inputColorRange = decRange,
                            toneMapHdrToSdrInGpu = needGpuToneMap
                        )
                        continue
                    }

                    if (outIdx >= 0) {
                        val isEos = (decOutInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        val hasFrame = decOutInfo.size > 0
                        val ptsUs = decOutInfo.presentationTimeUs

                        if (hasFrame) {
                            synchronized(frameSyncLock) { frameAvailable = false }
                            decoder.releaseOutputBuffer(outIdx, true)

                            // Await SurfaceTexture frame arrival
                            synchronized(frameSyncLock) {
                                val deadline = System.currentTimeMillis() + 5_000L
                                while (!frameAvailable) {
                                    val rem = deadline - System.currentTimeMillis()
                                    if (rem <= 0L) {
                                        throw EnhancementException("等待硬體解碼畫面逾時。")
                                    }
                                    frameSyncLock.wait(rem)
                                }
                                frameAvailable = false
                            }

                            surfaceTexture.updateTexImage()
                            surfaceTexture.getTransformMatrix(stMatrix)
                            glCtx.captureOesToTarget(stMatrix, targetFbo)
                            if (isEos) decoderEof = true
                            return ptsUs
                        } else {
                            decoder.releaseOutputBuffer(outIdx, false)
                            if (isEos) {
                                decoderEof = true
                                return null
                            }
                        }
                    }
                }
            }

            // 7. Output Frame Submission Helper with Monotonic PTS & Live Progress Reporting
            val estTotalOutFrames = if (runRife) {
                max(1, (metadata.estimatedFrameCount - 1) * rifeMult + 1)
            } else {
                max(1, metadata.estimatedFrameCount)
            }
            val stageText = options.pipelineSummary(metadata)
            var writtenFrames = 0
            var lastSubmittedPtsUs = -1L

            fun submitRenderedEncoderFrame(desiredPtsUs: Long) {
                var ptsUs = max(0L, desiredPtsUs)
                if (lastSubmittedPtsUs >= 0L && ptsUs <= lastSubmittedPtsUs) {
                    ptsUs = lastSubmittedPtsUs + 100L
                }
                glCtx.swapEncoderSurface(ptsUs)
                drainEncoder(endOfStream = false)

                lastSubmittedPtsUs = ptsUs
                writtenFrames++

                if (writtenFrames == 1 || writtenFrames % 3 == 0 || writtenFrames >= estTotalOutFrames) {
                    val elapsedSec = max(0.001, (System.nanoTime() - startNs) / 1e9)
                    val speedFps = writtenFrames.toDouble() / elapsedSec
                    val frac = min(0.99f, writtenFrames.toFloat() / max(1, estTotalOutFrames).toFloat())
                    onProgress(
                        ProcessingProgress(
                            fractionCompleted = frac,
                            processedOutputFrames = writtenFrames,
                            estimatedTotalOutputFrames = estTotalOutFrames,
                            currentProcessingFps = speedFps,
                            stageDescription = stageText
                        )
                    )
                }
            }

            fun emitKeyframe(sourceTarget: GlEnhancerContext.FboTarget, ptsUs: Long) {
                if (runFsr) {
                    glCtx.renderFsr1ToEncoderSurface(sourceTarget)
                } else {
                    glCtx.renderBlitToEncoderSurface(sourceTarget)
                }
                submitRenderedEncoderFrame(ptsUs)
            }

            // 8. Execute Selected Pipeline Mode
            if (!runRife) {
                // Mode A: AMD FSR 1.0 Super-Resolution Only
                while (true) {
                    if (cancelToken.isCancelled) throw EnhancementCancelledException()
                    val ptsUs = decodeNextFrameInto(glCtx.frame0Target) ?: break
                    emitKeyframe(glCtx.frame0Target, ptsUs)
                }
            } else {
                // Mode B (RIFE Only) & Mode C (RIFE Interpolation First -> AMD FSR 1.0 Super-Resolution Second)
                val runner = rifeRunner ?: throw EnhancementException("找不到 RIFE 模型引擎。")
                var prevTarget = glCtx.frame0Target
                var currTarget = glCtx.frame1Target ?: throw EnhancementException("無法配置雙幀 GPU 緩衝區。")

                val smallBytes = RifeOnnxRunner.GRID_SIZE * RifeOnnxRunner.GRID_SIZE * 4
                var smallBufPrev = ByteBuffer.allocateDirect(smallBytes).order(ByteOrder.nativeOrder())
                var smallBufCurr = ByteBuffer.allocateDirect(smallBytes).order(ByteOrder.nativeOrder())

                val firstPtsUs = decodeNextFrameInto(prevTarget)
                    ?: throw EnhancementException("無法解碼第一幀視訊畫面。")
                var prevPtsUs = firstPtsUs
                glCtx.downsampleAndReadRgba(prevTarget, smallBufPrev)

                while (true) {
                    if (cancelToken.isCancelled) throw EnhancementCancelledException()
                    val currPtsUs = decodeNextFrameInto(currTarget) ?: break
                    val deltaUs = currPtsUs - prevPtsUs

                    // Skip corrupt non-advancing source timestamps gracefully
                    if (deltaUs <= 0L) {
                        continue
                    }

                    // Sub-frame k = 0: Emit original frame `prevTarget` (upscaled via FSR 1.0 if enabled)
                    emitKeyframe(prevTarget, prevPtsUs)

                    // Downsample `currTarget` once to 384x384 for all intermediate timesteps in this pair
                    glCtx.downsampleAndReadRgba(currTarget, smallBufCurr)
                    val isHardSceneCut = RifeOnnxRunner.isSceneCut(smallBufPrev, smallBufCurr)

                    // Sub-frames k = 1 ..< rifeMult
                    for (k in 1 until rifeMult) {
                        if (cancelToken.isCancelled) throw EnhancementCancelledException()

                        val offsetUs = (deltaUs.toDouble() * k.toDouble() / rifeMult.toDouble()).roundToLong()
                        val subPtsUs = prevPtsUs + offsetUs
                        if (subPtsUs <= prevPtsUs || subPtsUs >= currPtsUs) continue

                        val t = k.toFloat() / rifeMult.toFloat()
                        if (isHardSceneCut) {
                            val chosenTarget = if (t < 0.5f) prevTarget else currTarget
                            emitKeyframe(chosenTarget, subPtsUs)
                        } else {
                            val pred = runner.predictFlow(smallBufPrev, smallBufCurr, t)
                            glCtx.uploadRifeFlowAndMask(pred.flowUv, pred.blendMask)

                            if (runFsr && glCtx.warpedNativeTarget != null) {
                                // Step 1: Full-resolution RIFE backward warp & blend at native resolution
                                glCtx.renderRifeWarpBlend(prevTarget, currTarget, glCtx.warpedNativeTarget)
                                // Step 2: AMD FSR 1.0 (EASU + RCAS) super-resolution on the interpolated frame
                                glCtx.renderFsr1ToEncoderSurface(glCtx.warpedNativeTarget)
                            } else {
                                // RIFE-only: warp & blend directly to encoder surface
                                glCtx.renderRifeWarpBlend(prevTarget, currTarget, targetFbo = null)
                            }
                            submitRenderedEncoderFrame(subPtsUs)
                        }
                    }

                    // Advance sliding window & ping-pong both GPU FBO targets and 384x384 RGBA buffers!
                    prevPtsUs = currPtsUs
                    val tmpTarget = prevTarget
                    prevTarget = currTarget
                    currTarget = tmpTarget

                    val tmpSmall = smallBufPrev
                    smallBufPrev = smallBufCurr
                    smallBufCurr = tmpSmall
                }

                // Emit the final source frame
                if (!cancelToken.isCancelled) {
                    emitKeyframe(prevTarget, prevPtsUs)
                }
            }

            if (writtenFrames == 0) {
                throw EnhancementException("未成功編碼任何視訊幀。")
            }

            // 9. Flush Encoder & Drain Any Remaining Audio Samples
            drainEncoder(endOfStream = true)
            pumpAudioUpTo(maxPtsUs = -1L)

            if (muxerStarted) {
                muxer.stop()
                muxerStarted = false
            }

            val totalElapsedSec = max(0.01, (System.nanoTime() - startNs) / 1e9)
            val (dispOutW, dispOutH) = options.outputDisplayDimensions(metadata.displayWidth, metadata.displayHeight)
            val fileSize = outputFile.length()

            onProgress(
                ProcessingProgress(
                    fractionCompleted = 1.0f,
                    processedOutputFrames = writtenFrames,
                    estimatedTotalOutputFrames = writtenFrames,
                    currentProcessingFps = writtenFrames.toDouble() / totalElapsedSec,
                    stageDescription = "處理完成"
                )
            )

            val outCodecBase = VideoMetadata.videoCodecDisplayName(activePipe.encoderMime)
            val outCodecLabel = if (activePipe.is10BitOutput) "$outCodecBase Main10" else outCodecBase
            val outColorSummary = formatOutputColorSummary(
                is10Bit = activePipe.is10BitOutput,
                isHdr = activePipe.isHdrOutput,
                colorStandard = activePipe.outputColorStandard,
                colorTransfer = activePipe.outputColorTransfer
            )

            val finalNotice = buildList {
                activePipe.fallbackNotice?.let { add(it) }
                if (metadata.hasAudio && writtenAudioSamples == 0) {
                    add("原影片音軌無法於此裝置轉碼或寫入，輸出檔案不含音訊。")
                }
            }.takeIf { it.isNotEmpty() }?.joinToString("\n")

            return EnhancementResult(
                outputFile = outputFile,
                outputDisplayWidth = dispOutW,
                outputDisplayHeight = dispOutH,
                outputFps = outFps,
                totalFramesWritten = writtenFrames,
                elapsedSeconds = totalElapsedSec,
                fileSizeBytes = fileSize,
                outputCodecLabel = outCodecLabel,
                outputColorSummary = outColorSummary,
                is10BitOutput = activePipe.is10BitOutput,
                isHdrOutput = activePipe.isHdrOutput,
                targetBitrateBps = activePipe.appliedBitrateBps,
                pipelineNotice = finalNotice
            )
        } catch (e: Throwable) {
            try { outputFile.delete() } catch (_: Exception) {}
            if (e is EnhancementCancelledException || e is EnhancementException) {
                throw e
            }
            throw EnhancementException("影片處理失敗：${e.localizedMessage ?: e.javaClass.simpleName}", e)
        } finally {
            try { if (muxerStarted) muxer?.stop() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            try { decoder?.stop() } catch (_: Exception) {}
            try { decoder?.release() } catch (_: Exception) {}
            try { encoder?.stop() } catch (_: Exception) {}
            try { encoder?.release() } catch (_: Exception) {}
            try { decoderSurface?.release() } catch (_: Exception) {}
            try { surfaceTexture?.release() } catch (_: Exception) {}
            try { frameThread?.quitSafely() } catch (_: Exception) {}
            try { glCtx?.close() } catch (_: Exception) {}
            try { encoderInputSurface?.release() } catch (_: Exception) {}
            try { rifeRunner?.close() } catch (_: Exception) {}
            try { videoExtractor?.release() } catch (_: Exception) {}
            try { preparedAudio?.close() } catch (_: Exception) {}
        }
    }
}

