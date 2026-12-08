package io.encryptedcicada.rakulens

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle

/**
 * Invisible entry point for USB_ACCESSORY_ATTACHED: starts [RakulensService] and finishes,
 * so connecting a host shows only the service notification, not an app screen (the way
 * Android Auto connects).
 *
 * The first connection still shows the system's "Open Rakulens?" dialog; ticking "Always
 * open" there makes later connections silent. The only UI of our own is the one-time
 * permission prompt (camera, plus notifications on Android 13+), drawn over whatever is on
 * screen (the activity is translucent).
 *
 * NOTE: Android only hands accessories to activities, never to services directly. Starting
 * the service from here, while an activity of ours is in the foreground, is also what allows
 * a camera foreground service (Android 14+ refuses to start one from the background). Once
 * started it may use the camera with the screen off for the rest of the connection.
 */
class AccessoryActivity : Activity() {
    private companion object {
        const val PERMISSION_REQUEST = 1
    }

    /** Accessory waiting for the permission answer before the service starts. */
    private var pendingAccessory: UsbAccessory? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent) {
        if (intent.action != UsbManager.ACTION_USB_ACCESSORY_ATTACHED) {
            finish()
            return
        }
        val accessory = accessoryFrom(intent)
        val missing = wantedPermissions().filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) {
            startConnection(accessory)
        } else {
            // The connection starts whatever the answer (onRequestPermissionsResult). After
            // repeated denials Android answers without showing a dialog.
            pendingAccessory = accessory
            requestPermissions(missing.toTypedArray(), PERMISSION_REQUEST)
        }
    }

    /**
     * CAMERA to stream. POST_NOTIFICATIONS (Android 13+) so the "running in the background"
     * notification shows; without it Android hides foreground service notifications.
     */
    private fun wantedPermissions(): List<String> = buildList {
        add(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != PERMISSION_REQUEST) return
        // Start even when denied: the host still sees the phone and its cameras, it just
        // can't stream until the permission is granted in the system settings.
        startConnection(pendingAccessory)
        pendingAccessory = null
    }

    private fun startConnection(accessory: UsbAccessory?) {
        RakulensService.start(this, accessory)
        finish()
    }

    private fun accessoryFrom(intent: Intent): UsbAccessory? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_ACCESSORY, UsbAccessory::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(UsbManager.EXTRA_ACCESSORY)
        }
}
