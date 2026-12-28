package com.rifefsr.videoenhancer.engine

import android.media.MediaFormat
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.pow

data class GlPipelineColorConfig(
    val use10BitPipeline: Boolean = false,
    val inputColorStandard: Int = MediaFormat.COLOR_STANDARD_BT709,
    val inputColorTransfer: Int = MediaFormat.COLOR_TRANSFER_SDR_VIDEO,
    val inputColorRange: Int = MediaFormat.COLOR_RANGE_LIMITED,
    val outputColorStandard: Int = MediaFormat.COLOR_STANDARD_BT709,
    val outputColorTransfer: Int = MediaFormat.COLOR_TRANSFER_SDR_VIDEO,
    val toneMapHdrToSdrInGpu: Boolean = false
)

class TenBitEglUnsupportedException(message: String) : Exception(message)

/**
 * Offscreen EGL14 + OpenGL ES 3.0 GPU pipeline attached directly to MediaCodec's encoder input Surface.
 *
 * Implements:
 *   1. Zero-copy OES video frame capture (SurfaceTexture -> native FBO, top-down logical coordinates)
 *      with 10-bit YUV (GL_EXT_YUV_target) BT.2020/BT.709/BT.601 conversion & optional PQ/HLG->SDR tone-mapping
 *   2. High-precision 10-bit / 16-bit-float (GL_RGBA16F / GL_RGB10_A2) intermediate FBOs + 10-bit EGL surface
 *   3. Corner-aligned bilinear resize (native FBO -> 384x384 RGBA8 FBO for ONNX RIFE) & blit
 *   4. Full-resolution RIFE optical flow backward warp & occlusion blend (GL_RGBA32F + GL_R32F)
 *   5. Official AMD FidelityFX Super Resolution 1.0 (EASU 12-tap + RCAS with denoise)
 */
class GlEnhancerContext(
    encoderInputSurface: Surface,
    val inputWidth: Int,
    val inputHeight: Int,
    val outputWidth: Int,
    val outputHeight: Int,
    enableRife: Boolean,
    enableFsr: Boolean,
    initialColorConfig: GlPipelineColorConfig = GlPipelineColorConfig()
) : AutoCloseable {

    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        private const val EGL_GL_COLORSPACE_KHR = 0x309D
        private const val EGL_GL_COLORSPACE_BT2020_PQ_EXT = 0x3340
        private const val EGL_GL_COLORSPACE_BT2020_HLG_EXT = 0x3540
        private const val EGL_COLOR_COMPONENT_TYPE_EXT = 0x3339
        private const val EGL_COLOR_COMPONENT_TYPE_FIXED_EXT = 0x333A

        private const val DEFAULT_RCAS_SHARPNESS_STOPS = 0.25f
        private const val MAX_FP16_FBO_PIXELS = 3840L * 2160L

        private const val TONE_MAP_NONE = 0
        private const val TONE_MAP_PQ_TO_SDR = 1
        private const val TONE_MAP_HLG_TO_SDR = 2

        private val QUAD_VERTICES = floatArrayOf(
            // x,    y,    u,    v
            -1.0f, -1.0f, 0.0f, 0.0f,
             1.0f, -1.0f, 1.0f, 0.0f,
            -1.0f,  1.0f, 0.0f, 1.0f,
             1.0f,  1.0f, 1.0f, 1.0f
        )

        // Shared GLSL ES 3.00 vertex shader passing UV for external OES / YUV capture
        private const val ES3_UV_VERTEX_SHADER = """#version 300 es
            layout(location = 0) in vec2 aPos;
            layout(location = 1) in vec2 aUv;
            out vec2 vUv;
            void main() {
                vUv = aUv;
                gl_Position = vec4(aPos, 0.0, 1.0);
            }
        """

        // Shared GLSL ES 3.00 tone-mapping functions for HDR (PQ/HLG BT.2020) -> SDR (BT.709)
        private const val HDR_TONEMAP_GLSL_HELPERS = """
            vec3 pqEotfToLinearSdrNorm(vec3 pq) {
                const float m1 = 0.1593017578125;
                const float m2 = 78.84375;
                const float c1 = 0.8359375;
                const float c2 = 18.8515625;
                const float c3 = 18.6875;
                vec3 p = pow(clamp(pq, 0.0, 1.0), vec3(1.0 / m2));
                vec3 num = max(p - vec3(c1), vec3(0.0));
                vec3 den = max(vec3(c2) - c3 * p, vec3(1e-6));
                vec3 nits = pow(num / den, vec3(1.0 / m1)) * 10000.0;
                return nits / 203.0;
            }

            float hlgInvOetfChannel(float e) {
                const float a = 0.17883277;
                const float b = 0.28466892;
                const float c = 0.55991073;
                float v = clamp(e, 0.0, 1.0);
                if (v <= 0.5) {
                    return (v * v) / 3.0;
                }
                return (exp((v - c) / a) + b) / 12.0;
            }

            vec3 hlgToLinearSdrNorm(vec3 hlg) {
                vec3 lin = vec3(
                    hlgInvOetfChannel(hlg.r),
                    hlgInvOetfChannel(hlg.g),
                    hlgInvOetfChannel(hlg.b)
                );
                float y = max(dot(lin, vec3(0.2627, 0.6780, 0.0593)), 1e-6);
                return lin * pow(y, 0.2) * 3.0;
            }

            vec3 applyHdrToSdrToneMap(vec3 encodedRgb, int mode) {
                if (mode == 0) {
                    return clamp(encodedRgb, 0.0, 1.0);
                }
                vec3 lin2020 = (mode == 1)
                    ? pqEotfToLinearSdrNorm(encodedRgb)
                    : hlgToLinearSdrNorm(encodedRgb);

                // Luminance-preserving C1-continuous knee compression (preserves SDR midtones)
                float luma = max(dot(lin2020, vec3(0.2627, 0.6780, 0.0593)), 0.0);
                const float knee = 0.75;
                float mappedLuma = (luma <= knee)
                    ? luma
                    : knee + (1.0 - knee) * ((luma - knee) / ((luma - knee) + (1.0 - knee)));
                vec3 comp2020 = (luma > 1e-6) ? (lin2020 * (mappedLuma / luma)) : vec3(0.0);

                // ITU-R BT.2087 linear BT.2020 -> BT.709 gamut conversion
                vec3 lin709 = vec3(
                     1.6604910 * comp2020.r - 0.5876411 * comp2020.g - 0.0728499 * comp2020.b,
                    -0.1245505 * comp2020.r + 1.1328999 * comp2020.g - 0.0083494 * comp2020.b,
                    -0.0181508 * comp2020.r - 0.1005789 * comp2020.g + 1.1187297 * comp2020.b
                );
                vec3 clamped709 = clamp(lin709, 0.0, 1.0);
                return pow(clamped709, vec3(1.0 / 2.2));
            }
        """

        // Tier 1: Direct 10-bit YUV external texture capture via GL_EXT_YUV_target (preserves full 10-bit BT.2020)
        private const val OES_YUV_EXT_FRAGMENT_SHADER = """#version 300 es
            #extension GL_EXT_YUV_target : require
            precision highp float;
            uniform __samplerExternal2DY2YEXT uOesTex;
            uniform mat4 uSTMatrix;
            uniform vec3 uYuvOffset;
            uniform vec3 uRowR;
            uniform vec3 uRowG;
            uniform vec3 uRowB;
            uniform int uToneMapMode;
            in vec2 vUv;
            out vec4 fragColor;
            $HDR_TONEMAP_GLSL_HELPERS
            void main() {
                vec2 tc = (uSTMatrix * vec4(vUv.x, 1.0 - vUv.y, 0.0, 1.0)).xy;
                vec3 yuv = texture(uOesTex, tc).xyz;
                vec3 ycbcr = yuv - uYuvOffset;
                vec3 rgb = vec3(
                    dot(uRowR, ycbcr),
                    dot(uRowG, ycbcr),
                    dot(uRowB, ycbcr)
                );
                vec3 outRgb = applyHdrToSdrToneMap(rgb, uToneMapMode);
                fragColor = vec4(clamp(outRgb, 0.0, 1.0), 1.0);
            }
        """

        // Tier 2: GLSL ES 3.00 external OES texture capture (highp float sampling + optional tone-mapping)
        private const val OES_ES3_FRAGMENT_SHADER = """#version 300 es
            #extension GL_OES_EGL_image_external_essl3 : require
            precision highp float;
            uniform samplerExternalOES uOesTex;
            uniform mat4 uSTMatrix;
            uniform int uToneMapMode;
            in vec2 vUv;
            out vec4 fragColor;
            $HDR_TONEMAP_GLSL_HELPERS
            void main() {
                vec2 tc = (uSTMatrix * vec4(vUv.x, 1.0 - vUv.y, 0.0, 1.0)).xy;
                vec3 rgb = texture(uOesTex, tc).rgb;
                vec3 outRgb = applyHdrToSdrToneMap(rgb, uToneMapMode);
                fragColor = vec4(clamp(outRgb, 0.0, 1.0), 1.0);
            }
        """

        // Tier 3: GLSL ES 1.00 for OES external texture compatibility across 100% of Android GPUs
        private const val OES_LEGACY_VERTEX_SHADER = """
            attribute vec2 aPos;
            attribute vec2 aUv;
            varying vec2 vUv;
            void main() {
                vUv = aUv;
                gl_Position = vec4(aPos, 0.0, 1.0);
            }
        """

        private const val OES_LEGACY_FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision highp float;
            uniform samplerExternalOES uOesTex;
            uniform mat4 uSTMatrix;
            varying vec2 vUv;
            void main() {
                // Flip V on capture so row y=0 in internal FBOs is always the TOP of the video (upright for RIFE)
                vec2 tc = (uSTMatrix * vec4(vUv.x, 1.0 - vUv.y, 0.0, 1.0)).xy;
                vec4 c = texture2D(uOesTex, tc);
                gl_FragColor = vec4(clamp(c.rgb, 0.0, 1.0), 1.0);
            }
        """

        // Shared GLSL ES 3.00 vertex shader for all 2D texture compute/fragment passes
        private const val ES3_VERTEX_SHADER = """#version 300 es
            layout(location = 0) in vec2 aPos;
            layout(location = 1) in vec2 aUv;
            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
            }
        """

        private const val RESIZE_BLIT_FRAGMENT_SHADER = """#version 300 es
            precision highp float;
            uniform sampler2D uInTex;
            uniform int uOutWidth;
            uniform int uOutHeight;
            uniform int uFlipY;
            out vec4 fragColor;

            vec4 readClamped(ivec2 c, ivec2 sz) {
                return texelFetch(uInTex, clamp(c, ivec2(0), sz - ivec2(1)), 0);
            }

            vec4 readBilinearClamped(vec2 coord, ivec2 sz) {
                vec2 maxC = vec2(float(sz.x - 1), float(sz.y - 1));
                vec2 cl = clamp(coord, vec2(0.0), maxC);
                vec2 f = floor(cl);
                vec2 t = cl - f;
                ivec2 p00 = ivec2(f);
                vec4 c00 = readClamped(p00, sz);
                vec4 c10 = readClamped(p00 + ivec2(1, 0), sz);
                vec4 c01 = readClamped(p00 + ivec2(0, 1), sz);
                vec4 c11 = readClamped(p00 + ivec2(1, 1), sz);
                return mix(mix(c00, c10, t.x), mix(c01, c11, t.x), t.y);
            }

            void main() {
                ivec2 gid = ivec2(gl_FragCoord.xy);
                int logicalY = (uFlipY != 0) ? (uOutHeight - 1 - gid.y) : gid.y;
                ivec2 inSz = textureSize(uInTex, 0);

                if (inSz.x == uOutWidth && inSz.y == uOutHeight) {
                    fragColor = readClamped(ivec2(gid.x, logicalY), inSz);
                    return;
                }

                float u = (uOutWidth > 1) ? (float(gid.x) / float(uOutWidth - 1)) : 0.0;
                float v = (uOutHeight > 1) ? (float(logicalY) / float(uOutHeight - 1)) : 0.0;
                vec2 srcCoord = vec2(u * float(inSz.x - 1), v * float(inSz.y - 1));
                vec4 col = readBilinearClamped(srcCoord, inSz);
                fragColor = vec4(clamp(col.rgb, 0.0, 1.0), 1.0);
            }
        """

        private const val RIFE_WARP_BLEND_FRAGMENT_SHADER = """#version 300 es
            precision highp float;
            uniform sampler2D uFrame0Tex;
            uniform sampler2D uFrame1Tex;
            uniform sampler2D uFlowUVTex;
            uniform sampler2D uMaskTex;
            uniform int uOutWidth;
            uniform int uOutHeight;
            uniform int uFlipY;
            out vec4 fragColor;

            vec4 fetchClamped(sampler2D tex, ivec2 c, ivec2 sz) {
                return texelFetch(tex, clamp(c, ivec2(0), sz - ivec2(1)), 0);
            }

            vec4 fetchBilinear(sampler2D tex, vec2 coord, ivec2 sz) {
                vec2 maxC = vec2(float(sz.x - 1), float(sz.y - 1));
                vec2 cl = clamp(coord, vec2(0.0), maxC);
                vec2 f = floor(cl);
                vec2 t = cl - f;
                ivec2 p00 = ivec2(f);
                vec4 c00 = fetchClamped(tex, p00, sz);
                vec4 c10 = fetchClamped(tex, p00 + ivec2(1, 0), sz);
                vec4 c01 = fetchClamped(tex, p00 + ivec2(0, 1), sz);
                vec4 c11 = fetchClamped(tex, p00 + ivec2(1, 1), sz);
                return mix(mix(c00, c10, t.x), mix(c01, c11, t.x), t.y);
            }

            void main() {
                ivec2 gid = ivec2(gl_FragCoord.xy);
                int logicalY = (uFlipY != 0) ? (uOutHeight - 1 - gid.y) : gid.y;

                float maxOutX = float(max(uOutWidth - 1, 1));
                float maxOutY = float(max(uOutHeight - 1, 1));
                float u = float(gid.x) / maxOutX;
                float v = float(logicalY) / maxOutY;

                ivec2 flowSz = textureSize(uFlowUVTex, 0);
                vec2 flowCoord = vec2(u * float(max(flowSz.x - 1, 1)), v * float(max(flowSz.y - 1, 1)));

                vec4 flowUV = fetchBilinear(uFlowUVTex, flowCoord, flowSz);
                float mask = clamp(fetchBilinear(uMaskTex, flowCoord, flowSz).r, 0.0, 1.0);

                vec2 src0 = vec2(float(gid.x) + flowUV.x * maxOutX, float(logicalY) + flowUV.y * maxOutY);
                vec2 src1 = vec2(float(gid.x) + flowUV.z * maxOutX, float(logicalY) + flowUV.w * maxOutY);

                ivec2 frameSz = textureSize(uFrame0Tex, 0);
                vec3 warped0 = fetchBilinear(uFrame0Tex, src0, frameSz).rgb;
                vec3 warped1 = fetchBilinear(uFrame1Tex, src1, frameSz).rgb;

                vec3 merged = clamp(warped0 * mask + warped1 * (1.0 - mask), 0.0, 1.0);
                fragColor = vec4(merged, 1.0);
            }
        """

        // Official AMD FidelityFX Super Resolution 1.0 Pass 1: EASU (MIT License)
        private const val FSR1_EASU_FRAGMENT_SHADER = """#version 300 es
            precision highp float;
            uniform sampler2D uInTex;
            uniform vec4 uCon0; // (inW/outW, inH/outH, 0.5*inW/outW - 0.5, 0.5*inH/outH - 0.5)
            out vec4 fragColor;

            vec3 readClampedRgb(ivec2 c, ivec2 sz) {
                return texelFetch(uInTex, clamp(c, ivec2(0), sz - ivec2(1)), 0).rgb;
            }

            float fsrApproxLuma2(vec3 rgb) {
                return rgb.b * 0.5 + (rgb.r * 0.5 + rgb.g);
            }

            void fsrEasuTapF(
                inout vec3 aC,
                inout float aW,
                vec2 off,
                vec2 dir,
                vec2 len2,
                float lob,
                float clp,
                vec3 c
            ) {
                vec2 v;
                v.x = (off.x * dir.x) + (off.y * dir.y);
                v.y = (off.x * (-dir.y)) + (off.y * dir.x);
                v *= len2;
                float d2 = min(v.x * v.x + v.y * v.y, clp);

                float wB = (2.0 / 5.0) * d2 - 1.0;
                float wA = lob * d2 - 1.0;
                wB *= wB;
                wA *= wA;
                wB = (25.0 / 16.0) * wB - (25.0 / 16.0 - 1.0);
                float w = wB * wA;

                aC += c * w;
                aW += w;
            }

            void fsrEasuSetF(
                inout vec2 dir,
                inout float len,
                vec2 pp,
                bool biS,
                bool biT,
                bool biU,
                bool biV,
                float lA,
                float lB,
                float lC,
                float lD,
                float lE
            ) {
                float w = 0.0;
                if (biS) w = (1.0 - pp.x) * (1.0 - pp.y);
                if (biT) w = pp.x * (1.0 - pp.y);
                if (biU) w = (1.0 - pp.x) * pp.y;
                if (biV) w = pp.x * pp.y;

                float dc = lD - lC;
                float cb = lC - lB;
                float lenX = 1.0 / max(max(abs(dc), abs(cb)), 1e-5);
                float dirX = lD - lB;
                dir.x += dirX * w;
                lenX = clamp(abs(dirX) * lenX, 0.0, 1.0);
                lenX *= lenX;
                len += lenX * w;

                float ec = lE - lC;
                float ca = lC - lA;
                float lenY = 1.0 / max(max(abs(ec), abs(ca)), 1e-5);
                float dirY = lE - lA;
                dir.y += dirY * w;
                lenY = clamp(abs(dirY) * lenY, 0.0, 1.0);
                lenY *= lenY;
                len += lenY * w;
            }

            void main() {
                ivec2 gid = ivec2(gl_FragCoord.xy);
                ivec2 inSz = textureSize(uInTex, 0);

                vec2 pp = vec2(gid) * uCon0.xy + uCon0.zw;
                vec2 fpF = floor(pp);
                pp -= fpF;
                ivec2 fp = ivec2(fpF);

                vec3 cB = readClampedRgb(fp + ivec2( 0, -1), inSz);
                vec3 cC = readClampedRgb(fp + ivec2( 1, -1), inSz);
                vec3 cE = readClampedRgb(fp + ivec2(-1,  0), inSz);
                vec3 cF = readClampedRgb(fp + ivec2( 0,  0), inSz);
                vec3 cG = readClampedRgb(fp + ivec2( 1,  0), inSz);
                vec3 cH = readClampedRgb(fp + ivec2( 2,  0), inSz);
                vec3 cI = readClampedRgb(fp + ivec2(-1,  1), inSz);
                vec3 cJ = readClampedRgb(fp + ivec2( 0,  1), inSz);
                vec3 cK = readClampedRgb(fp + ivec2( 1,  1), inSz);
                vec3 cL = readClampedRgb(fp + ivec2( 2,  1), inSz);
                vec3 cN = readClampedRgb(fp + ivec2( 0,  2), inSz);
                vec3 cO = readClampedRgb(fp + ivec2( 1,  2), inSz);

                float lumaB = fsrApproxLuma2(cB);
                float lumaC = fsrApproxLuma2(cC);
                float lumaE = fsrApproxLuma2(cE);
                float lumaF = fsrApproxLuma2(cF);
                float lumaG = fsrApproxLuma2(cG);
                float lumaH = fsrApproxLuma2(cH);
                float lumaI = fsrApproxLuma2(cI);
                float lumaJ = fsrApproxLuma2(cJ);
                float lumaK = fsrApproxLuma2(cK);
                float lumaL = fsrApproxLuma2(cL);
                float lumaN = fsrApproxLuma2(cN);
                float lumaO = fsrApproxLuma2(cO);

                vec2 dir = vec2(0.0);
                float len = 0.0;
                fsrEasuSetF(dir, len, pp, true,  false, false, false, lumaB, lumaE, lumaF, lumaG, lumaJ);
                fsrEasuSetF(dir, len, pp, false, true,  false, false, lumaC, lumaF, lumaG, lumaH, lumaK);
                fsrEasuSetF(dir, len, pp, false, false, true,  false, lumaF, lumaI, lumaJ, lumaK, lumaN);
                fsrEasuSetF(dir, len, pp, false, false, false, true,  lumaG, lumaJ, lumaK, lumaL, lumaO);

                vec2 dir2 = dir * dir;
                float dirR = dir2.x + dir2.y;
                bool zro = dirR < (1.0 / 32768.0);
                dirR = zro ? 1.0 : inversesqrt(max(dirR, 1e-8));
                dir.x = zro ? 1.0 : dir.x;
                dir *= dirR;

                len = len * 0.5;
                len *= len;

                float stretch = (dir.x * dir.x + dir.y * dir.y) / max(max(abs(dir.x), abs(dir.y)), 1e-5);
                vec2 len2 = vec2(1.0 + (stretch - 1.0) * len, 1.0 - 0.5 * len);
                float lob = 0.5 + ((0.25 - 0.04) - 0.5) * len;
                float clp = 1.0 / lob;

                vec3 min4 = min(min(cF, cG), min(cJ, cK));
                vec3 max4 = max(max(cF, cG), max(cJ, cK));

                vec3 aC = vec3(0.0);
                float aW = 0.0;
                fsrEasuTapF(aC, aW, vec2( 0.0, -1.0) - pp, dir, len2, lob, clp, cB);
                fsrEasuTapF(aC, aW, vec2( 1.0, -1.0) - pp, dir, len2, lob, clp, cC);
                fsrEasuTapF(aC, aW, vec2(-1.0,  1.0) - pp, dir, len2, lob, clp, cI);
                fsrEasuTapF(aC, aW, vec2( 0.0,  1.0) - pp, dir, len2, lob, clp, cJ);
                fsrEasuTapF(aC, aW, vec2( 0.0,  0.0) - pp, dir, len2, lob, clp, cF);
                fsrEasuTapF(aC, aW, vec2(-1.0,  0.0) - pp, dir, len2, lob, clp, cE);
                fsrEasuTapF(aC, aW, vec2( 1.0,  1.0) - pp, dir, len2, lob, clp, cK);
                fsrEasuTapF(aC, aW, vec2( 2.0,  1.0) - pp, dir, len2, lob, clp, cL);
                fsrEasuTapF(aC, aW, vec2( 2.0,  0.0) - pp, dir, len2, lob, clp, cH);
                fsrEasuTapF(aC, aW, vec2( 1.0,  0.0) - pp, dir, len2, lob, clp, cG);
                fsrEasuTapF(aC, aW, vec2( 1.0,  2.0) - pp, dir, len2, lob, clp, cO);
                fsrEasuTapF(aC, aW, vec2( 0.0,  2.0) - pp, dir, len2, lob, clp, cN);

                vec3 pix = clamp(aC / max(aW, 1e-6), min4, max4);
                fragColor = vec4(clamp(pix, 0.0, 1.0), 1.0);
            }
        """

        // Official AMD FidelityFX Super Resolution 1.0 Pass 2: RCAS with Denoise (MIT License)
        private const val FSR1_RCAS_FRAGMENT_SHADER = """#version 300 es
            precision highp float;
            uniform sampler2D uInTex;
            uniform float uSharpnessLinear;
            uniform int uOutHeight;
            uniform int uFlipY;
            out vec4 fragColor;

            vec3 readClampedRgb(ivec2 c, ivec2 sz) {
                return texelFetch(uInTex, clamp(c, ivec2(0), sz - ivec2(1)), 0).rgb;
            }

            float fsrApproxLuma2(vec3 rgb) {
                return rgb.b * 0.5 + (rgb.r * 0.5 + rgb.g);
            }

            void main() {
                ivec2 gid = ivec2(gl_FragCoord.xy);
                int logicalY = (uFlipY != 0) ? (uOutHeight - 1 - gid.y) : gid.y;
                ivec2 sp = ivec2(gid.x, logicalY);
                ivec2 inSz = textureSize(uInTex, 0);

                vec3 b = readClampedRgb(sp + ivec2( 0, -1), inSz);
                vec3 d = readClampedRgb(sp + ivec2(-1,  0), inSz);
                vec3 e = readClampedRgb(sp, inSz);
                vec3 f = readClampedRgb(sp + ivec2( 1,  0), inSz);
                vec3 h = readClampedRgb(sp + ivec2( 0,  1), inSz);

                float bL = fsrApproxLuma2(b);
                float dL = fsrApproxLuma2(d);
                float eL = fsrApproxLuma2(e);
                float fL = fsrApproxLuma2(f);
                float hL = fsrApproxLuma2(h);

                float nz = 0.25 * (bL + dL + fL + hL) - eL;
                float maxL = max(max(max(bL, dL), eL), max(fL, hL));
                float minL = min(min(min(bL, dL), eL), min(fL, hL));
                nz = clamp(abs(nz) / max(maxL - minL, 1e-5), 0.0, 1.0);
                nz = -0.5 * nz + 1.0;

                vec3 mn4 = min(min(b, d), min(f, h));
                vec3 mx4 = max(max(b, d), max(f, h));

                float hitMinR = min(mn4.r, e.r) / max(4.0 * mx4.r, 1e-6);
                float hitMinG = min(mn4.g, e.g) / max(4.0 * mx4.g, 1e-6);
                float hitMinB = min(mn4.b, e.b) / max(4.0 * mx4.b, 1e-6);

                float hitMaxR = (1.0 - max(mx4.r, e.r)) / min(4.0 * mn4.r - 4.0, -1e-6);
                float hitMaxG = (1.0 - max(mx4.g, e.g)) / min(4.0 * mn4.g - 4.0, -1e-6);
                float hitMaxB = (1.0 - max(mx4.b, e.b)) / min(4.0 * mn4.b - 4.0, -1e-6);

                float lobeR = max(-hitMinR, hitMaxR);
                float lobeG = max(-hitMinG, hitMaxG);
                float lobeB = max(-hitMinB, hitMaxB);

                float kFsrRcasLimit = 0.25 - (1.0 / 16.0);
                float lobe = max(-kFsrRcasLimit, min(max(max(lobeR, lobeG), lobeB), 0.0)) * uSharpnessLinear;
                lobe *= nz;

                float rcpL = 1.0 / (4.0 * lobe + 1.0);
                vec3 pix = (lobe * (b + d + h + f) + e) * rcpL;
                fragColor = vec4(clamp(pix, 0.0, 1.0), 1.0);
            }
        """

        internal data class YuvToRgbParams(
            val offset: FloatArray,
            val rowR: FloatArray,
            val rowG: FloatArray,
            val rowB: FloatArray
        )

        internal fun yuvToRgbParamsFor(colorStandard: Int, colorRange: Int): YuvToRgbParams {
            val isFullRange = (colorRange == MediaFormat.COLOR_RANGE_FULL)
            return when (colorStandard) {
                MediaFormat.COLOR_STANDARD_BT2020 -> if (isFullRange) {
                    YuvToRgbParams(
                        offset = floatArrayOf(0.0f, 0.5f, 0.5f),
                        rowR = floatArrayOf(1.0f, 0.0f, 1.474600f),
                        rowG = floatArrayOf(1.0f, -0.164553f, -0.571353f),
                        rowB = floatArrayOf(1.0f, 1.881400f, 0.0f)
                    )
                } else {
                    // ITU-R BT.2020 10-bit narrow range (Y: 64..940, Cb/Cr: 64..960)
                    YuvToRgbParams(
                        offset = floatArrayOf(0.0625f, 0.5f, 0.5f),
                        rowR = floatArrayOf(1.168950f, 0.0f, 1.685257f),
                        rowG = floatArrayOf(1.168950f, -0.188061f, -0.652975f),
                        rowB = floatArrayOf(1.168950f, 2.150171f, 0.0f)
                    )
                }
                MediaFormat.COLOR_STANDARD_BT601_PAL,
                MediaFormat.COLOR_STANDARD_BT601_NTSC -> if (isFullRange) {
                    YuvToRgbParams(
                        offset = floatArrayOf(0.0f, 0.5f, 0.5f),
                        rowR = floatArrayOf(1.0f, 0.0f, 1.402000f),
                        rowG = floatArrayOf(1.0f, -0.344136f, -0.714136f),
                        rowB = floatArrayOf(1.0f, 1.772000f, 0.0f)
                    )
                } else {
                    YuvToRgbParams(
                        offset = floatArrayOf(0.0625f, 0.5f, 0.5f),
                        rowR = floatArrayOf(1.168950f, 0.0f, 1.602286f),
                        rowG = floatArrayOf(1.168950f, -0.393298f, -0.816155f),
                        rowB = floatArrayOf(1.168950f, 2.025143f, 0.0f)
                    )
                }
                else -> if (isFullRange) {
                    // BT.709 Full Range
                    YuvToRgbParams(
                        offset = floatArrayOf(0.0f, 0.5f, 0.5f),
                        rowR = floatArrayOf(1.0f, 0.0f, 1.574800f),
                        rowG = floatArrayOf(1.0f, -0.187324f, -0.468124f),
                        rowB = floatArrayOf(1.0f, 1.855600f, 0.0f)
                    )
                } else {
                    // BT.709 Limited Range (10-bit narrow)
                    YuvToRgbParams(
                        offset = floatArrayOf(0.0625f, 0.5f, 0.5f),
                        rowR = floatArrayOf(1.168950f, 0.0f, 1.799771f),
                        rowG = floatArrayOf(1.168950f, -0.214085f, -0.534999f),
                        rowB = floatArrayOf(1.168950f, 2.120686f, 0.0f)
                    )
                }
            }
        }
    }

    private enum class OesShaderMode {
        YUV_EXT_ES3,
        OES_ES3,
        OES_LEGACY
    }

    data class FboTarget(val fbo: Int, val tex: Int, val width: Int, val height: Int)

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var colorConfig: GlPipelineColorConfig = initialColorConfig
    val is10BitPipelineActive: Boolean
    val supportsFloatColorBuffer: Boolean

    val oesTextureId: Int

    private val quadVbo: Int
    private val es3Vao: Int

    private val oesShaderMode: OesShaderMode
    private val oesProgram: Int
    private val oesPosAttr: Int
    private val oesUvAttr: Int
    private val oesTexLoc: Int
    private val oesMatrixLoc: Int
    private val oesYuvOffsetLoc: Int
    private val oesRowRLoc: Int
    private val oesRowGLoc: Int
    private val oesRowBLoc: Int
    private val oesToneMapModeLoc: Int

    private val resizeProgram: Int
    private val resizeTexLoc: Int
    private val resizeOutWLoc: Int
    private val resizeOutHLoc: Int
    private val resizeFlipYLoc: Int

    private val rifeProgram: Int
    private val rifeFrame0Loc: Int
    private val rifeFrame1Loc: Int
    private val rifeFlowLoc: Int
    private val rifeMaskLoc: Int
    private val rifeOutWLoc: Int
    private val rifeOutHLoc: Int
    private val rifeFlipYLoc: Int

    private val easuProgram: Int
    private val easuInTexLoc: Int
    private val easuCon0Loc: Int

    private val rcasProgram: Int
    private val rcasInTexLoc: Int
    private val rcasSharpLoc: Int
    private val rcasOutHLoc: Int
    private val rcasFlipYLoc: Int

    val frame0Target: FboTarget
    val frame1Target: FboTarget?
    val smallTarget: FboTarget?
    val warpedNativeTarget: FboTarget?
    val easuScratchTarget: FboTarget?

    private val flowUvTex: Int
    private val maskTex: Int

    private val sharpnessLinear: Float = 2.0f.pow(-DEFAULT_RCAS_SHARPNESS_STOPS)

    init {
        is10BitPipelineActive = colorConfig.use10BitPipeline
        initEgl(encoderInputSurface, colorConfig)

        val glExtensions = GLES30.glGetString(GLES30.GL_EXTENSIONS) ?: ""
        supportsFloatColorBuffer = glExtensions.contains("GL_EXT_color_buffer_float") ||
            glExtensions.contains("GL_EXT_color_buffer_half_float")

        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDisable(GLES30.GL_CULL_FACE)

        // Create shared fullscreen quad VBO and ES3 VAO
        val vboBuf = ByteBuffer.allocateDirect(QUAD_VERTICES.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(QUAD_VERTICES)
                position(0)
            }
        val bufs = IntArray(1)
        GLES30.glGenBuffers(1, bufs, 0)
        quadVbo = bufs[0]
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, quadVbo)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, QUAD_VERTICES.size * 4, vboBuf, GLES30.GL_STATIC_DRAW)

        val vaos = IntArray(1)
        GLES30.glGenVertexArrays(1, vaos, 0)
        es3Vao = vaos[0]
        GLES30.glBindVertexArray(es3Vao)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, quadVbo)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, 0)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, 8)
        GLES30.glBindVertexArray(0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)

        // Create external OES texture for MediaCodec hardware decoder
        val oesArr = IntArray(1)
        GLES30.glGenTextures(1, oesArr, 0)
        oesTextureId = oesArr[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)

        // Select best OES capture program:
        // Use GL_EXT_YUV_target for 10-bit/HDR/tone-mapping inputs to preserve 10-bit precision and exact BT.2020 matrix.
        val needsHighPrecisionOrHdrInput = colorConfig.use10BitPipeline ||
            colorConfig.toneMapHdrToSdrInGpu ||
            colorConfig.inputColorTransfer == MediaFormat.COLOR_TRANSFER_ST2084 ||
            colorConfig.inputColorTransfer == MediaFormat.COLOR_TRANSFER_HLG

        val (selectedMode, selectedOesProgram) = buildBestOesProgram(glExtensions, needsHighPrecisionOrHdrInput)
        oesShaderMode = selectedMode
        oesProgram = selectedOesProgram
        oesPosAttr = if (oesShaderMode == OesShaderMode.OES_LEGACY) GLES30.glGetAttribLocation(oesProgram, "aPos") else -1
        oesUvAttr = if (oesShaderMode == OesShaderMode.OES_LEGACY) GLES30.glGetAttribLocation(oesProgram, "aUv") else -1
        oesTexLoc = GLES30.glGetUniformLocation(oesProgram, "uOesTex")
        oesMatrixLoc = GLES30.glGetUniformLocation(oesProgram, "uSTMatrix")
        oesYuvOffsetLoc = if (oesShaderMode == OesShaderMode.YUV_EXT_ES3) GLES30.glGetUniformLocation(oesProgram, "uYuvOffset") else -1
        oesRowRLoc = if (oesShaderMode == OesShaderMode.YUV_EXT_ES3) GLES30.glGetUniformLocation(oesProgram, "uRowR") else -1
        oesRowGLoc = if (oesShaderMode == OesShaderMode.YUV_EXT_ES3) GLES30.glGetUniformLocation(oesProgram, "uRowG") else -1
        oesRowBLoc = if (oesShaderMode == OesShaderMode.YUV_EXT_ES3) GLES30.glGetUniformLocation(oesProgram, "uRowB") else -1
        oesToneMapModeLoc = if (oesShaderMode != OesShaderMode.OES_LEGACY) GLES30.glGetUniformLocation(oesProgram, "uToneMapMode") else -1

        resizeProgram = buildProgram(ES3_VERTEX_SHADER, RESIZE_BLIT_FRAGMENT_SHADER)
        resizeTexLoc = GLES30.glGetUniformLocation(resizeProgram, "uInTex")
        resizeOutWLoc = GLES30.glGetUniformLocation(resizeProgram, "uOutWidth")
        resizeOutHLoc = GLES30.glGetUniformLocation(resizeProgram, "uOutHeight")
        resizeFlipYLoc = GLES30.glGetUniformLocation(resizeProgram, "uFlipY")

        rifeProgram = buildProgram(ES3_VERTEX_SHADER, RIFE_WARP_BLEND_FRAGMENT_SHADER)
        rifeFrame0Loc = GLES30.glGetUniformLocation(rifeProgram, "uFrame0Tex")
        rifeFrame1Loc = GLES30.glGetUniformLocation(rifeProgram, "uFrame1Tex")
        rifeFlowLoc = GLES30.glGetUniformLocation(rifeProgram, "uFlowUVTex")
        rifeMaskLoc = GLES30.glGetUniformLocation(rifeProgram, "uMaskTex")
        rifeOutWLoc = GLES30.glGetUniformLocation(rifeProgram, "uOutWidth")
        rifeOutHLoc = GLES30.glGetUniformLocation(rifeProgram, "uOutHeight")
        rifeFlipYLoc = GLES30.glGetUniformLocation(rifeProgram, "uFlipY")

        easuProgram = buildProgram(ES3_VERTEX_SHADER, FSR1_EASU_FRAGMENT_SHADER)
        easuInTexLoc = GLES30.glGetUniformLocation(easuProgram, "uInTex")
        easuCon0Loc = GLES30.glGetUniformLocation(easuProgram, "uCon0")

        rcasProgram = buildProgram(ES3_VERTEX_SHADER, FSR1_RCAS_FRAGMENT_SHADER)
        rcasInTexLoc = GLES30.glGetUniformLocation(rcasProgram, "uInTex")
        rcasSharpLoc = GLES30.glGetUniformLocation(rcasProgram, "uSharpnessLinear")
        rcasOutHLoc = GLES30.glGetUniformLocation(rcasProgram, "uOutHeight")
        rcasFlipYLoc = GLES30.glGetUniformLocation(rcasProgram, "uFlipY")

        // Allocate reusable FBO render targets (16F/10-bit for 10-bit pipeline; RGBA8 for 8-bit SDR & ONNX grid)
        frame0Target = createWorkingFbo(inputWidth, inputHeight)
        frame1Target = if (enableRife) createWorkingFbo(inputWidth, inputHeight) else null
        smallTarget = if (enableRife) createRgba8Fbo(RifeOnnxRunner.GRID_SIZE, RifeOnnxRunner.GRID_SIZE) else null
        warpedNativeTarget = if (enableRife && enableFsr) createWorkingFbo(inputWidth, inputHeight) else null
        easuScratchTarget = if (enableFsr) createWorkingFbo(outputWidth, outputHeight) else null

        if (enableRife) {
            flowUvTex = createFloatTexture(RifeOnnxRunner.GRID_SIZE, RifeOnnxRunner.GRID_SIZE, GLES30.GL_RGBA32F, GLES30.GL_RGBA)
            maskTex = createFloatTexture(RifeOnnxRunner.GRID_SIZE, RifeOnnxRunner.GRID_SIZE, GLES30.GL_R32F, GLES30.GL_RED)
        } else {
            flowUvTex = 0
            maskTex = 0
        }
    }

    /** Updates runtime color metadata when hardware decoder emits INFO_OUTPUT_FORMAT_CHANGED. */
    fun updateInputColorConfig(
        inputColorStandard: Int,
        inputColorTransfer: Int,
        inputColorRange: Int,
        toneMapHdrToSdrInGpu: Boolean
    ) {
        colorConfig = colorConfig.copy(
            inputColorStandard = inputColorStandard,
            inputColorTransfer = inputColorTransfer,
            inputColorRange = inputColorRange,
            toneMapHdrToSdrInGpu = toneMapHdrToSdrInGpu
        )
    }

    private fun buildBestOesProgram(glExtensions: String, preferHdrYuv: Boolean): Pair<OesShaderMode, Int> {
        if (preferHdrYuv && glExtensions.contains("GL_EXT_YUV_target")) {
            try {
                return Pair(OesShaderMode.YUV_EXT_ES3, buildProgram(ES3_UV_VERTEX_SHADER, OES_YUV_EXT_FRAGMENT_SHADER))
            } catch (_: Exception) {
                // Fall through to OES ESSL3
            }
        }
        if (preferHdrYuv && glExtensions.contains("GL_OES_EGL_image_external_essl3")) {
            try {
                return Pair(OesShaderMode.OES_ES3, buildProgram(ES3_UV_VERTEX_SHADER, OES_ES3_FRAGMENT_SHADER))
            } catch (_: Exception) {
                // Fall through to legacy GLSL 1.00 OES
            }
        }
        return Pair(OesShaderMode.OES_LEGACY, buildProgram(OES_LEGACY_VERTEX_SHADER, OES_LEGACY_FRAGMENT_SHADER))
    }

    private fun chooseEglConfig(eglExtensions: String, request10Bit: Boolean): EGLConfig {
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)

        if (request10Bit) {
            val hasFloatExt = eglExtensions.contains("EGL_EXT_pixel_format_float")
            val candidates = buildList {
                if (hasFloatExt) {
                    add(
                        intArrayOf(
                            EGL14.EGL_RED_SIZE, 10,
                            EGL14.EGL_GREEN_SIZE, 10,
                            EGL14.EGL_BLUE_SIZE, 10,
                            EGL14.EGL_ALPHA_SIZE, 2,
                            EGL_COLOR_COMPONENT_TYPE_EXT, EGL_COLOR_COMPONENT_TYPE_FIXED_EXT,
                            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
                            EGL_RECORDABLE_ANDROID, 1,
                            EGL14.EGL_NONE
                        )
                    )
                }
                add(
                    intArrayOf(
                        EGL14.EGL_RED_SIZE, 10,
                        EGL14.EGL_GREEN_SIZE, 10,
                        EGL14.EGL_BLUE_SIZE, 10,
                        EGL14.EGL_ALPHA_SIZE, 2,
                        EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
                        EGL_RECORDABLE_ANDROID, 1,
                        EGL14.EGL_NONE
                    )
                )
                add(
                    intArrayOf(
                        EGL14.EGL_RED_SIZE, 10,
                        EGL14.EGL_GREEN_SIZE, 10,
                        EGL14.EGL_BLUE_SIZE, 10,
                        EGL14.EGL_ALPHA_SIZE, 2,
                        EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
                        EGL14.EGL_NONE
                    )
                )
            }
            for (attribs in candidates) {
                numConfigs[0] = 0
                if (EGL14.eglChooseConfig(eglDisplay, attribs, 0, configs, 0, configs.size, numConfigs, 0) &&
                    numConfigs[0] > 0 && configs[0] != null
                ) {
                    return configs[0]!!
                }
            }
            throw TenBitEglUnsupportedException("此裝置 GPU 不支援 10-bit (RGB10_A2) EGL 輸出組態。")
        }

        val attribList = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        if (!EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, configs.size, numConfigs, 0) ||
            numConfigs[0] <= 0 || configs[0] == null
        ) {
            throw EnhancementException("找不到支援 OpenGL ES 3.0 錄影輸出的 EGL 組態。")
        }
        return configs[0]!!
    }

    private fun cleanupEglHandles() {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            try {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
                if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                EGL14.eglReleaseThread()
                EGL14.eglTerminate(eglDisplay)
            } catch (_: Exception) {}
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglContext = EGL14.EGL_NO_CONTEXT
        eglSurface = EGL14.EGL_NO_SURFACE
    }

    private fun initEgl(surface: Surface, cfg: GlPipelineColorConfig) {
        try {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
                throw EnhancementException("無法取得 Android EGL 顯示環境。")
            }
            val version = IntArray(2)
            if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
                throw EnhancementException("EGL 初始化失敗。")
            }

            val eglExtensions = EGL14.eglQueryString(eglDisplay, EGL14.EGL_EXTENSIONS) ?: ""
            val eglConfig = chooseEglConfig(eglExtensions, cfg.use10BitPipeline)

            val contextAttribs = intArrayOf(
                EGL14.EGL_CONTEXT_CLIENT_VERSION, 3,
                EGL14.EGL_NONE
            )
            eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
            if (eglContext == EGL14.EGL_NO_CONTEXT) {
                throw EnhancementException("無法建立 OpenGL ES 3.0 Context。")
            }

            val surfaceAttribs = buildWindowSurfaceAttribs(eglExtensions, cfg)
            eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, surfaceAttribs, 0)
            if (eglSurface == EGL14.EGL_NO_SURFACE && surfaceAttribs.size > 1) {
                // Gracefully retry without explicit EGL colorspace if vendor driver rejects it on MediaCodec Surface
                eglSurface = EGL14.eglCreateWindowSurface(
                    eglDisplay,
                    eglConfig,
                    surface,
                    intArrayOf(EGL14.EGL_NONE),
                    0
                )
            }
            if (eglSurface == EGL14.EGL_NO_SURFACE) {
                if (cfg.use10BitPipeline) {
                    throw TenBitEglUnsupportedException("無法建立 10-bit 編碼器 EGLSurface。")
                }
                throw EnhancementException("無法建立編碼器 EGLSurface。")
            }

            if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                throw EnhancementException("無法綁定 OpenGL ES Context。")
            }
        } catch (t: Throwable) {
            cleanupEglHandles()
            throw t
        }
    }

    private fun buildWindowSurfaceAttribs(eglExtensions: String, cfg: GlPipelineColorConfig): IntArray {
        if (!cfg.use10BitPipeline || !eglExtensions.contains("EGL_KHR_gl_colorspace")) {
            return intArrayOf(EGL14.EGL_NONE)
        }
        val colorspace = when (cfg.outputColorTransfer) {
            MediaFormat.COLOR_TRANSFER_ST2084 -> {
                if (eglExtensions.contains("EGL_EXT_gl_colorspace_bt2020_pq")) EGL_GL_COLORSPACE_BT2020_PQ_EXT else null
            }
            MediaFormat.COLOR_TRANSFER_HLG -> {
                if (eglExtensions.contains("EGL_EXT_gl_colorspace_bt2020_hlg")) EGL_GL_COLORSPACE_BT2020_HLG_EXT else null
            }
            else -> null
        }
        return if (colorspace != null) {
            intArrayOf(EGL_GL_COLORSPACE_KHR, colorspace, EGL14.EGL_NONE)
        } else {
            intArrayOf(EGL14.EGL_NONE)
        }
    }

    /** Creates an intermediate working FBO: RGBA16F / RGB10_A2 in 10-bit mode, RGBA8 in 8-bit mode. */
    private fun createWorkingFbo(width: Int, height: Int): FboTarget {
        if (is10BitPipelineActive) {
            val pixelCount = width.toLong() * height.toLong()
            if (supportsFloatColorBuffer && pixelCount <= MAX_FP16_FBO_PIXELS) {
                tryCreateFbo(width, height, GLES30.GL_RGBA16F, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT)?.let {
                    return it
                }
            }
            tryCreateFbo(
                width,
                height,
                GLES30.GL_RGB10_A2,
                GLES30.GL_RGBA,
                GLES30.GL_UNSIGNED_INT_2_10_10_10_REV
            )?.let {
                return it
            }
        }
        return createRgba8Fbo(width, height)
    }

    private fun tryCreateFbo(
        width: Int,
        height: Int,
        internalFormat: Int,
        format: Int,
        type: Int
    ): FboTarget? {
        val texArr = IntArray(1)
        GLES30.glGenTextures(1, texArr, 0)
        val tex = texArr[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, internalFormat, width, height, 0, format, type, null)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        val fboArr = IntArray(1)
        GLES30.glGenFramebuffers(1, fboArr, 0)
        val fbo = fboArr[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER,
            GLES30.GL_COLOR_ATTACHMENT0,
            GLES30.GL_TEXTURE_2D,
            tex,
            0
        )
        val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)

        if (status != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            GLES30.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
            GLES30.glDeleteTextures(1, intArrayOf(tex), 0)
            return null
        }
        return FboTarget(fbo = fbo, tex = tex, width = width, height = height)
    }

    private fun createRgba8Fbo(width: Int, height: Int): FboTarget {
        return tryCreateFbo(width, height, GLES30.GL_RGBA8, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE)
            ?: throw EnhancementException("GPU Framebuffer (${width}x${height}) 建立失敗。")
    }

    private fun createFloatTexture(width: Int, height: Int, internalFormat: Int, format: Int): Int {
        val texArr = IntArray(1)
        GLES30.glGenTextures(1, texArr, 0)
        val tex = texArr[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D,
            0,
            internalFormat,
            width,
            height,
            0,
            format,
            GLES30.GL_FLOAT,
            null
        )
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        return tex
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, source.trimIndent())
        GLES30.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(shader)
            GLES30.glDeleteShader(shader)
            throw EnhancementException("OpenGL Shader 編譯失敗：$log")
        }
        return shader
    }

    private fun buildProgram(vsSource: String, fsSource: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vsSource)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fsSource)
        val program = GLES30.glCreateProgram()
        GLES30.glAttachShader(program, vs)
        GLES30.glAttachShader(program, fs)
        GLES30.glLinkProgram(program)
        val linked = IntArray(1)
        GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, linked, 0)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        if (linked[0] == 0) {
            val log = GLES30.glGetProgramInfoLog(program)
            GLES30.glDeleteProgram(program)
            throw EnhancementException("OpenGL Program 連結失敗：$log")
        }
        return program
    }

    private fun drawEs3Quad() {
        GLES30.glBindVertexArray(es3Vao)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glBindVertexArray(0)
    }

    private fun resolveToneMapMode(): Int {
        if (!colorConfig.toneMapHdrToSdrInGpu) return TONE_MAP_NONE
        return when (colorConfig.inputColorTransfer) {
            MediaFormat.COLOR_TRANSFER_ST2084 -> TONE_MAP_PQ_TO_SDR
            MediaFormat.COLOR_TRANSFER_HLG -> TONE_MAP_HLG_TO_SDR
            else -> TONE_MAP_NONE
        }
    }

    /** Captures the latest decoded SurfaceTexture frame into `target` in top-down logical orientation. */
    fun captureOesToTarget(stMatrix: FloatArray, target: FboTarget) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, target.fbo)
        GLES30.glViewport(0, 0, target.width, target.height)
        GLES30.glUseProgram(oesProgram)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES30.glUniform1i(oesTexLoc, 0)
        GLES30.glUniformMatrix4fv(oesMatrixLoc, 1, false, stMatrix, 0)

        when (oesShaderMode) {
            OesShaderMode.YUV_EXT_ES3 -> {
                val yuvParams = yuvToRgbParamsFor(colorConfig.inputColorStandard, colorConfig.inputColorRange)
                GLES30.glUniform3fv(oesYuvOffsetLoc, 1, yuvParams.offset, 0)
                GLES30.glUniform3fv(oesRowRLoc, 1, yuvParams.rowR, 0)
                GLES30.glUniform3fv(oesRowGLoc, 1, yuvParams.rowG, 0)
                GLES30.glUniform3fv(oesRowBLoc, 1, yuvParams.rowB, 0)
                GLES30.glUniform1i(oesToneMapModeLoc, resolveToneMapMode())
                drawEs3Quad()
            }
            OesShaderMode.OES_ES3 -> {
                GLES30.glUniform1i(oesToneMapModeLoc, resolveToneMapMode())
                drawEs3Quad()
            }
            OesShaderMode.OES_LEGACY -> {
                GLES30.glBindVertexArray(0)
                GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, quadVbo)
                GLES30.glEnableVertexAttribArray(oesPosAttr)
                GLES30.glVertexAttribPointer(oesPosAttr, 2, GLES30.GL_FLOAT, false, 16, 0)
                GLES30.glEnableVertexAttribArray(oesUvAttr)
                GLES30.glVertexAttribPointer(oesUvAttr, 2, GLES30.GL_FLOAT, false, 16, 8)
                GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
                GLES30.glDisableVertexAttribArray(oesPosAttr)
                GLES30.glDisableVertexAttribArray(oesUvAttr)
                GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
            }
        }

        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    /** Downsamples `source` into the 384x384 FBO and reads RGBA8 bytes into `destBuffer` for RIFE ONNX. */
    fun downsampleAndReadRgba(source: FboTarget, destBuffer: ByteBuffer) {
        val small = smallTarget ?: return
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, small.fbo)
        GLES30.glViewport(0, 0, small.width, small.height)
        GLES30.glUseProgram(resizeProgram)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, source.tex)
        GLES30.glUniform1i(resizeTexLoc, 0)
        GLES30.glUniform1i(resizeOutWLoc, small.width)
        GLES30.glUniform1i(resizeOutHLoc, small.height)
        GLES30.glUniform1i(resizeFlipYLoc, 0)

        drawEs3Quad()

        destBuffer.clear()
        GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 1)
        GLES30.glReadPixels(0, 0, small.width, small.height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, destBuffer)
        destBuffer.rewind()

        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    /** Uploads ONNX RIFE flow_uv (RGBA32F) and blend_mask (R32F) tensors to GPU textures. */
    fun uploadRifeFlowAndMask(flowUv: FloatBuffer, blendMask: FloatBuffer) {
        val g = RifeOnnxRunner.GRID_SIZE
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)

        flowUv.rewind()
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, flowUvTex)
        GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, g, g, GLES30.GL_RGBA, GLES30.GL_FLOAT, flowUv)

        blendMask.rewind()
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, maskTex)
        GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, g, g, GLES30.GL_RED, GLES30.GL_FLOAT, blendMask)

        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
    }

    /**
     * Performs full-resolution RIFE backward warp & blend.
     * If `targetFbo` is non-null (RIFE + FSR mode), writes to internal FBO without Y-flip.
     * If `targetFbo` is null (RIFE-only mode), renders directly to encoder EGLSurface (FBO 0) with Y-flip.
     */
    fun renderRifeWarpBlend(frame0: FboTarget, frame1: FboTarget, targetFbo: FboTarget?) {
        val fboId = targetFbo?.fbo ?: 0
        val outW = targetFbo?.width ?: outputWidth
        val outH = targetFbo?.height ?: outputHeight
        val flipY = if (targetFbo == null) 1 else 0

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboId)
        GLES30.glViewport(0, 0, outW, outH)
        GLES30.glUseProgram(rifeProgram)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, frame0.tex)
        GLES30.glUniform1i(rifeFrame0Loc, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, frame1.tex)
        GLES30.glUniform1i(rifeFrame1Loc, 1)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, flowUvTex)
        GLES30.glUniform1i(rifeFlowLoc, 2)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, maskTex)
        GLES30.glUniform1i(rifeMaskLoc, 3)

        GLES30.glUniform1i(rifeOutWLoc, outW)
        GLES30.glUniform1i(rifeOutHLoc, outH)
        GLES30.glUniform1i(rifeFlipYLoc, flipY)

        drawEs3Quad()
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    /** Runs AMD FSR 1.0 (Pass 1 EASU -> Pass 2 RCAS) and writes directly to encoder EGLSurface (FBO 0). */
    fun renderFsr1ToEncoderSurface(source: FboTarget) {
        val easuTarget = easuScratchTarget ?: return

        // Pass 1: EASU (source -> easuTarget)
        val inW = source.width.toFloat()
        val inH = source.height.toFloat()
        val outW = easuTarget.width.toFloat()
        val outH = easuTarget.height.toFloat()

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, easuTarget.fbo)
        GLES30.glViewport(0, 0, easuTarget.width, easuTarget.height)
        GLES30.glUseProgram(easuProgram)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, source.tex)
        GLES30.glUniform1i(easuInTexLoc, 0)
        GLES30.glUniform4f(
            easuCon0Loc,
            inW / outW,
            inH / outH,
            0.5f * (inW / outW) - 0.5f,
            0.5f * (inH / outH) - 0.5f
        )
        drawEs3Quad()

        // Pass 2: RCAS with Denoise (easuTarget -> Encoder EGLSurface FBO 0 with Y-flip)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, outputWidth, outputHeight)
        GLES30.glUseProgram(rcasProgram)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, easuTarget.tex)
        GLES30.glUniform1i(rcasInTexLoc, 0)
        GLES30.glUniform1f(rcasSharpLoc, sharpnessLinear)
        GLES30.glUniform1i(rcasOutHLoc, outputHeight)
        GLES30.glUniform1i(rcasFlipYLoc, 1)
        drawEs3Quad()
    }

    /** Blits an internal FBO directly to encoder EGLSurface (FBO 0) with Y-flip (used for RIFE-only keyframes). */
    fun renderBlitToEncoderSurface(source: FboTarget) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, outputWidth, outputHeight)
        GLES30.glUseProgram(resizeProgram)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, source.tex)
        GLES30.glUniform1i(resizeTexLoc, 0)
        GLES30.glUniform1i(resizeOutWLoc, outputWidth)
        GLES30.glUniform1i(resizeOutHLoc, outputHeight)
        GLES30.glUniform1i(resizeFlipYLoc, 1)
        drawEs3Quad()
    }

    /** Submits the currently rendered frame on FBO 0 to MediaCodec encoder with exact nanosecond PTS. */
    fun swapEncoderSurface(ptsMicros: Long) {
        EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, ptsMicros * 1000L)
        EGL14.eglSwapBuffers(eglDisplay, eglSurface)
    }

    private fun deleteFbo(target: FboTarget?) {
        if (target == null) return
        GLES30.glDeleteFramebuffers(1, intArrayOf(target.fbo), 0)
        GLES30.glDeleteTextures(1, intArrayOf(target.tex), 0)
    }

    override fun close() {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            try {
                EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
                deleteFbo(frame0Target)
                deleteFbo(frame1Target)
                deleteFbo(smallTarget)
                deleteFbo(warpedNativeTarget)
                deleteFbo(easuScratchTarget)
                if (flowUvTex != 0) GLES30.glDeleteTextures(1, intArrayOf(flowUvTex), 0)
                if (maskTex != 0) GLES30.glDeleteTextures(1, intArrayOf(maskTex), 0)
                GLES30.glDeleteTextures(1, intArrayOf(oesTextureId), 0)
                GLES30.glDeleteProgram(oesProgram)
                GLES30.glDeleteProgram(resizeProgram)
                GLES30.glDeleteProgram(rifeProgram)
                GLES30.glDeleteProgram(easuProgram)
                GLES30.glDeleteProgram(rcasProgram)
                GLES30.glDeleteVertexArrays(1, intArrayOf(es3Vao), 0)
                GLES30.glDeleteBuffers(1, intArrayOf(quadVbo), 0)
            } catch (_: Exception) {}

            try {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
                if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                EGL14.eglReleaseThread()
                EGL14.eglTerminate(eglDisplay)
            } catch (_: Exception) {}
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglContext = EGL14.EGL_NO_CONTEXT
        eglSurface = EGL14.EGL_NO_SURFACE
    }
}

