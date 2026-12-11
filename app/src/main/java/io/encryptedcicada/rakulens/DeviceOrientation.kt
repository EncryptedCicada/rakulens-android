package io.encryptedcicada.rakulens

import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.OrientationEventListener
import android.view.Surface
import io.encryptedcicada.rakulens.core.Orientation

/**
 * Tracks how the phone is physically held (clockwise quarter turns from portrait).
 *
 * Uses the accelerometer (OrientationEventListener) rather than the display rotation: with
 * auto-rotate locked the display stays portrait even when the phone sits sideways on a stand.
 * Lying flat gives no reading; then the display rotation is the best guess.
 *
 * NOTE: Some phones stop sensor updates while the screen is off; the last reading is kept.
 */
class DeviceOrientation(context: Context) {
    private val displayManager = context.getSystemService(DisplayManager::class.java)

    @Volatile private var physical: Int? = null

    private val listener = object : OrientationEventListener(context) {
        override fun onOrientationChanged(orientation: Int) {
            Orientation.snap(orientation)?.let { physical = it }
        }
    }

    fun enable() {
        if (listener.canDetectOrientation()) listener.enable()
    }

    fun disable() = listener.disable()

    /** Current device rotation: 0, 90, 180 or 270 degrees clockwise. */
    fun current(): Int = physical ?: fromDisplay()

    /** The display rotates content the opposite way to the device (ROTATION_90 = turned left). */
    private fun fromDisplay(): Int {
        val degrees = when (displayManager.getDisplay(Display.DEFAULT_DISPLAY)?.rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        return (360 - degrees) % 360
    }
}
