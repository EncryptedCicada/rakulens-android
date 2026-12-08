package io.encryptedcicada.rakulens

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.TextView

/**
 * Launcher screen: explains how to connect. Connections themselves go through the invisible
 * [AccessoryActivity] and never open this screen.
 */
// TODO: [feature] Show the connection state and a way to grant the camera permission.
class MainActivity : Activity() {
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        status = TextView(this).apply {
            setPadding(48, 96, 48, 48)
            textSize = 18f
        }
        setContentView(status)
    }

    // Refreshed on every resume: the permission may have changed in the system settings.
    override fun onResume() {
        super.onResume()
        val cameraNote =
            if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) ""
            else "\n\nCamera access isn't granted yet. You'll be asked on the first connection, " +
                "or enable it in the app settings."
        status.text = "Rakulens\n\nConnect this phone over USB to a computer running the " +
            "rakulens host and select it there. The connection runs in the background." + cameraNote
    }
}
