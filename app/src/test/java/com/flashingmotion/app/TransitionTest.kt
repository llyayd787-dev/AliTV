package com.flashingmotion.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TransitionTest {
    private fun project(t: Transition) = Project(
        name = "t",
        clips = listOf(
            Clip(uri = "a", sourceMs = 2000, startMs = 0, endMs = 2000),
            Clip(uri = "b", sourceMs = 2000, startMs = 0, endMs = 2000, transition = t, transitionMs = 600)
        )
    )

    @Test
    fun flashPeaksAtTheCutOnBothSides() {
        val p = project(Transition.FLASH)
        assertEquals(0f, frameAt(p, 1000).white, 0.001f)
        assertTrue(frameAt(p, 1990).white > 0.9f)
        assertTrue(frameAt(p, 2000).white > 0.99f)
        assertEquals(0f, frameAt(p, 2400).white, 0.001f)
    }

    @Test
    fun bigZoomIsContinuousAcrossTheCut() {
        val p = project(Transition.ZOOM_BIG)
        assertEquals(frameAt(p, 1999).scale, frameAt(p, 2000).scale, 0.1f)
        assertTrue(frameAt(p, 2000).scale > 3f)
    }

    @Test
    fun dissolveRunsOnlyAfterTheCut() {
        val p = project(Transition.DISSOLVE)
        assertEquals(-1f, frameAt(p, 1900).progress, 0.001f)
        assertEquals(0f, frameAt(p, 2000).progress, 0.001f)
        assertEquals(0.5f, frameAt(p, 2300).progress, 0.001f)
        assertEquals(-1f, frameAt(p, 2700).progress, 0.001f)
    }
}
