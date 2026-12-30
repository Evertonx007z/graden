package com.graden.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Lens Lab lenses' numbers (the pictures themselves are drawn by shaders, which need a GPU). */
class LensLabTest {
    private val depth = LensDepth(FloatArray(64 * 36) { (it % 64) / 64f }, 64, 36)
    private val frames = listOf(16f / 9f, 9f / 16f, 1f)

    private fun effect(kind: LensKind, preset: LensPreset? = null): LensEffect {
        val e = LensKinds.create(kind.id, 1_000_000, 0)
        return if (preset == null) e else e.copy(p = e.p + preset.values.mapValues { LensParam(it.value) })
    }

    private fun state(e: LensEffect, aspect: Float, d: LensDepth?, us: Long = 1_000_000) = LensEval.state(Lens(listOf(e)), us, LensEnv(aspect, d, 1f))

    private fun finite(s: LensState) {
        for (v in listOf(s.zoom, s.sx, s.tx, s.ty, s.k1, s.fishTh, s.persX, s.persY, s.du, s.ca, s.vigA)) assertTrue(v.isFinite())
        assertTrue(s.zoom > 0.05f && s.sx > 0.05f)
        assertTrue(s.du > -0.9f)
    }

    @Test fun tenLensesAreRegistered() {
        assertEquals(10, LensLab.KINDS.size)
        for (k in LensLab.KINDS) assertNotNull(LensKinds.byId[k.id])
    }

    @Test fun presetsOnlyNameRealControlsInRange() {
        for (k in LensLab.KINDS) for (p in k.presets) for ((key, v) in p.values) {
            val spec = k.spec(key)
            assertNotNull("${k.id}/${p.name}/$key", spec)
            assertTrue("${k.id}/${p.name}/$key", v >= spec!!.min && v <= spec.max)
        }
    }

    @Test fun everyLensChangesThePictureAtAllShapesWithAndWithoutDepth() {
        for (k in LensLab.KINDS) for (preset in listOf<LensPreset?>(null) + k.presets) for (a in frames) for (d in listOf(null, depth)) {
            val s = state(effect(k, preset), a, d)
            finite(s)
            assertTrue("${k.id} ${preset?.name} does nothing", !s.identity)
        }
    }

    @Test fun zeroIntensityLeavesThePictureAlone() {
        for (k in LensLab.KINDS) {
            val s = state(effect(k).with("intensity", LensParam(0f)), 16f / 9f, depth)
            assertTrue("${k.id} still changes the picture at intensity 0", s.identity)
        }
    }

    @Test fun intensityFollowsKeyframes() {
        for (k in LensLab.KINDS) {
            val e = effect(k).with("intensity", LensParam(1f, listOf(LensKey(0, 0f), LensKey(2_000_000, 1f))))
            assertTrue(k.id, state(e, 16f / 9f, null, 0).identity)
            assertTrue(k.id, !state(e, 16f / 9f, null, 2_000_000).identity)
        }
    }
}
