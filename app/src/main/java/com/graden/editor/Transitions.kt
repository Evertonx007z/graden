package com.graden.editor

import androidx.compose.ui.graphics.Color
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.sin

/** A transition or animation placed on a clip: which one, and how long it lasts. */
data class Fx(
    val type: String,
    val durationUs: Long,
    /** For a transition: whether the sound crossfades across it too, or cuts at the edit. */
    val crossfade: Boolean = true,
)

/** One audio crossfade, as Premiere's Audio Transitions ▸ Crossfade: just a name; the curve is [audioTransitionGains]. */
class AudioTransition(val id: String, val name: String)

/**
 * The audio transitions a cut on an audio lane can carry, in the order Premiere lists them. They live in the same
 * [Clip.transition] as a picture transition (the cut into the clip), told apart by their type: [Fx.isAudioTransition].
 */
object AudioTransitions {
    val all: List<AudioTransition> = listOf(
        AudioTransition("constant_power", "Constant Power"),
        AudioTransition("constant_gain", "Constant Gain"),
        AudioTransition("exponential_fade", "Exponential Fade"),
    )
    val byId: Map<String, AudioTransition> = all.associateBy { it.id }
}

/** Whether this transition is one of the [AudioTransitions] (on an audio lane), not a picture transition. */
val Fx.isAudioTransition: Boolean get() = type in AudioTransitions.byId

/**
 * The gains of an audio transition at progress [p] (0..1 across it), leaving clip first, arriving second.
 * Constant Power keeps the summed power steady (cos/sin, both ≈0.7071 at the middle), Constant Gain the summed
 * amplitude (a straight swap), and Exponential Fade swaps on a cubic: the arriving clip is most of the way up
 * early, the leaving one most of the way down.
 */
fun audioTransitionGains(type: String, p: Float): Pair<Float, Float> {
    val q = p.coerceIn(0f, 1f)
    return when (type) {
        "constant_gain" -> (1f - q) to q
        "exponential_fade" -> (1f - q).pow(3) to (1f - (1f - q).pow(3))
        else -> cos(q * (Math.PI / 2).toFloat()) to sin(q * (Math.PI / 2).toFloat())
    }
}

/**
 * How one picture is shown at an instant of a transition. Offsets are fractions of the frame
 * (1 = one full frame width or height); the clip rectangle is in fractions too. [circle], when
 * not negative, clips to a centred circle instead: 1 just covers the whole frame.
 */
class Look {
    var alpha = 1f
    var tx = 0f
    var ty = 0f
    var sx = 1f
    var sy = 1f
    var rot = 0f
    var left = 0f
    var top = 0f
    var right = 1f
    var bottom = 1f
    var circle = -1f
    var z = 0f

    var scale: Float
        get() = sx
        set(v) {
            sx = v
            sy = v
        }

    val clipped: Boolean get() = circle >= 0f || left > 0f || top > 0f || right < 1f || bottom < 1f
}

/**
 * One transition. [out] shapes the picture that is leaving and [into] the one arriving, for
 * progress 0..1 across the transition. The same two halves serve as a clip's closing and opening
 * animation. [backdrop] is a colour shown behind both (for dips); [outOnTop] puts the leaving
 * picture in front, for transitions where it is the one that shrinks or opens away.
 */
class Transition(
    val id: String,
    val name: String,
    val group: String,
    val backdrop: Color? = null,
    val outOnTop: Boolean = false,
    val out: Look.(Float) -> Unit = {},
    val into: Look.(Float) -> Unit,
)

/**
 * Every transition here is made only of moving, scaling, turning, fading and masking whole
 * pictures, which the preview can do live on any phone. Effects that need to rework the pixels
 * themselves (blur, glitch, light leaks, distortion) are not in this list.
 */
object Transitions {
    /** Cubic in-out: starts gently, moves decisively, settles gently. */
    private fun ease(p: Float) = if (p < 0.5f) 4f * p * p * p else 1f - (-2f * p + 2f).pow(3) / 2f
    private fun easeOut(p: Float) = 1f - (1f - p).pow(3)
    private fun overshoot(p: Float): Float {
        val q = p - 1f
        return q * q * (2.7f * q + 1.7f) + 1f
    }
    private fun bounce(p: Float): Float = when {
        p < 0.3636f -> 7.5625f * p * p
        p < 0.7273f -> 7.5625f * (p - 0.5455f).pow(2) + 0.75f
        p < 0.9091f -> 7.5625f * (p - 0.8182f).pow(2) + 0.9375f
        else -> 7.5625f * (p - 0.9545f).pow(2) + 0.984375f
    }

    // The picture underneath sinks back a little and dims as the new one slides over it, which gives the move depth.
    private fun slide(id: String, name: String, dx: Float, dy: Float) = Transition(id, name, "Slide",
        out = { p -> alpha = 1f - 0.45f * ease(p); scale = 1f - 0.06f * ease(p) },
        into = { p -> tx = dx * (1f - ease(p)); ty = dy * (1f - ease(p)) })

    private fun push(id: String, name: String, dx: Float, dy: Float) = Transition(id, name, "Slide",
        out = { p -> tx = -dx * ease(p); ty = -dy * ease(p) }, into = { p -> tx = dx * (1f - ease(p)); ty = dy * (1f - ease(p)) })

    private fun wipe(id: String, name: String, edge: Look.(Float) -> Unit) = Transition(id, name, "Wipe", into = { p -> edge(ease(p)) })

    /** Old TV switching off: the picture flattens to a line, then the line closes. [q]: 0 whole, 1 gone. */
    private fun Look.tv(q: Float) {
        sy = (1f - q / 0.6f).coerceAtLeast(0.006f)
        sx = (1f - (q - 0.6f) / 0.4f).coerceIn(0.001f, 1f)
    }
    /** A sideways jump that changes in steps, not smoothly. */
    private fun jolt(p: Float) = sin(floor(p * 14f) * 12.9898f) * 0.15f

    val all: List<Transition> = listOf(
        // Basic
        Transition("fade", "Fade", "Basic", out = { p -> alpha = 1f - ease(p) }, into = { p -> alpha = ease(p) }),
        Transition("dip_black", "Fade to black", "Basic", backdrop = Color.Black,
            out = { p -> alpha = (1f - 2f * p).coerceIn(0f, 1f) }, into = { p -> alpha = (2f * p - 1f).coerceIn(0f, 1f) }),
        Transition("dip_white", "Fade to white", "Basic", backdrop = Color.White,
            out = { p -> alpha = (1f - 2f * p).coerceIn(0f, 1f) }, into = { p -> alpha = (2f * p - 1f).coerceIn(0f, 1f) }),
        Transition("soft_zoom", "Soft zoom", "Basic",
            out = { p -> alpha = 1f - ease(p); scale = 1f + 0.08f * ease(p) }, into = { p -> alpha = ease(p); scale = 1.08f - 0.08f * ease(p) }),

        // Slide: the new picture moves in over the old one, or pushes it out
        slide("slide_left", "Slide left", 1f, 0f),
        slide("slide_right", "Slide right", -1f, 0f),
        slide("slide_up", "Slide up", 0f, 1f),
        slide("slide_down", "Slide down", 0f, -1f),
        push("push_left", "Push left", 1f, 0f),
        push("push_right", "Push right", -1f, 0f),
        push("push_up", "Push up", 0f, 1f),
        push("push_down", "Push down", 0f, -1f),
        slide("corner_tl", "From top left", -1f, -1f),
        slide("corner_tr", "From top right", 1f, -1f),
        slide("corner_bl", "From bottom left", -1f, 1f),
        slide("corner_br", "From bottom right", 1f, 1f),

        // Wipe: the new picture is uncovered along an edge or from the middle
        wipe("wipe_right", "Wipe right") { e -> right = e },
        wipe("wipe_left", "Wipe left") { e -> left = 1f - e },
        wipe("wipe_down", "Wipe down") { e -> bottom = e },
        wipe("wipe_up", "Wipe up") { e -> top = 1f - e },
        wipe("split_h", "Open sideways") { e -> left = 0.5f - e / 2; right = 0.5f + e / 2 },
        wipe("split_v", "Open up and down") { e -> top = 0.5f - e / 2; bottom = 0.5f + e / 2 },
        wipe("box_open", "Box open") { e -> left = 0.5f - e / 2; right = 0.5f + e / 2; top = 0.5f - e / 2; bottom = 0.5f + e / 2 },
        Transition("box_close", "Box close", "Wipe", outOnTop = true,
            out = { p -> val e = ease(p); left = e / 2; right = 1f - e / 2; top = e / 2; bottom = 1f - e / 2 }, into = {}),
        Transition("iris_open", "Circle open", "Wipe", into = { p -> circle = ease(p) }),
        Transition("iris_close", "Circle close", "Wipe", outOnTop = true, out = { p -> circle = 1f - ease(p) }, into = {}),
        Transition("curtain_close", "Close sideways", "Wipe", outOnTop = true,
            out = { p -> val e = ease(p); left = e / 2; right = 1f - e / 2 }, into = {}),

        // Zoom
        Transition("zoom_in", "Zoom in", "Zoom",
            out = { p -> scale = 1f + 0.7f * ease(p); alpha = 1f - ease(p) }, into = { p -> scale = 0.7f + 0.3f * ease(p); alpha = ease(p) }),
        Transition("zoom_out", "Zoom out", "Zoom",
            out = { p -> scale = 1f - 0.3f * ease(p); alpha = 1f - ease(p) }, into = { p -> scale = 1.6f - 0.6f * ease(p); alpha = ease(p) }),
        Transition("pull_in", "Grow in", "Zoom", into = { p -> scale = easeOut(p).coerceAtLeast(0.001f) }),
        Transition("pull_out", "Shrink away", "Zoom", outOnTop = true, out = { p -> scale = (1f - ease(p)).coerceAtLeast(0.001f) }, into = {}),
        Transition("pop", "Pop", "Zoom", out = { p -> alpha = 1f - ease(p) },
            into = { p -> scale = overshoot(p).coerceAtLeast(0.001f); alpha = (p * 3f).coerceAtMost(1f) }),
        Transition("stack", "Stack", "Zoom",
            out = { p -> scale = 1f - 0.15f * ease(p); alpha = 1f - 0.5f * ease(p) }, into = { p -> ty = 1f - easeOut(p) }),

        // Spin and flip
        Transition("spin_cw", "Spin right", "Spin",
            out = { p -> rot = 120f * ease(p); scale = 1f - 0.4f * ease(p); alpha = 1f - ease(p) },
            into = { p -> rot = -120f * (1f - ease(p)); scale = 0.6f + 0.4f * ease(p); alpha = ease(p) }),
        Transition("spin_ccw", "Spin left", "Spin",
            out = { p -> rot = -120f * ease(p); scale = 1f - 0.4f * ease(p); alpha = 1f - ease(p) },
            into = { p -> rot = 120f * (1f - ease(p)); scale = 0.6f + 0.4f * ease(p); alpha = ease(p) }),
        Transition("whirl", "Whirl", "Spin",
            out = { p -> rot = 360f * ease(p); scale = (1f - ease(p)).coerceAtLeast(0.001f) },
            into = { p -> rot = -360f * (1f - ease(p)); scale = ease(p).coerceAtLeast(0.001f) }, outOnTop = false),
        Transition("flip_h", "Flip sideways", "Spin",
            out = { p -> sx = (1f - 2f * p).coerceAtLeast(0.001f); alpha = if (p < 0.5f) 1f else 0f },
            into = { p -> sx = (2f * p - 1f).coerceAtLeast(0.001f); alpha = if (p < 0.5f) 0f else 1f }),
        Transition("flip_v", "Flip over", "Spin",
            out = { p -> sy = (1f - 2f * p).coerceAtLeast(0.001f); alpha = if (p < 0.5f) 1f else 0f },
            into = { p -> sy = (2f * p - 1f).coerceAtLeast(0.001f); alpha = if (p < 0.5f) 0f else 1f }),
        Transition("swing", "Swing in", "Spin", out = { p -> alpha = 1f - 0.4f * ease(p) },
            into = { p -> rot = -18f * (1f - easeOut(p)); tx = 1f - easeOut(p) }),

        // Motion
        Transition("drop", "Drop", "Motion", into = { p -> ty = -(1f - bounce(p)) }),
        Transition("rise", "Rise", "Motion", out = { p -> ty = -0.2f * ease(p); alpha = 1f - ease(p) }, into = { p -> ty = 1f - easeOut(p) }),
        Transition("bounce_in", "Bounce in", "Motion", into = { p -> tx = 1f - bounce(p) }),
        Transition("whip_left", "Whip left", "Motion",
            out = { p -> tx = -1.2f * p.pow(2); sx = 1f + 0.25f * sin(p * 3.14f) }, into = { p -> tx = 1.2f * (1f - p).pow(2); sx = 1f + 0.25f * sin(p * 3.14f) }),
        Transition("whip_right", "Whip right", "Motion",
            out = { p -> tx = 1.2f * p.pow(2); sx = 1f + 0.25f * sin(p * 3.14f) }, into = { p -> tx = -1.2f * (1f - p).pow(2); sx = 1f + 0.25f * sin(p * 3.14f) }),
        Transition("shake", "Shake", "Motion",
            out = { p -> tx = 0.04f * sin(p * 40f) * p; alpha = 1f - ease(p) }, into = { p -> tx = 0.04f * sin(p * 40f) * (1f - p); alpha = ease(p) }),
        Transition("float_up", "Float away", "Motion", outOnTop = true,
            out = { p -> ty = -ease(p); alpha = 1f - ease(p); scale = 1f - 0.1f * abs(ease(p)) }, into = {}),

        // New
        Transition("circle_black", "Circle through black", "Wipe", backdrop = Color.Black,
            out = { p -> circle = (1f - 2f * p).coerceIn(0f, 1f) }, into = { p -> circle = (2f * p - 1f).coerceIn(0f, 1f) }),
        Transition("warp_zoom", "Warp zoom", "Zoom",
            out = { p -> scale = 1f + 2f * ease(p); alpha = 1f - ease(p) },
            into = { p -> scale = 2.5f - 1.5f * ease(p); alpha = ease(p) }),
        Transition("slam", "Slam", "Zoom", out = { p -> alpha = 1f - ease(p); scale = 1f - 0.1f * ease(p) },
            into = { p -> scale = 1f + 2f * (1f - p).pow(4); alpha = (p * 4f).coerceAtMost(1f) }),
        Transition("elastic", "Elastic", "Zoom", out = { p -> alpha = 1f - ease(p) },
            into = { p -> scale = (1f - exp(-6f * p) * cos(p * 12f) * (1f - p)).coerceAtLeast(0.001f); alpha = (p * 4f).coerceAtMost(1f) }),
        Transition("pulse", "Pulse", "Zoom",
            out = { p -> scale = 1f + 0.12f * abs(sin(p * 9.4248f)); alpha = 1f - ease(p) },
            into = { p -> scale = 1f + 0.12f * abs(sin(p * 9.4248f)) * (1f - p); alpha = ease(p) }),
        Transition("squeeze", "Squeeze", "Motion",
            out = { p -> val e = ease(p); sx = (1f - e).coerceAtLeast(0.001f); tx = -e / 2f },
            into = { p -> val e = ease(p); sx = e.coerceAtLeast(0.001f); tx = (1f - e) / 2f }),
        Transition("card_throw", "Card throw", "Motion", outOnTop = true,
            out = { p -> val e = ease(p); tx = -1.5f * e; rot = -20f * e },
            into = { p -> scale = 0.9f + 0.1f * ease(p) }),
        Transition("fall_off", "Fall off", "Motion", outOnTop = true,
            out = { p -> ty = 1.4f * p * p; rot = 30f * p; alpha = 1f - p.pow(4) },
            into = { p -> scale = 0.92f + 0.08f * ease(p) }),
        Transition("tv_off", "TV off", "Motion", backdrop = Color.Black,
            out = { p -> tv((2f * p).coerceIn(0f, 1f)); alpha = if (p < 0.5f) 1f else 0f },
            into = { p -> tv((2f - 2f * p).coerceIn(0f, 1f)); alpha = if (p < 0.5f) 0f else 1f }),
        Transition("glitch_jump", "Glitch jump", "Motion",
            out = { p -> tx = jolt(p) * p; alpha = if (p < 0.5f) 1f else 0f },
            into = { p -> tx = jolt(p) * (1f - p); alpha = if (p < 0.5f) 0f else 1f }),
    )

    val byId: Map<String, Transition> = all.associateBy { it.id }
    val groups: List<String> = all.map { it.group }.distinct()
}

/** The IN/OUT animation look of this clip [localUs] into it, or null when neither is running. */
fun Clip.lookAt(localUs: Long): Look? {
    var look: Look? = null
    animIn?.let { fx ->
        val def = Transitions.byId[fx.type]
        if (def != null && fx.durationUs > 0 && localUs < fx.durationUs)
            look = Look().also { def.into(it, localUs.toFloat() / fx.durationUs) }
    }
    animOut?.let { fx ->
        val def = Transitions.byId[fx.type]
        val left = durationUs - localUs
        if (def != null && fx.durationUs > 0 && left < fx.durationUs) {
            val out = Look().also { def.out(it, 1f - left.toFloat() / fx.durationUs) }
            val into = look
            look = if (into == null) out else Look().also { m ->
                // IN and OUT compose where they overlap (a short clip, a long animation):
                // alpha and scale multiply, movement and turn add, masks take the tighter edge.
                m.alpha = into.alpha * out.alpha
                m.tx = into.tx + out.tx; m.ty = into.ty + out.ty
                m.sx = into.sx * out.sx; m.sy = into.sy * out.sy
                m.rot = into.rot + out.rot
                m.left = maxOf(into.left, out.left); m.top = maxOf(into.top, out.top)
                m.right = minOf(into.right, out.right); m.bottom = minOf(into.bottom, out.bottom)
                m.circle = when {
                    into.circle < 0f -> out.circle
                    out.circle < 0f -> into.circle
                    else -> minOf(into.circle, out.circle)
                }
            }
        }
    }
    return look
}

/** This transform with a transition [look] over it: moved, scaled, turned and masked as the look says. */
fun Tf.withLook(look: Look?): Tf = if (look == null) this else copy(
    x = x + look.tx, y = y + look.ty,
    scale = scale * look.sx, rot = rot + look.rot,
    cropL = maxOf(cropL, look.left), cropT = maxOf(cropT, look.top),
    cropR = maxOf(cropR, 1f - look.right), cropB = maxOf(cropB, 1f - look.bottom),
)

/**
 * What a transition look means for an adjustment layer.
 *
 * The layer cannot move the picture under it: that drew the picture twice, one copy sliding over the
 * other. So its motion becomes a reveal instead: the rectangle the picture would cover is the area
 * where the effect shows, and the fading, wiping and circle carry over as they are. The reveal is
 * applied to the layer's whole result (its transform, Glow and RGB Split alike).
 *
 * [fade] is multiplied into the alpha. It lets a half that would otherwise stay at full strength
 * (a slide's leaving half, an arriving half that is already in place) still fade in or out, so
 * nothing pops on or off at the ends of the transition.
 */
private fun Look.reveal(fade: Float = 1f): Look {
    val r = Look()
    r.alpha = (alpha * fade).coerceIn(0f, 1f)
    val w = abs(sx)
    val h = abs(sy)
    val cx = 0.5f + tx
    val cy = 0.5f + ty
    r.left = (cx + (left - 0.5f) * w).coerceIn(0f, 1f)
    r.right = (cx + (right - 0.5f) * w).coerceIn(0f, 1f)
    r.top = (cy + (top - 0.5f) * h).coerceIn(0f, 1f)
    r.bottom = (cy + (bottom - 0.5f) * h).coerceIn(0f, 1f)
    r.circle = circle
    return r
}

/** Whether this reveal shows nothing at all. */
private fun Look.hidden(): Boolean =
    alpha <= 0.01f || right - left <= 0.01f || bottom - top <= 0.01f || (circle >= 0f && circle <= 0.01f)

/** The arriving half of [def] at progress [p], as a reveal for an adjustment layer. */
private fun adjArriving(def: Transition, p: Float): Look {
    val start = Look().also { def.into(it, 0f) }.reveal()
    // Already showing at the start (the arriving picture waits underneath): fade it in instead.
    val fade = if (start.hidden()) 1f else p.coerceIn(0f, 1f)
    return Look().also { def.into(it, p) }.reveal(fade)
}

/** The leaving half of [def] at progress [p], as a reveal for an adjustment layer. */
private fun adjLeaving(def: Transition, p: Float): Look {
    val end = Look().also { def.out(it, 1f) }.reveal()
    // Still showing at the end (it would be covered by the arriving picture): fade it away instead.
    val fade = if (end.hidden()) 1f else (1f - p).coerceIn(0f, 1f)
    return Look().also { def.out(it, p) }.reveal(fade)
}

/** Two reveals at once (IN and OUT overlapping on a short clip): alpha multiplies, the tighter edge wins. */
private fun Look.both(o: Look): Look = Look().also { m ->
    m.alpha = alpha * o.alpha
    m.left = maxOf(left, o.left); m.top = maxOf(top, o.top)
    m.right = minOf(right, o.right); m.bottom = minOf(bottom, o.bottom)
    m.circle = when {
        circle < 0f -> o.circle
        o.circle < 0f -> circle
        else -> minOf(circle, o.circle)
    }
}

/**
 * The IN/OUT animation of an adjustment clip [localUs] into it, as a reveal (see [reveal]); null
 * when neither is running. Alpha and the reveal area are what the effect uses.
 */
fun Clip.adjustmentLookAt(localUs: Long): Look? {
    var arriving: Look? = null
    var leaving: Look? = null
    animIn?.let { fx ->
        val def = Transitions.byId[fx.type]
        if (def != null && fx.durationUs > 0 && localUs < fx.durationUs)
            arriving = adjArriving(def, (localUs.toFloat() / fx.durationUs).coerceIn(0f, 1f))
    }
    animOut?.let { fx ->
        val def = Transitions.byId[fx.type]
        val left = durationUs - localUs
        if (def != null && fx.durationUs > 0 && left < fx.durationUs)
            leaving = adjLeaving(def, (1f - left.toFloat() / fx.durationUs).coerceIn(0f, 1f))
    }
    val a = arriving
    val b = leaving
    return when {
        a == null -> b
        b == null -> a
        else -> a.both(b)
    }
}

/**
 * The two looks of a junction transition between adjustment clips at [us], or null outside it.
 * Both are reveals (see [reveal]): the leaving layer's effect fades or wipes away while the
 * arriving layer's effect fades or wipes in.
 */
fun Track.adjustmentTransitionAt(us: Long): Triple<Clip, Clip, Pair<Look, Look>>? {
    for (c in clips) {
        if (!c.isAdjustment) continue
        val tr = c.transition ?: continue
        val prev = clips.firstOrNull { it.endUs == c.startUs && it.isAdjustment } ?: continue
        val start = c.startUs - tr.durationUs / 2
        if (us < start || us >= start + tr.durationUs) continue
        val def = Transitions.byId[tr.type] ?: continue
        val prog = ((us - start).toFloat() / tr.durationUs).coerceIn(0f, 1f)
        return Triple(prev, c, adjLeaving(def, prog) to adjArriving(def, prog))
    }
    return null
}

/**
 * The lanes as they play and export, with the transitions of adjustment layers passed down.
 *
 * A transition put on the junction between two adjustment layers also applies to the cuts under it:
 * a cut in a picture lane below that adjustment lane, inside the transition's window and with no
 * transition of its own, plays that transition as if it had been put on the cut itself. A transition
 * put on the cut itself wins. The adjustment layer's own effect still goes in and out with it.
 *
 * Nothing is stored: take the adjustment layer away or move it and the cuts are plain again.
 * [hidden] lanes (an adjustment lane switched off) pass nothing down. Lanes that need no change
 * are returned as they are, and so is the list when nothing changes, so callers can keep caches
 * keyed on identity.
 */
fun List<Track>.withInheritedTransitions(hidden: Set<Int> = emptySet()): List<Track> {
    // Every adjustment junction that has a transition, with the index of its lane.
    val junctions = ArrayList<Pair<Int, Clip>>()
    for ((i, t) in withIndex()) {
        if (t.id in hidden) continue
        for (c in t.clips) {
            if (!c.isAdjustment || c.transition == null) continue
            if (t.clips.none { it.isAdjustment && it.endUs == c.startUs }) continue
            junctions += i to c
        }
    }
    if (junctions.isEmpty()) return this
    var changed = false
    val out = mapIndexed { i, t ->
        if (!t.pictures) return@mapIndexed t
        // Only adjustment lanes above this one reach it.
        val above = junctions.filter { it.first > i }
        if (above.isEmpty()) return@mapIndexed t
        var laneChanged = false
        val clips = t.clips.map { c ->
            if (c.transition != null || c.isAdjustment || c.isCaption) return@map c
            val prev = t.clips.firstOrNull { it.endUs == c.startUs } ?: return@map c
            // The nearest lane above wins, then the junction nearest in time.
            val from = above
                .filter { (_, a) -> abs(a.startUs - c.startUs) < a.transition!!.durationUs / 2 }
                .minWithOrNull(compareBy<Pair<Int, Clip>>({ it.first }, { abs(it.second.startUs - c.startUs) }))
                ?.second ?: return@map c
            val tr = from.transition!!
            laneChanged = true
            // As on any cut: no longer than the shorter of the two clips.
            c.copy(transition = tr.copy(durationUs = tr.durationUs.coerceAtMost(minOf(c.durationUs, prev.durationUs)).coerceAtLeast(1L)))
        }
        if (laneChanged) {
            changed = true
            t.copy(clips = clips)
        } else t
    }
    return if (changed) out else this
}

/**
 * This look with [o] over it, as when IN and OUT overlap: alpha and scale multiply, movement and
 * turn add, masks take the tighter edge. The stacking order ([z]) stays this look's.
 */
fun Look.stackedWith(o: Look): Look = Look().also { m ->
    m.alpha = alpha * o.alpha
    m.tx = tx + o.tx; m.ty = ty + o.ty
    m.sx = sx * o.sx; m.sy = sy * o.sy
    m.rot = rot + o.rot
    m.left = maxOf(left, o.left); m.top = maxOf(top, o.top)
    m.right = minOf(right, o.right); m.bottom = minOf(bottom, o.bottom)
    m.circle = when {
        circle < 0f -> o.circle
        o.circle < 0f -> circle
        else -> minOf(circle, o.circle)
    }
    m.z = z
}

/**
 * The IN/OUT animations of the adjustment layers above lane [laneIndex], at [us], as one look to lay
 * over that lane's pictures; null when none is running. An IN or OUT put on an adjustment layer
 * animates everything under it, as if it had been put on each picture there: the lane's pictures
 * come in, and go out, with the layer. (The layer's own effect goes in and out with it as well.)
 * [hidden] lanes (an adjustment lane switched off) animate nothing.
 */
fun List<Track>.adjustmentAnimationAt(laneIndex: Int, us: Long, hidden: Set<Int> = emptySet()): Look? {
    if (laneIndex < 0) return null
    var look: Look? = null
    for (j in laneIndex + 1 until size) {
        val t = this[j]
        if (t.id in hidden) continue
        val a = t.clipAt(us)?.takeIf { it.isAdjustment } ?: continue
        val mine = a.lookAt(us - a.startUs) ?: continue
        look = look?.stackedWith(mine) ?: mine
    }
    return look
}
