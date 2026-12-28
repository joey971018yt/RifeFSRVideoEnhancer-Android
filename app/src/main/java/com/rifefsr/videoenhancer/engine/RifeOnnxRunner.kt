package com.rifefsr.videoenhancer.engine

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Runs official RIFE v4.7 bidirectional optical flow + occlusion mask estimation
 * via ONNX Runtime Android (XNNPACK / ARM64 NEON accelerated).
 */
class RifeOnnxRunner(context: Context) : AutoCloseable {

    companion object {
        const val GRID_SIZE = 384
        private const val MODEL_ASSET_NAME = "rife_flownet.onnx"

        /**
         * Fast 32x32 grid scene-cut detector on two 384x384 RGBA ByteBuffers (~10 microseconds).
         * Prevents optical-flow warping artifacts across hard camera cuts.
         */
        fun isSceneCut(
            buf0: ByteBuffer,
            buf1: ByteBuffer,
            threshold: Float = 0.30f
        ): Boolean {
            val step = 12
            var diffAccum = 0L
            var sampleCount = 0
            var y = 6
            while (y < GRID_SIZE) {
                val rowBase = y * GRID_SIZE * 4
                var x = 6
                while (x < GRID_SIZE) {
                    val idx = rowBase + x * 4
                    val r0 = buf0.get(idx).toInt() and 0xFF
                    val g0 = buf0.get(idx + 1).toInt() and 0xFF
                    val b0 = buf0.get(idx + 2).toInt() and 0xFF

                    val r1 = buf1.get(idx).toInt() and 0xFF
                    val g1 = buf1.get(idx + 1).toInt() and 0xFF
                    val b1 = buf1.get(idx + 2).toInt() and 0xFF

                    diffAccum += abs(r0 - r1) + abs(g0 - g1) + abs(b0 - b1)
                    sampleCount++
                    x += step
                }
                y += step
            }
            if (sampleCount == 0) return false
            val normalizedDiff = diffAccum.toFloat() / (sampleCount * 3 * 255).toFloat()
            return normalizedDiff > threshold
        }
    }

    data class FlowPrediction(
        val flowUv: FloatBuffer,
        val blendMask: FloatBuffer
    )

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val session: OrtSession

    private val imgShape = longArrayOf(1, GRID_SIZE.toLong(), GRID_SIZE.toLong(), 4)
    private val tsShape = longArrayOf(1, 1, 1, 1)
    private val tsBuffer: FloatBuffer = ByteBuffer.allocateDirect(4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()

    // Reusable direct native output buffers so OpenGL glTexSubImage2D reads zero-copy
    private val flowUvOut: FloatBuffer = ByteBuffer
        .allocateDirect(GRID_SIZE * GRID_SIZE * 4 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()

    private val blendMaskOut: FloatBuffer = ByteBuffer
        .allocateDirect(GRID_SIZE * GRID_SIZE * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()

    init {
        val modelFile = ensureModelExtracted(context)
        val numThreads = min(4, max(2, Runtime.getRuntime().availableProcessors() / 2))

        session = try {
            val opts = OrtSession.SessionOptions().apply {
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                setIntraOpNumThreads(numThreads)
                setInterOpNumThreads(1)
                try {
                    addXnnpack(mapOf("intra_op_num_threads" to numThreads.toString()))
                } catch (_: Throwable) {
                    // Fallback gracefully to default MLAS CPU EP
                }
            }
            opts.use { env.createSession(modelFile.absolutePath, it) }
        } catch (e: Throwable) {
            // Pure CPU fallback if XNNPACK fails on any particular SoC
            val fallbackOpts = OrtSession.SessionOptions().apply {
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                setIntraOpNumThreads(numThreads)
                setInterOpNumThreads(1)
            }
            fallbackOpts.use { env.createSession(modelFile.absolutePath, it) }
        }
    }

    private fun ensureModelExtracted(context: Context): File {
        val outFile = File(context.filesDir, MODEL_ASSET_NAME)
        val expectedSize = try {
            context.assets.openFd(MODEL_ASSET_NAME).use { it.length }
        } catch (_: Exception) {
            -1L
        }
        if (outFile.exists() && outFile.length() > 1_000_000L && (expectedSize <= 0L || outFile.length() == expectedSize)) {
            return outFile
        }
        val tmpFile = File(context.filesDir, "$MODEL_ASSET_NAME.tmp")
        context.assets.open(MODEL_ASSET_NAME).use { input ->
            FileOutputStream(tmpFile).use { output ->
                val buf = ByteArray(1 shl 20)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    output.write(buf, 0, n)
                }
            }
        }
        if (outFile.exists()) outFile.delete()
        if (!tmpFile.renameTo(outFile)) {
            tmpFile.copyTo(outFile, overwrite = true)
            tmpFile.delete()
        }
        return outFile
    }

    fun predictFlow(
        img0Rgba: ByteBuffer,
        img1Rgba: ByteBuffer,
        timestep: Float
    ): FlowPrediction {
        img0Rgba.rewind()
        img1Rgba.rewind()
        tsBuffer.clear()
        tsBuffer.put(timestep)
        tsBuffer.rewind()

        val t0 = OnnxTensor.createTensor(env, img0Rgba, imgShape, OnnxJavaType.UINT8)
        val t1 = OnnxTensor.createTensor(env, img1Rgba, imgShape, OnnxJavaType.UINT8)
        val tts = OnnxTensor.createTensor(env, tsBuffer, tsShape)

        try {
            val inputs = mapOf(
                "img0_rgba" to t0,
                "img1_rgba" to t1,
                "timestep" to tts
            )
            session.run(inputs).use { results ->
                val flowTensor = results.get("flow_uv").orElse(null) as? OnnxTensor
                    ?: throw EnhancementException("RIFE ONNX 未回傳 flow_uv 張量")
                val maskTensor = results.get("blend_mask").orElse(null) as? OnnxTensor
                    ?: throw EnhancementException("RIFE ONNX 未回傳 blend_mask 張量")

                flowUvOut.clear()
                flowUvOut.put(flowTensor.floatBuffer)
                flowUvOut.rewind()

                blendMaskOut.clear()
                blendMaskOut.put(maskTensor.floatBuffer)
                blendMaskOut.rewind()
            }
        } finally {
            t0.close()
            t1.close()
            tts.close()
        }

        return FlowPrediction(flowUv = flowUvOut, blendMask = blendMaskOut)
    }

    override fun close() {
        try {
            session.close()
        } catch (_: Exception) {}
    }
}
