@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.flashingmotion.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.opengl.GLES20
import android.view.View
import androidx.annotation.RequiresApi
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram

/* GPU effects. One shader body is shared by the export (OpenGL) and the preview (AGSL, Android 13+). */

private const val UNIFORMS = """
uniform float3 uKey;
uniform float4 uKeyParams;
uniform float3 uBgColor;
uniform float4 uMask;
uniform float4 uMaskPos;
uniform float4 uFx;
uniform float4 uFx2;
uniform float4 uCurveM;
uniform float4 uCurveR;
uniform float4 uCurveG;
uniform float4 uCurveB;
uniform float4 uCurveEnd;
uniform float3 uH0;
uniform float3 uH1;
uniform float3 uH2;
uniform float3 uH3;
uniform float3 uH4;
uniform float3 uH5;
"""

private const val BODY = """
float luma(float3 c) { return dot(c, float3(0.2126, 0.7152, 0.0722)); }

float curve(float x, float4 p, float last) {
  float t = clamp(x, 0.0, 1.0) * 4.0;
  if (t < 1.0) return mix(p.x, p.y, t);
  if (t < 2.0) return mix(p.y, p.z, t - 1.0);
  if (t < 3.0) return mix(p.z, p.w, t - 2.0);
  return mix(p.w, last, t - 3.0);
}

float3 toHsv(float3 c) {
  float high = max(c.r, max(c.g, c.b));
  float low = min(c.r, min(c.g, c.b));
  float d = high - low;
  float h = 0.0;
  if (d > 0.00001) {
    if (high == c.r) h = mod((c.g - c.b) / d, 6.0);
    else if (high == c.g) h = (c.b - c.r) / d + 2.0;
    else h = (c.r - c.g) / d + 4.0;
  }
  return float3(h / 6.0, high > 0.0 ? d / high : 0.0, high);
}

float3 toRgb(float3 c) {
  float3 p = clamp(abs(mod(c.x * 6.0 + float3(0.0, 4.0, 2.0), 6.0) - 3.0) - 1.0, 0.0, 1.0);
  return c.z * mix(float3(1.0), p, c.y);
}

float band(float hue, float center) {
  float d = abs(hue - center);
  d = min(d, 1.0 - d);
  return clamp(1.0 - d * 6.0, 0.0, 1.0);
}

float3 applyHsl(float3 c) {
  float3 hsv = toHsv(c);
  float3 s = uH0 * band(hsv.x, 0.0) + uH1 * band(hsv.x, 0.1667) + uH2 * band(hsv.x, 0.3333)
      + uH3 * band(hsv.x, 0.5) + uH4 * band(hsv.x, 0.6667) + uH5 * band(hsv.x, 0.8333);
  float amount = clamp(hsv.y * 4.0, 0.0, 1.0);
  hsv.x = fract(hsv.x + s.x * 0.1667 * amount + 1.0);
  hsv.y = clamp(hsv.y * (1.0 + s.y * amount), 0.0, 1.0);
  hsv.z = clamp(hsv.z * (1.0 + s.z * 0.5 * amount), 0.0, 1.0);
  return toRgb(hsv);
}

float3 blurred(float2 uv) {
  float3 c = sampleMain(uv);
  if (uFx.y > 0.001) {
    float2 dir = uFx.z < 0.5 ? (uv - float2(0.5)) * 0.12 * uFx.y : float2(0.07 * uFx.y, 0.0);
    for (int i = 1; i < 10; i++) c += sampleMain(uv - dir * (float(i) / 9.0));
    c /= 10.0;
  }
  if (uFx.w > 0.001) {
    float2 off = float2(0.025 * uFx.w, 0.0);
    c.r = sampleMain(uv + off).r;
    c.b = sampleMain(uv - off).b;
  }
  return c;
}

float3 glow(float2 uv) {
  float3 sum = float3(0.0);
  for (int i = 0; i < 12; i++) {
    float a = float(i) * 0.5236;
    float2 d = float2(cos(a), sin(a) * uMaskPos.z);
    sum += max(sampleMain(uv + d * 0.012) - float3(0.5), float3(0.0));
    sum += max(sampleMain(uv + d * 0.03) - float3(0.5), float3(0.0));
  }
  return sum / 24.0 * 3.0 * uFx.x;
}

float3 blendLayer(float3 a, float3 b) {
  float mode = uFx2.y;
  if (mode < 1.5) return b;
  if (mode < 2.5) return a * b;
  if (mode < 3.5) return float3(1.0) - (float3(1.0) - a) * (float3(1.0) - b);
  if (mode < 4.5) return mix(2.0 * a * b, float3(1.0) - 2.0 * (float3(1.0) - a) * (float3(1.0) - b), step(float3(0.5), a));
  return min(a + b, float3(1.0));
}

float3 look(float2 uv) {
  float3 raw = blurred(uv);
  float keep = 1.0;
  if (uKeyParams.x > 0.5) {
    float ky = luma(uKey);
    float y = luma(raw);
    float2 kc = float2((uKey.b - ky) * 0.5389, (uKey.r - ky) * 0.635);
    float2 cc = float2((raw.b - y) * 0.5389, (raw.r - y) * 0.635);
    float d = length(kc) < 0.08 ? distance(raw, uKey) : distance(cc, kc);
    keep = smoothstep(uKeyParams.y, uKeyParams.y + uKeyParams.z + 0.001, d);
  }
  float3 c = raw;
  if (uFx.x > 0.001) c = min(c + glow(uv), float3(1.0));
  if (uFx2.w > 0.5) c = applyHsl(c);
  c = float3(curve(c.r, uCurveM, uCurveEnd.x), curve(c.g, uCurveM, uCurveEnd.x), curve(c.b, uCurveM, uCurveEnd.x));
  c = float3(curve(c.r, uCurveR, uCurveEnd.y), curve(c.g, uCurveG, uCurveEnd.z), curve(c.b, uCurveB, uCurveEnd.w));
  if (uFx2.y > 0.5) c = mix(c, blendLayer(c, sampleBlend(uv)), uFx2.z);

  if (uMask.x > 0.5) {
    float aspect = uMaskPos.z;
    float2 p = (uv - uMaskPos.xy) * float2(aspect, 1.0) / min(aspect, 1.0);
    float d;
    if (uMask.x < 1.5) d = length(p) - uMask.y * 0.5;
    else if (uMask.x < 2.5) d = max(abs(p.x), abs(p.y)) - uMask.y * 0.5;
    else if (uMask.x < 3.5) d = uv.y - uMaskPos.y;
    else d = abs(uv.y - uMaskPos.y) - uMask.y * 0.5;
    float inside = 1.0 - smoothstep(-uMask.z - 0.001, uMask.z + 0.001, d);
    if (uMask.w > 0.5) inside = 1.0 - inside;
    keep *= inside;
  }
  if (keep < 0.999) {
    float3 back = uKeyParams.w > 0.5 ? sampleBg(uv) : uBgColor;
    c = mix(back, c, keep);
  }
  if (uFx2.x > 0.001) c *= 1.0 - uFx2.x * smoothstep(0.25, 0.75, length(uv - float2(0.5)));
  return c;
}
"""

private const val VERTEX = """
attribute vec4 aFramePosition;
varying vec2 vTex;
void main() {
  gl_Position = aFramePosition;
  vTex = aFramePosition.xy * 0.5 + 0.5;
}
"""

private const val GL_HEAD = """
precision mediump float;
#define float2 vec2
#define float3 vec3
#define float4 vec4
uniform sampler2D uTexSampler;
uniform sampler2D uBgSampler;
uniform sampler2D uBlendSampler;
varying vec2 vTex;
vec3 sampleMain(vec2 uv) { return texture2D(uTexSampler, vec2(uv.x, 1.0 - uv.y)).rgb; }
vec3 sampleBg(vec2 uv) { return texture2D(uBgSampler, uv).rgb; }
vec3 sampleBlend(vec2 uv) { return texture2D(uBlendSampler, uv).rgb; }
"""

private const val GL_MAIN = """
void main() {
  gl_FragColor = vec4(look(vec2(vTex.x, 1.0 - vTex.y)), 1.0);
}
"""

private const val AGSL_HEAD = """
uniform shader content;
uniform shader uBg;
uniform shader uBlend;
uniform float2 uSize;
uniform float2 uOrigin;
float3 sampleMain(float2 uv) { return content.eval(clamp(uv, 0.0, 1.0) * uSize - uOrigin).rgb; }
float3 sampleBg(float2 uv) { return uBg.eval(uv * uSize).rgb; }
float3 sampleBlend(float2 uv) { return uBlend.eval(uv * uSize).rgb; }
"""

private const val AGSL_MAIN = """
half4 main(float2 coord) {
  return half4(half3(look((coord + uOrigin) / uSize)), 1.0);
}
"""

private fun rgb(color: Int) = floatArrayOf(Color.red(color) / 255f, Color.green(color) / 255f, Color.blue(color) / 255f)

/** Uniform values shared by both back ends. */
private fun uniforms(look: Look, width: Int, height: Int, hasBg: Boolean, hasBlend: Boolean): Map<String, FloatArray> {
    fun flag(b: Boolean) = if (b) 1f else 0f
    val c = look.curves
    val h = look.hsl
    val map = linkedMapOf(
        "uKey" to rgb(look.keyColor),
        "uKeyParams" to floatArrayOf(flag(look.chroma), look.similarity, look.smoothness, flag(hasBg)),
        "uBgColor" to rgb(look.backColor),
        "uMask" to floatArrayOf(look.mask.ordinal.toFloat(), look.maskSize, look.maskFeather, flag(look.maskInvert)),
        "uMaskPos" to floatArrayOf(look.maskX, look.maskY, width.toFloat() / height, 0f),
        "uFx" to floatArrayOf(look.glow, look.blur, flag(look.blurSideways), look.split),
        "uFx2" to floatArrayOf(
            look.vignette, if (hasBlend) look.blend.ordinal.toFloat() else 0f, look.blendAmount, flag(h.any { it != 0f })
        ),
        "uCurveM" to floatArrayOf(c[0], c[1], c[2], c[3]),
        "uCurveR" to floatArrayOf(c[5], c[6], c[7], c[8]),
        "uCurveG" to floatArrayOf(c[10], c[11], c[12], c[13]),
        "uCurveB" to floatArrayOf(c[15], c[16], c[17], c[18]),
        "uCurveEnd" to floatArrayOf(c[4], c[9], c[14], c[19])
    )
    for (i in 0..5) map["uH$i"] = floatArrayOf(h[i * 3], h[i * 3 + 1], h[i * 3 + 2])
    return map
}

private fun blank(): Bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLACK) }

/** The picture scaled and centre-cropped to fill the frame. */
private fun fill(context: Context, uri: String?, width: Int, height: Int): Bitmap? {
    val source = uri?.let { loadImage(context, it) } ?: return null
    val result = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val k = maxOf(width.toFloat() / source.width, height.toFloat() / source.height)
    val matrix = Matrix().apply {
        postScale(k, k)
        postTranslate((width - source.width * k) / 2f, (height - source.height * k) / 2f)
    }
    android.graphics.Canvas(result).drawBitmap(source, matrix, android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
    return result
}

class LookEffect(private val context: Context, private val look: Look) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        LookProgram(this.context, look, useHdr)
}

private class LookProgram(private val context: Context, private val look: Look, useHdr: Boolean) :
    BaseGlShaderProgram(useHdr, 1) {
    private val program: GlProgram
    private var width = 0
    private var height = 0
    private var bgTexture = 0
    private var blendTexture = 0
    private var hasBg = false
    private var hasBlend = false

    init {
        try {
            program = GlProgram(VERTEX, GL_HEAD + UNIFORMS + BODY + GL_MAIN)
            program.setBufferAttribute(
                "aFramePosition", GlUtil.getNormalizedCoordinateBounds(), GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE
            )
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e)
        }
    }

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        width = inputWidth
        height = inputHeight
        try {
            // Textures sample row 0 at uv.y = 0, which is the top of the picture here.
            val bg = fill(context, look.backImage, inputWidth, inputHeight)
            val blend = if (look.blend != Blend.NONE) fill(context, look.blendImage, inputWidth, inputHeight) else null
            hasBg = bg != null
            hasBlend = blend != null
            if (bgTexture == 0) bgTexture = GlUtil.createTexture(bg ?: blank())
            if (blendTexture == 0) blendTexture = GlUtil.createTexture(blend ?: blank())
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e)
        }
        return Size(inputWidth, inputHeight)
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            program.use()
            program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
            program.setSamplerTexIdUniform("uBgSampler", bgTexture, 1)
            program.setSamplerTexIdUniform("uBlendSampler", blendTexture, 2)
            for ((name, value) in uniforms(look, width, height, hasBg, hasBlend)) program.setFloatsUniform(name, value)
            program.bindAttributesAndUniforms()
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GlUtil.checkGlError()
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e, presentationTimeUs)
        }
    }

    override fun release() {
        super.release()
        try {
            program.delete()
            if (bgTexture != 0) GlUtil.deleteTexture(bgTexture)
            if (blendTexture != 0) GlUtil.deleteTexture(blendTexture)
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e)
        }
    }
}

/** Applies the same look to the preview surface. */
@RequiresApi(33)
class LookPreview(private val context: Context) {
    private val shader: RuntimeShader? =
        runCatching { RuntimeShader(AGSL_HEAD + UNIFORMS + BODY + AGSL_MAIN) }.getOrNull()
    private var cache: Pair<String, Pair<Bitmap, Bitmap>>? = null

    /** False when this phone could not compile the preview shader. */
    val ready: Boolean get() = shader != null

    /** [frame] is the visible preview; [surface] may be larger than it and cropped. */
    fun apply(surface: View, frame: View, look: Look?) {
        val s = shader
        if (s == null || look == null || !look.active || frame.width == 0 || frame.height == 0) {
            surface.setRenderEffect(null)
            return
        }
        val w = frame.width
        val h = frame.height
        val key = "${look.backImage}|${look.blendImage}|${look.blend}|$w|$h"
        var images = cache?.takeIf { it.first == key }?.second
        if (images == null) {
            images = (fill(context, look.backImage, w, h) ?: blank()) to
                ((if (look.blend != Blend.NONE) fill(context, look.blendImage, w, h) else null) ?: blank())
            cache = key to images
        }
        s.setInputShader("uBg", BitmapShader(images.first, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP))
        s.setInputShader("uBlend", BitmapShader(images.second, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP))
        s.setFloatUniform("uSize", w.toFloat(), h.toFloat())
        s.setFloatUniform("uOrigin", surface.left.toFloat(), surface.top.toFloat())
        val values = uniforms(look, w, h, look.backImage != null, look.blend != Blend.NONE && look.blendImage != null)
        for ((name, value) in values) s.setFloatUniform(name, value)
        surface.setRenderEffect(RenderEffect.createRuntimeShaderEffect(s, "content"))
    }
}
