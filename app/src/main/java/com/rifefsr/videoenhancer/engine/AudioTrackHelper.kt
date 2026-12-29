package com.rifefsr.videoenhancer.engine

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Ensures imported video audio tracks are reliably preserved in the output MP4 container.
 *
 * Handles:
 *  1. Direct lossless passthrough for MP4-compatible AAC (non-ADTS with valid csd-0) / AMR tracks.
 *  2. Automatic MediaCodec decode -> AAC-LC transcoding to a temporary MP4 when the source uses
 *     MP4-incompatible codecs (Opus, MP3, AC-3, E-AC-3, FLAC, Vorbis, PCM/RAW, ADTS-AAC, or AAC
 *     missing csd-0).
 *  3. Safe normalization of negative edit-list/priming audio timestamps and strict monotonic PTS.
 */
internal object AudioTrackHelper {

    private const val DEFAULT_AUDIO_COPY_BUFFER_BYTES = 512 * 1024
    private const val CODEC_TIMEOUT_US = 10_000L

    data class PreparedAudioSource(
        val extractor: MediaExtractor,
        val format: MediaFormat,
        val maxBufferSize: Int,
        val tempFile: File?,
        val wasTranscoded: Boolean
    ) : AutoCloseable {
        override fun close() {
            try { extractor.release() } catch (_: Exception) {}
            try { tempFile?.delete() } catch (_: Exception) {}
        }
    }

    /**
     * Determines whether an extracted audio track can be muxed directly into an MP4 container
     * without transcoding.
     */
    fun canPassthroughAudioFormatToMp4(
        mime: String?,
        hasCsd0: Boolean,
        isAdts: Boolean
    ): Boolean {
        val lower = mime?.lowercase(Locale.US) ?: return false
        return when (lower) {
            MediaFormat.MIMETYPE_AUDIO_AAC -> hasCsd0 && !isAdts
            MediaFormat.MIMETYPE_AUDIO_AMR_NB,
            MediaFormat.MIMETYPE_AUDIO_AMR_WB -> true
            else -> false
        }
    }

    fun canPassthroughAudioFormatToMp4(format: MediaFormat): Boolean {
        val mime = format.getString(MediaFormat.KEY_MIME)
        val hasCsd0 = if (format.containsKey("csd-0")) {
            try {
                val bb = format.getByteBuffer("csd-0")
                bb != null && bb.capacity() >= 2
            } catch (_: Exception) {
                false
            }
        } else {
            false
        }
        val isAdts = if (format.containsKey(MediaFormat.KEY_IS_ADTS)) {
            try {
                format.getInteger(MediaFormat.KEY_IS_ADTS) != 0
            } catch (_: Exception) {
                false
            }
        } else {
            false
        }
        return canPassthroughAudioFormatToMp4(mime = mime, hasCsd0 = hasCsd0, isAdts = isAdts)
    }

    /**
     * Normalizes an audio sample's presentation timestamp for MediaMuxer:
     * - Clamps negative priming/edit-list timestamps to >= 0 instead of dropping the audio track.
     * - Enforces strictly monotonically increasing PTS to prevent MPEG4Writer rejections.
     */
    fun normalizeAudioPtsUs(rawSampleTimeUs: Long, lastWrittenPtsUs: Long): Long {
        var pts = max(0L, rawSampleTimeUs)
        if (lastWrittenPtsUs >= 0L && pts <= lastWrittenPtsUs) {
            pts = lastWrittenPtsUs + 1L
        }
        return pts
    }

    /**
     * Prepares an MP4-muxable audio track (either direct passthrough or transcoded AAC-LC).
     * Returns null if no audio track exists or audio cannot be decoded on this device.
     */
    fun prepareForMp4Muxing(
        context: Context,
        uri: Uri,
        sourceAudioTrackIndex: Int,
        sourceAudioFormat: MediaFormat,
        tempDir: File,
        cancelToken: PipelineCancelToken
    ): PreparedAudioSource? {
        if (canPassthroughAudioFormatToMp4(sourceAudioFormat)) {
            val passthrough = openPassthroughSource(context, uri, sourceAudioTrackIndex)
            if (passthrough != null) {
                return passthrough
            }
        }
        return transcodeToAacTempMp4(
            context = context,
            uri = uri,
            sourceAudioTrackIndex = sourceAudioTrackIndex,
            sourceAudioFormat = sourceAudioFormat,
            tempDir = tempDir,
            cancelToken = cancelToken
        )
    }

    private fun openPassthroughSource(
        context: Context,
        uri: Uri,
        preferredTrackIndex: Int
    ): PreparedAudioSource? {
        val ext = MediaExtractor()
        try {
            ext.setDataSource(context, uri, null)
            val resolvedIndex = resolveAudioTrackIndex(ext, preferredTrackIndex) ?: run {
                ext.release()
                return null
            }
            val fmt = ext.getTrackFormat(resolvedIndex)
            rewindCsdBuffers(fmt)
            ext.selectTrack(resolvedIndex)
            try {
                ext.seekTo(0L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            } catch (_: Exception) {
                // Non-seekable stream: stay at initial position
            }
            val maxInput = readIntOrDefault(fmt, MediaFormat.KEY_MAX_INPUT_SIZE, DEFAULT_AUDIO_COPY_BUFFER_BYTES)
            return PreparedAudioSource(
                extractor = ext,
                format = fmt,
                maxBufferSize = max(DEFAULT_AUDIO_COPY_BUFFER_BYTES, maxInput),
                tempFile = null,
                wasTranscoded = false
            )
        } catch (_: Exception) {
            try { ext.release() } catch (_: Exception) {}
            return null
        }
    }

    private fun resolveAudioTrackIndex(extractor: MediaExtractor, preferredIndex: Int): Int? {
        if (preferredIndex in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(preferredIndex).getString(MediaFormat.KEY_MIME)
            if (mime != null && mime.startsWith("audio/")) {
                return preferredIndex
            }
        }
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)
            if (mime != null && mime.startsWith("audio/")) {
                return i
            }
        }
        return null
    }

    private fun rewindCsdBuffers(format: MediaFormat) {
        for (key in listOf("csd-0", "csd-1", "csd-2")) {
            if (format.containsKey(key)) {
                try {
                    format.getByteBuffer(key)?.rewind()
                } catch (_: Exception) {}
            }
        }
    }

    private fun readIntOrDefault(format: MediaFormat, key: String, defaultVal: Int): Int {
        if (!format.containsKey(key)) return defaultVal
        return try {
            format.getInteger(key).takeIf { it > 0 } ?: defaultVal
        } catch (_: Exception) {
            defaultVal
        }
    }

    /**
     * Transcodes any Android-decodable audio track (Opus, MP3, AC-3, E-AC-3, FLAC, Vorbis,
     * PCM/RAW, ADTS-AAC, etc.) to a clean MP4-compatible AAC-LC temp file.
     */
    fun transcodeToAacTempMp4(
        context: Context,
        uri: Uri,
        sourceAudioTrackIndex: Int,
        sourceAudioFormat: MediaFormat,
        tempDir: File,
        cancelToken: PipelineCancelToken
    ): PreparedAudioSource? {
        val tempFile = File(tempDir, "AudioAac_${System.currentTimeMillis()}.m4a")
        if (tempFile.exists()) tempFile.delete()

        var srcExtractor: MediaExtractor? = null
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var tempMuxer: MediaMuxer? = null
        var muxerStarted = false

        try {
            srcExtractor = MediaExtractor().apply { setDataSource(context, uri, null) }
            val resolvedIndex = resolveAudioTrackIndex(srcExtractor, sourceAudioTrackIndex) ?: return null
            val inputFormat = srcExtractor.getTrackFormat(resolvedIndex)
            val inputMime = inputFormat.getString(MediaFormat.KEY_MIME)
                ?: sourceAudioFormat.getString(MediaFormat.KEY_MIME)
                ?: return null
            srcExtractor.selectTrack(resolvedIndex)
            try {
                srcExtractor.seekTo(0L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            } catch (_: Exception) {}

            val isRawPcm = inputMime.equals(MediaFormat.MIMETYPE_AUDIO_RAW, ignoreCase = true)
            var pcmSampleRate = readIntOrDefault(inputFormat, MediaFormat.KEY_SAMPLE_RATE, 48_000)
            var pcmChannelCount = readIntOrDefault(inputFormat, MediaFormat.KEY_CHANNEL_COUNT, 2)
            var pcmEncoding = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                readIntOrDefault(inputFormat, MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            } else {
                AudioFormat.ENCODING_PCM_16BIT
            }

            if (!isRawPcm) {
                decoder = MediaCodec.createDecoderByType(inputMime).apply {
                    configure(inputFormat, null, null, 0)
                    start()
                }
            }

            tempMuxer = MediaMuxer(tempFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var muxerTrack = -1
            var lastMuxedPtsUs = -1L
            var writtenPackets = 0

            var encSampleRate = 0
            var encChannels = 0
            val encOutInfo = MediaCodec.BufferInfo()

            fun ensureEncoderStarted() {
                if (encoder != null) return
                encChannels = pcmChannelCount.coerceIn(1, 2)
                encSampleRate = selectAacSampleRate(pcmSampleRate)
                val bitrate = if (encChannels == 1) 128_000 else 192_000

                val aacFmt = MediaFormat.createAudioFormat(
                    MediaFormat.MIMETYPE_AUDIO_AAC,
                    encSampleRate,
                    encChannels
                ).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
                }
                encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                    configure(aacFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    start()
                }
            }

            fun drainAacEncoder(waitForEos: Boolean) {
                val enc = encoder ?: return
                var idleAttempts = 0
                while (true) {
                    val timeoutUs = if (waitForEos) CODEC_TIMEOUT_US else 0L
                    val outIdx = enc.dequeueOutputBuffer(encOutInfo, timeoutUs)
                    when {
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            if (!waitForEos) break
                            idleAttempts++
                            if (idleAttempts > 200) break
                        }
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            idleAttempts = 0
                            if (!muxerStarted) {
                                muxerTrack = tempMuxer.addTrack(enc.outputFormat)
                                tempMuxer.start()
                                muxerStarted = true
                            }
                        }
                        outIdx >= 0 -> {
                            idleAttempts = 0
                            val outBuf = enc.getOutputBuffer(outIdx)
                            val isConfig = (encOutInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            if (outBuf != null && encOutInfo.size > 0 && !isConfig && muxerStarted && muxerTrack >= 0) {
                                outBuf.position(encOutInfo.offset)
                                outBuf.limit(encOutInfo.offset + encOutInfo.size)
                                val pts = normalizeAudioPtsUs(encOutInfo.presentationTimeUs, lastMuxedPtsUs)
                                encOutInfo.presentationTimeUs = pts
                                tempMuxer.writeSampleData(muxerTrack, outBuf, encOutInfo)
                                lastMuxedPtsUs = pts
                                writtenPackets++
                            }
                            enc.releaseOutputBuffer(outIdx, false)
                            if ((encOutInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                break
                            }
                        }
                    }
                }
            }

            fun feedPcmToAacEncoder(pcm16Bytes: ByteArray, startPtsUs: Long) {
                if (pcm16Bytes.isEmpty()) return
                ensureEncoderStarted()
                val enc = encoder ?: return
                val bytesPerFrame = max(2, encChannels * 2)
                var offset = 0
                while (offset < pcm16Bytes.size) {
                    if (cancelToken.isCancelled) throw EnhancementCancelledException()
                    val inIdx = enc.dequeueInputBuffer(CODEC_TIMEOUT_US)
                    if (inIdx >= 0) {
                        val inBuf = enc.getInputBuffer(inIdx)!!
                        inBuf.clear()
                        val remaining = pcm16Bytes.size - offset
                        val maxCopy = (min(remaining, inBuf.capacity()) / bytesPerFrame) * bytesPerFrame
                        val toCopy = if (maxCopy > 0) maxCopy else min(remaining, inBuf.capacity())
                        inBuf.put(pcm16Bytes, offset, toCopy)
                        val chunkPtsUs = max(0L, startPtsUs) +
                            ((offset / bytesPerFrame).toLong() * 1_000_000L / max(1, encSampleRate))
                        enc.queueInputBuffer(inIdx, 0, toCopy, chunkPtsUs, 0)
                        offset += toCopy
                    }
                    drainAacEncoder(waitForEos = false)
                }
            }

            if (isRawPcm) {
                val rawBuf = ByteBuffer.allocateDirect(256 * 1024).order(ByteOrder.LITTLE_ENDIAN)
                while (true) {
                    if (cancelToken.isCancelled) throw EnhancementCancelledException()
                    rawBuf.clear()
                    val sampleSize = srcExtractor.readSampleData(rawBuf, 0)
                    if (sampleSize < 0) break
                    val rawPts = max(0L, srcExtractor.sampleTime)
                    rawBuf.position(0)
                    rawBuf.limit(sampleSize)
                    val converted = convertAndPreparePcm16(
                        src = rawBuf,
                        srcEncoding = pcmEncoding,
                        srcChannels = pcmChannelCount,
                        srcSampleRate = pcmSampleRate
                    )
                    feedPcmToAacEncoder(converted, rawPts)
                    if (!srcExtractor.advance()) break
                }
            } else {
                val dec = decoder!!
                val decOutInfo = MediaCodec.BufferInfo()
                var sourceHasMore = true
                var extractorEof = false
                var decoderEof = false

                while (!decoderEof) {
                    if (cancelToken.isCancelled) throw EnhancementCancelledException()

                    if (!extractorEof) {
                        val inIdx = dec.dequeueInputBuffer(CODEC_TIMEOUT_US)
                        if (inIdx >= 0) {
                            if (!sourceHasMore) {
                                dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                extractorEof = true
                            } else {
                                val inBuf = dec.getInputBuffer(inIdx)!!
                                inBuf.clear()
                                val sampleSize = srcExtractor.readSampleData(inBuf, 0)
                                if (sampleSize < 0) {
                                    dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    extractorEof = true
                                } else {
                                    val ptsUs = max(0L, srcExtractor.sampleTime)
                                    dec.queueInputBuffer(inIdx, 0, sampleSize, ptsUs, 0)
                                    sourceHasMore = srcExtractor.advance()
                                }
                            }
                        }
                    }

                    val outIdx = dec.dequeueOutputBuffer(decOutInfo, CODEC_TIMEOUT_US)
                    when {
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val outFmt = dec.outputFormat
                            pcmSampleRate = readIntOrDefault(outFmt, MediaFormat.KEY_SAMPLE_RATE, pcmSampleRate)
                            pcmChannelCount = readIntOrDefault(outFmt, MediaFormat.KEY_CHANNEL_COUNT, pcmChannelCount)
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                                pcmEncoding = readIntOrDefault(outFmt, MediaFormat.KEY_PCM_ENCODING, pcmEncoding)
                            }
                        }
                        outIdx >= 0 -> {
                            val outBuf = dec.getOutputBuffer(outIdx)
                            if (outBuf != null && decOutInfo.size > 0) {
                                outBuf.position(decOutInfo.offset)
                                outBuf.limit(decOutInfo.offset + decOutInfo.size)
                                val converted = convertAndPreparePcm16(
                                    src = outBuf,
                                    srcEncoding = pcmEncoding,
                                    srcChannels = pcmChannelCount,
                                    srcSampleRate = pcmSampleRate
                                )
                                feedPcmToAacEncoder(converted, decOutInfo.presentationTimeUs)
                            }
                            dec.releaseOutputBuffer(outIdx, false)
                            if ((decOutInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                decoderEof = true
                            }
                        }
                    }
                }
            }

            // Signal EOS to AAC encoder & flush remaining packets
            encoder?.let { enc ->
                var eosQueued = false
                for (attempt in 0 until 200) {
                    val inIdx = enc.dequeueInputBuffer(CODEC_TIMEOUT_US)
                    if (inIdx >= 0) {
                        enc.queueInputBuffer(inIdx, 0, 0, max(0L, lastMuxedPtsUs), MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        eosQueued = true
                        break
                    }
                    drainAacEncoder(waitForEos = false)
                }
                if (eosQueued) {
                    drainAacEncoder(waitForEos = true)
                }
            }

            if (muxerStarted) {
                tempMuxer.stop()
                muxerStarted = false
            }

            if (writtenPackets == 0 || !tempFile.exists() || tempFile.length() <= 0L) {
                try { tempFile.delete() } catch (_: Exception) {}
                return null
            }

            val aacExtractor = MediaExtractor().apply { setDataSource(tempFile.absolutePath) }
            val aacTrackIdx = resolveAudioTrackIndex(aacExtractor, 0)
            if (aacTrackIdx == null) {
                aacExtractor.release()
                try { tempFile.delete() } catch (_: Exception) {}
                return null
            }
            val aacFmt = aacExtractor.getTrackFormat(aacTrackIdx)
            rewindCsdBuffers(aacFmt)
            aacExtractor.selectTrack(aacTrackIdx)
            try {
                aacExtractor.seekTo(0L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            } catch (_: Exception) {}

            val maxInput = readIntOrDefault(aacFmt, MediaFormat.KEY_MAX_INPUT_SIZE, DEFAULT_AUDIO_COPY_BUFFER_BYTES)
            return PreparedAudioSource(
                extractor = aacExtractor,
                format = aacFmt,
                maxBufferSize = max(DEFAULT_AUDIO_COPY_BUFFER_BYTES, maxInput),
                tempFile = tempFile,
                wasTranscoded = true
            )
        } catch (e: EnhancementCancelledException) {
            try { tempFile.delete() } catch (_: Exception) {}
            throw e
        } catch (_: Exception) {
            try { tempFile.delete() } catch (_: Exception) {}
            return null
        } finally {
            try { if (muxerStarted) tempMuxer?.stop() } catch (_: Exception) {}
            try { tempMuxer?.release() } catch (_: Exception) {}
            try { decoder?.stop() } catch (_: Exception) {}
            try { decoder?.release() } catch (_: Exception) {}
            try { encoder?.stop() } catch (_: Exception) {}
            try { encoder?.release() } catch (_: Exception) {}
            try { srcExtractor?.release() } catch (_: Exception) {}
        }
    }

    internal fun selectAacSampleRate(sourceRate: Int): Int {
        return when {
            sourceRate <= 0 -> 48_000
            sourceRate > 48_000 -> sourceRate / 2 // e.g. 96kHz -> 48kHz, 88.2kHz -> 44.1kHz
            else -> sourceRate
        }
    }

    /**
     * Converts decoded PCM (16-bit, float32, or 8-bit; 1..8 channels; optional >48kHz decimation)
     * into little-endian 16-bit mono/stereo PCM suitable for Android's AAC-LC encoder.
     */
    internal fun convertAndPreparePcm16(
        src: ByteBuffer,
        srcEncoding: Int,
        srcChannels: Int,
        srcSampleRate: Int
    ): ByteArray {
        val channels = max(1, srcChannels)
        val dup = src.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val remainingBytes = dup.remaining()
        if (remainingBytes <= 0) return ByteArray(0)

        val needDecimate2x = srcSampleRate > 48_000

        // Fast path: already 16-bit mono/stereo at <= 48kHz
        if (srcEncoding == AudioFormat.ENCODING_PCM_16BIT && channels <= 2 && !needDecimate2x) {
            val out = ByteArray(remainingBytes)
            dup.get(out)
            return out
        }

        val bytesPerSample = when (srcEncoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> 4
            AudioFormat.ENCODING_PCM_8BIT -> 1
            else -> 2
        }
        val frameStride = channels * bytesPerSample
        val totalFrames = remainingBytes / frameStride
        if (totalFrames <= 0) return ByteArray(0)

        val outChannels = min(2, channels)
        val stepFrames = if (needDecimate2x) 2 else 1
        val outFrameCount = (totalFrames + stepFrames - 1) / stepFrames
        val outBytes = ByteArray(outFrameCount * outChannels * 2)
        val outBuf = ByteBuffer.wrap(outBytes).order(ByteOrder.LITTLE_ENDIAN)

        fun readSampleNorm(byteOffset: Int): Float {
            return when (srcEncoding) {
                AudioFormat.ENCODING_PCM_FLOAT -> dup.getFloat(byteOffset)
                AudioFormat.ENCODING_PCM_8BIT -> ((dup.get(byteOffset).toInt() and 0xFF) - 128) / 128.0f
                else -> dup.getShort(byteOffset) / 32768.0f
            }
        }

        fun floatToShort(v: Float): Short {
            return (v.coerceIn(-1.0f, 1.0f) * 32767.0f).roundToInt().coerceIn(-32768, 32767).toShort()
        }

        val basePos = dup.position()
        var frameIdx = 0
        while (frameIdx < totalFrames) {
            val fOff = basePos + frameIdx * frameStride
            if (outChannels == 1) {
                outBuf.putShort(floatToShort(readSampleNorm(fOff)))
            } else if (channels == 2) {
                outBuf.putShort(floatToShort(readSampleNorm(fOff)))
                outBuf.putShort(floatToShort(readSampleNorm(fOff + bytesPerSample)))
            } else if (channels >= 6) {
                // Standard ITU-R 5.1 / 7.1 downmix (L, R, C, LFE, Ls, Rs, ...)
                val fl = readSampleNorm(fOff)
                val fr = readSampleNorm(fOff + bytesPerSample)
                val fc = readSampleNorm(fOff + 2 * bytesPerSample)
                val ls = readSampleNorm(fOff + 4 * bytesPerSample)
                val rs = readSampleNorm(fOff + 5 * bytesPerSample)
                val left = (fl + 0.7071f * fc + 0.7071f * ls) * 0.65f
                val right = (fr + 0.7071f * fc + 0.7071f * rs) * 0.65f
                outBuf.putShort(floatToShort(left))
                outBuf.putShort(floatToShort(right))
            } else {
                // Generic 3-5 channel fold down to stereo
                var left = 0f
                var right = 0f
                for (ch in 0 until channels) {
                    val s = readSampleNorm(fOff + ch * bytesPerSample)
                    if (ch % 2 == 0) left += s else right += s
                }
                val scale = 2.0f / channels.toFloat()
                outBuf.putShort(floatToShort(left * scale))
                outBuf.putShort(floatToShort(right * scale))
            }
            frameIdx += stepFrames
        }
        return outBytes
    }
}
