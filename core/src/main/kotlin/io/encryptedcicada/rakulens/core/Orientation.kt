package io.encryptedcicada.rakulens.core

/**
 * How far the host must turn sensor frames (clockwise) for an upright picture.
 *
 * Frames are sent as the sensor delivers them; the host rotates after decoding, so the
 * rotation is just a number in CommitAck (`rotation_degrees`).
 */
object Orientation {
    /**
     * Snaps a physical device angle (0..359, clockwise from the natural orientation, as
     * Android's OrientationEventListener reports it) to the nearest quarter turn. `null` for
     * negative input (unknown, e.g. lying flat).
     */
    fun snap(degrees: Int): Int? = if (degrees < 0) null else ((degrees + 45) / 90 * 90) % 360

    /**
     * Clockwise rotation for an upright picture.
     *
     * @param sensorOrientation `SENSOR_ORIENTATION`: how far the sensor image must turn
     *   clockwise to be upright with the device in its natural orientation.
     * @param frontFacing Front cameras face the user, so turning the device turns their image
     *   the other way round.
     * @param deviceRotation The device's physical rotation, clockwise, snapped to 0/90/180/270.
     */
    fun rotationDegrees(sensorOrientation: Int, frontFacing: Boolean, deviceRotation: Int): Int =
        if (frontFacing) {
            (sensorOrientation - deviceRotation + 360) % 360
        } else {
            (sensorOrientation + deviceRotation) % 360
        }
}
