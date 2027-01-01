package com.graden.editor

/**
 * How a picture mixes with what is under it (the lanes below, as composited so far); on an adjustment
 * layer, how its effected composition mixes with the composition under the layer. The list and its families are
 * AbsentMotion's Opacity panel (without its Mask modes), and the maths are the standard ones (W3C Compositing and
 * Blending for the modes Android has; AbsentMotion's own formulas for the rest). The export runs every formula in
 * [GLSL]; the preview has Android draw each lane with its mode, and the nine modes Android has no mode for are
 * drawn with the nearest one there (see [android]), so only the export is exact for those. Mixed on the picture's
 * display values, as phone editors do.
 */
object Blend {
    const val NORMAL = 0
    const val DARKEN = 1
    const val MULTIPLY = 2
    const val COLOR_BURN = 3
    const val LIGHTEN = 4
    const val SCREEN = 5
    const val COLOR_DODGE = 6
    const val ADD = 7
    const val OVERLAY = 8
    const val SOFT_LIGHT = 9
    const val HARD_LIGHT = 10
    const val DIFFERENCE = 11
    const val EXCLUSION = 12
    const val HUE = 13
    const val SATURATION = 14
    const val COLOR = 15
    const val LUMINOSITY = 16
    // AbsentMotion's extra modes, after the ones Android has, so saved projects keep their numbers.
    const val DARKER_COLOR = 17
    const val LINEAR_BURN = 18
    const val LIGHTER_COLOR = 19
    const val SOFT_OVERLAY = 20
    const val VIVID_LIGHT = 21
    const val LINEAR_LIGHT = 22
    const val PIN_LIGHT = 23
    const val SUBTRACT = 24
    const val DIVIDE = 25
    const val COUNT = 26

    val NAMES = listOf(
        "Normal", "Darken", "Multiply", "Color Burn", "Lighten", "Screen", "Color Dodge", "Linear Dodge",
        "Overlay", "Soft Light", "Hard Light", "Difference", "Exclusion", "Hue", "Saturation", "Color", "Luminance",
        "Darker Color", "Linear Burn", "Lighter Color", "Soft Overlay", "Vivid Light", "Linear Light", "Pin Light",
        "Subtract", "Divide",
    )

    /** The modes in AbsentMotion's families, in its order. */
    val FAMILIES: List<Pair<String, List<Int>>> = listOf(
        "Normal" to listOf(NORMAL),
        "Darken" to listOf(MULTIPLY, DARKEN, DARKER_COLOR, COLOR_BURN, LINEAR_BURN),
        "Lighten" to listOf(SCREEN, LIGHTEN, LIGHTER_COLOR, COLOR_DODGE, ADD),
        "Contrast" to listOf(OVERLAY, SOFT_LIGHT, HARD_LIGHT, SOFT_OVERLAY, VIVID_LIGHT, LINEAR_LIGHT, PIN_LIGHT),
        "Difference" to listOf(DIFFERENCE, EXCLUSION, SUBTRACT, DIVIDE),
        "Color" to listOf(HUE, SATURATION, COLOR, LUMINOSITY),
    )

    val HINTS = listOf(
        "The picture on top, as it is",
        "Keeps the darker of the two",
        "Darkens; white disappears. Shadows, textures, ink",
        "Deep, contrasty darkening",
        "Keeps the lighter of the two",
        "Lightens; black disappears. Light leaks, flares, fire, sparks",
        "Bright, glowing lightening",
        "Adds the light together. Glows, neon",
        "Lights lighter, darks darker. Grain, texture",
        "A gentle Overlay",
        "A strong Overlay, led by the picture on top",
        "Takes one from the other. Inverts where bright",
        "A softer Difference",
        "Its hue on what is below",
        "Its saturation on what is below",
        "Its colour on what is below's brightness",
        "Its brightness on what is below's colour",
        "Keeps whichever whole colour is darker",
        "Darkens hard; mid grey goes black",
        "Keeps whichever whole colour is lighter",
        "Halfway to Overlay; very gentle",
        "Burns the darks, dodges the lights; strong",
        "Linear Burn below mid grey, Linear Dodge above",
        "Replaces where it is much darker or lighter",
        "Takes its colour away from what is below",
        "Divides what is below by its colour; brightens",
    )

    fun name(m: Int) = NAMES.getOrElse(m) { "Normal" }

    /**
     * Android's own mode for [m], which the preview draws the lane with; null for normal drawing. Android has no
     * Darker Color, Linear Burn, Lighter Color, Soft Overlay, Vivid Light, Linear Light, Pin Light, Subtract or
     * Divide (and no custom blender to make one with), so those preview as the nearest mode Android has; the
     * export's [GLSL] runs their real formulas.
     */
    fun android(m: Int): android.graphics.BlendMode? = when (m) {
        DARKEN -> android.graphics.BlendMode.DARKEN
        MULTIPLY -> android.graphics.BlendMode.MULTIPLY
        COLOR_BURN -> android.graphics.BlendMode.COLOR_BURN
        LIGHTEN -> android.graphics.BlendMode.LIGHTEN
        SCREEN -> android.graphics.BlendMode.SCREEN
        COLOR_DODGE -> android.graphics.BlendMode.COLOR_DODGE
        ADD -> android.graphics.BlendMode.PLUS
        OVERLAY -> android.graphics.BlendMode.OVERLAY
        SOFT_LIGHT -> android.graphics.BlendMode.SOFT_LIGHT
        HARD_LIGHT -> android.graphics.BlendMode.HARD_LIGHT
        DIFFERENCE -> android.graphics.BlendMode.DIFFERENCE
        EXCLUSION -> android.graphics.BlendMode.EXCLUSION
        HUE -> android.graphics.BlendMode.HUE
        SATURATION -> android.graphics.BlendMode.SATURATION
        COLOR -> android.graphics.BlendMode.COLOR
        LUMINOSITY -> android.graphics.BlendMode.LUMINOSITY
        DARKER_COLOR -> android.graphics.BlendMode.DARKEN
        LINEAR_BURN -> android.graphics.BlendMode.COLOR_BURN
        LIGHTER_COLOR -> android.graphics.BlendMode.LIGHTEN
        SOFT_OVERLAY -> android.graphics.BlendMode.SOFT_LIGHT
        VIVID_LIGHT -> android.graphics.BlendMode.HARD_LIGHT
        LINEAR_LIGHT -> android.graphics.BlendMode.HARD_LIGHT
        PIN_LIGHT -> android.graphics.BlendMode.SOFT_LIGHT
        SUBTRACT -> android.graphics.BlendMode.DIFFERENCE
        DIVIDE -> android.graphics.BlendMode.COLOR_DODGE
        else -> null
    }

    /** The same for Compose drawing (the mode tiles). */
    fun compose(m: Int): androidx.compose.ui.graphics.BlendMode = when (m) {
        DARKEN -> androidx.compose.ui.graphics.BlendMode.Darken
        MULTIPLY -> androidx.compose.ui.graphics.BlendMode.Multiply
        COLOR_BURN -> androidx.compose.ui.graphics.BlendMode.ColorBurn
        LIGHTEN -> androidx.compose.ui.graphics.BlendMode.Lighten
        SCREEN -> androidx.compose.ui.graphics.BlendMode.Screen
        COLOR_DODGE -> androidx.compose.ui.graphics.BlendMode.ColorDodge
        ADD -> androidx.compose.ui.graphics.BlendMode.Plus
        OVERLAY -> androidx.compose.ui.graphics.BlendMode.Overlay
        SOFT_LIGHT -> androidx.compose.ui.graphics.BlendMode.Softlight
        HARD_LIGHT -> androidx.compose.ui.graphics.BlendMode.Hardlight
        DIFFERENCE -> androidx.compose.ui.graphics.BlendMode.Difference
        EXCLUSION -> androidx.compose.ui.graphics.BlendMode.Exclusion
        HUE -> androidx.compose.ui.graphics.BlendMode.Hue
        SATURATION -> androidx.compose.ui.graphics.BlendMode.Saturation
        COLOR -> androidx.compose.ui.graphics.BlendMode.Color
        LUMINOSITY -> androidx.compose.ui.graphics.BlendMode.Luminosity
        DARKER_COLOR -> androidx.compose.ui.graphics.BlendMode.Darken
        LINEAR_BURN -> androidx.compose.ui.graphics.BlendMode.ColorBurn
        LIGHTER_COLOR -> androidx.compose.ui.graphics.BlendMode.Lighten
        SOFT_OVERLAY -> androidx.compose.ui.graphics.BlendMode.Softlight
        VIVID_LIGHT -> androidx.compose.ui.graphics.BlendMode.Hardlight
        LINEAR_LIGHT -> androidx.compose.ui.graphics.BlendMode.Hardlight
        PIN_LIGHT -> androidx.compose.ui.graphics.BlendMode.Softlight
        SUBTRACT -> androidx.compose.ui.graphics.BlendMode.Difference
        DIVIDE -> androidx.compose.ui.graphics.BlendMode.ColorDodge
        else -> androidx.compose.ui.graphics.BlendMode.SrcOver
    }

    /**
     * The export's blend pass: [uBack] is everything under the picture (opaque), [uLayer] the picture alone,
     * premultiplied, on transparent. Out: the two mixed by mode [uMode], as W3C Compositing and Blending defines it for
     * an opaque backdrop: (1 - as)·Cb + as·B(Cb, Cs); Add is Cb + premultiplied Cs.
     */
    const val GLSL = """
precision highp float;
varying vec2 vUv;
uniform sampler2D uBack;
uniform sampler2D uLayer;
uniform int uMode;
uniform float uAlphaScale;

float lumOf(vec3 c) { return dot(c, vec3(0.3, 0.59, 0.11)); }
vec3 clipColor(vec3 c) {
    float l = lumOf(c);
    float n = min(min(c.r, c.g), c.b);
    float x = max(max(c.r, c.g), c.b);
    if (n < 0.0) c = l + (c - l) * l / max(l - n, 1e-6);
    if (x > 1.0) c = l + (c - l) * (1.0 - l) / max(x - l, 1e-6);
    return c;
}
vec3 setLum(vec3 c, float l) { return clipColor(c + (l - lumOf(c))); }
float satOf(vec3 c) { return max(max(c.r, c.g), c.b) - min(min(c.r, c.g), c.b); }
vec3 setSat(vec3 c, float s) {
    float mx = max(max(c.r, c.g), c.b);
    float mn = min(min(c.r, c.g), c.b);
    return mx > mn ? (c - mn) * s / (mx - mn) : vec3(0.0);
}
vec3 multiplyB(vec3 b, vec3 s) { return b * s; }
vec3 screenB(vec3 b, vec3 s) { return b + s - b * s; }
float hard1(float b, float s) { return s <= 0.5 ? b * 2.0 * s : b + (2.0 * s - 1.0) - b * (2.0 * s - 1.0); }
vec3 hardLight(vec3 b, vec3 s) { return vec3(hard1(b.r, s.r), hard1(b.g, s.g), hard1(b.b, s.b)); }
float dodge1(float b, float s) { return b <= 0.0 ? 0.0 : (s >= 1.0 ? 1.0 : min(1.0, b / (1.0 - s))); }
float burn1(float b, float s) { return b >= 1.0 ? 1.0 : (s <= 0.0 ? 0.0 : 1.0 - min(1.0, (1.0 - b) / s)); }
float soft1(float b, float s) {
    if (s <= 0.5) return b - (1.0 - 2.0 * s) * b * (1.0 - b);
    float d = b <= 0.25 ? ((16.0 * b - 12.0) * b + 4.0) * b : sqrt(b);
    return b + (2.0 * s - 1.0) * (d - b);
}
float vivid1(float b, float s) {
    return s <= 0.5 ? (b >= 1.0 ? 1.0 : 1.0 - min(1.0, (1.0 - b) / max(2.0 * s, 1e-6)))
                    : (b <= 0.0 ? 0.0 : min(1.0, b / max(2.0 - 2.0 * s, 1e-6)));
}
float pin1(float b, float s) { return s <= 0.5 ? min(b, 2.0 * s) : max(b, 2.0 * s - 1.0); }
vec3 blendOf(int m, vec3 b, vec3 s) {
    if (m == 1) return min(b, s);
    if (m == 2) return b * s;
    if (m == 3) return vec3(burn1(b.r, s.r), burn1(b.g, s.g), burn1(b.b, s.b));
    if (m == 4) return max(b, s);
    if (m == 5) return screenB(b, s);
    if (m == 6) return vec3(dodge1(b.r, s.r), dodge1(b.g, s.g), dodge1(b.b, s.b));
    if (m == 8) return hardLight(s, b);
    if (m == 9) return vec3(soft1(b.r, s.r), soft1(b.g, s.g), soft1(b.b, s.b));
    if (m == 10) return hardLight(b, s);
    if (m == 11) return abs(b - s);
    if (m == 12) return b + s - 2.0 * b * s;
    if (m == 13) return setLum(setSat(s, satOf(b)), lumOf(b));
    if (m == 14) return setLum(setSat(b, satOf(s)), lumOf(b));
    if (m == 15) return setLum(s, lumOf(b));
    if (m == 16) return setLum(b, lumOf(s));
    if (m == 17) return lumOf(s) < lumOf(b) ? s : b;
    if (m == 18) return s + b - 1.0;
    if (m == 19) return lumOf(s) > lumOf(b) ? s : b;
    if (m == 20) return 0.5 * (b + hardLight(s, b));
    if (m == 21) return vec3(vivid1(b.r, s.r), vivid1(b.g, s.g), vivid1(b.b, s.b));
    if (m == 22) return b + 2.0 * s - 1.0;
    if (m == 23) return vec3(pin1(b.r, s.r), pin1(b.g, s.g), pin1(b.b, s.b));
    if (m == 24) return b - s;
    if (m == 25) return b / max(s, 1e-6);
    return s;
}
void main() {
    vec3 b = clamp(texture2D(uBack, vUv).rgb, 0.0, 1.0);
    vec4 l = texture2D(uLayer, vUv) * uAlphaScale;
    float a = clamp(l.a, 0.0, 1.0);
    if (a <= 0.0) { gl_FragColor = vec4(b, 1.0); return; }
    vec3 o;
    if (uMode == 7) o = min(b + l.rgb, 1.0);
    else {
        vec3 s = clamp(l.rgb / a, 0.0, 1.0);
        o = (1.0 - a) * b + a * clamp(blendOf(uMode, b, s), 0.0, 1.0);
    }
    gl_FragColor = vec4(o, 1.0);
}
"""
}
