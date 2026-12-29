package com.graden.editor

/*
 * Deep Glow and RGB Split on adjustment clips.
 * Based on AbsentMotion by the AbsentMotion authors, https://github.com/Comett1225/AbsentMotion
 * (Apache License 2.0, see third_party/absentmotion). Adapted for Graden.
 */

/**
 * [glow] is the Deep Glow exposure as a factor, [radius] its reach as a fraction of the canvas height. [split] is how
 * far red and blue move, as a fraction of the canvas. The clip's opacity (keyframed or not) scales glow and split.
 */
data class Efx(
    val glow: Float = 0f,
    val radius: Float = 0.055f,
    val threshold: Float = 0.4f,
    val split: Float = 0f,
    val angle: Float = 0f,
) {
    val active: Boolean get() = glow > 0f || split != 0f
}
