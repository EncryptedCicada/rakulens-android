package io.encryptedcicada.rakulens.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class OrientationTest {
    @Test
    fun `angles snap to the nearest quarter turn`() {
        assertEquals(0, Orientation.snap(10))
        assertEquals(0, Orientation.snap(350))
        assertEquals(90, Orientation.snap(80))
        assertEquals(270, Orientation.snap(300))
        assertNull(Orientation.snap(-1))
    }

    // Typical phone: back sensor at 90°, front sensor at 270°.

    @Test
    fun `back camera held upright needs a quarter turn`() {
        assertEquals(90, Orientation.rotationDegrees(90, frontFacing = false, deviceRotation = 0))
    }

    @Test
    fun `back camera in landscape with the top to the left is already upright`() {
        // Right side up = OrientationEventListener reports 270.
        assertEquals(0, Orientation.rotationDegrees(90, frontFacing = false, deviceRotation = 270))
        assertEquals(180, Orientation.rotationDegrees(90, frontFacing = false, deviceRotation = 90))
    }

    @Test
    fun `front camera turns the other way`() {
        assertEquals(270, Orientation.rotationDegrees(270, frontFacing = true, deviceRotation = 0))
        assertEquals(0, Orientation.rotationDegrees(270, frontFacing = true, deviceRotation = 270))
        assertEquals(180, Orientation.rotationDegrees(270, frontFacing = true, deviceRotation = 90))
    }
}
