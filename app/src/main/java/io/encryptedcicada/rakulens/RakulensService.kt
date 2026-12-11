package io.encryptedcicada.rakulens

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.util.Log
import io.encryptedcicada.rakulens.core.AccessorySession
import io.encryptedcicada.rakulens.core.Transport
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Foreground service owning the accessory connection. It opens the accessory, runs the
 * protocol session on a background thread ([Transport.serve] with a [CameraBackend]), and stops
 * when the accessory detaches or the session ends.
 */
class RakulensService : Service() {
    companion object {
        private const val TAG = "rakulens"
        private const val CHANNEL_ID = "rakulens_connection"
        private const val NOTIFICATION_ID = 1
        /** How often we check whether the session thread is still alive. */
        private const val WATCHDOG_INTERVAL_MS = 1000L

        fun start(context: Context, accessory: UsbAccessory?) {
            val intent = Intent(context, RakulensService::class.java)
                .putExtra(UsbManager.EXTRA_ACCESSORY, accessory)
            context.startForegroundService(intent)
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var started = false

    /** Accessory file descriptor; closed on shutdown. */
    private var accessoryFd: ParcelFileDescriptor? = null
    private var sessionThread: Thread? = null
    private val stopRequested = AtomicBoolean(false)
    private var backend: CameraBackend? = null

    /** How the phone is held, for the picture rotation the host applies. */
    private lateinit var orientation: DeviceOrientation

    /**
     * Held for the whole session. Without it the phone suspends once the screen turns off:
     * the session thread stops reading the accessory and the host's writes stall.
     * NOTE: A partial wake lock only keeps the CPU on; the screen can still turn off.
     */
    private var wakeLock: PowerManager.WakeLock? = null

    // TODO: [refactor] Have the session thread post its end to the main thread instead of polling.
    private val watchdog = object : Runnable {
        override fun run() {
            if (sessionThread?.isAlive == true) {
                handler.postDelayed(this, WATCHDOG_INTERVAL_MS)
            } else {
                shutdown("session ended")
            }
        }
    }

    private val detachReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == UsbManager.ACTION_USB_ACCESSORY_DETACHED) {
                shutdown("accessory detached")
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        LogcatBridge.install()
        orientation = DeviceOrientation(this).also { it.enable() }
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Rakulens connection", NotificationManager.IMPORTANCE_LOW)
        )
        val filter = IntentFilter(UsbManager.ACTION_USB_ACCESSORY_DETACHED)
        // System broadcasts still reach a non-exported receiver.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(detachReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(detachReceiver, filter)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startInForeground()
        if (started) return START_NOT_STICKY

        val usbManager = getSystemService(UsbManager::class.java)
        val accessory = accessoryFrom(intent) ?: usbManager.accessoryList?.firstOrNull()
        if (accessory == null) {
            shutdown("no accessory attached")
            return START_NOT_STICKY
        }

        val pfd = usbManager.openAccessory(accessory)
        if (pfd == null) {
            shutdown("could not open accessory $accessory")
            return START_NOT_STICKY
        }

        accessoryFd = pfd
        startSession(pfd)
        started = true
        acquireWakeLock()
        handler.postDelayed(watchdog, WATCHDOG_INTERVAL_MS)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        Log.i(TAG, "Service destroyed.")
        releaseWakeLock()
        handler.removeCallbacks(watchdog)
        unregisterReceiver(detachReceiver)
        stopSession()
        backend?.release()
        orientation.disable()
        super.onDestroy()
    }

    /** The user swiped the app away from recents. The service keeps running, but log it. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        Log.i(TAG, "App task removed (swiped away); service keeps running.")
        super.onTaskRemoved(rootIntent)
    }

    /** Memory pressure is a common reason vendors kill background apps; log it. */
    override fun onTrimMemory(level: Int) {
        Log.w(TAG, "onTrimMemory(level=$level)")
        super.onTrimMemory(level)
    }

    private fun shutdown(reason: String) {
        Log.i(TAG, "Stopping service: $reason")
        releaseWakeLock()
        handler.removeCallbacks(watchdog)
        stopSession()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** Runs the protocol session over the accessory streams on a background thread. */
    private fun startSession(pfd: ParcelFileDescriptor) {
        val cameraBackend = CameraBackend(this, orientation::current).also { backend = it }
        stopRequested.set(false)
        sessionThread = Thread({
            // Enumerate on the session thread: the camera service can take a moment.
            val capabilities = CameraCatalog.enumerate(this)
            val session = AccessorySession(
                deviceName = "${Build.MANUFACTURER} ${Build.MODEL}",
                appVersion = BuildConfig.VERSION_NAME,
                capabilities = capabilities,
                backend = cameraBackend,
            )
            // NOTE: Reads must use >= 16 KiB buffers (Transport.ACCESSORY_READ_SIZE): the
            // accessory driver drops whatever doesn't fit into the read.
            try {
                Transport.serve(
                    FileInputStream(pfd.fileDescriptor),
                    FileOutputStream(pfd.fileDescriptor),
                    session,
                    stopRequested,
                )
                Log.i(TAG, "Accessory session ended.")
            } catch (e: Exception) {
                Log.w(TAG, "Accessory session failed: $e")
            }
        }, "rakulens-session").apply { start() }
    }

    /** Asks the session to stop and closes the accessory. A blocked read notices on the next
     * host message (pings every second) or fails once the descriptor is closed. */
    private fun stopSession() {
        stopRequested.set(true)
        runCatching { accessoryFd?.close() }
        accessoryFd = null
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "rakulens:session")
            .apply {
                setReferenceCounted(false)
                acquire()
            }
    }

    private fun releaseWakeLock() {
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
    }

    // TODO: [feature] Update the text with the session state (streaming which camera, at what format).
    private fun startInForeground() {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Rakulens is running in the background")
            .setContentText("Connected to a Rakulens host over USB")
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(openApp)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true)
            .apply {
                // NOTE: Android 12+ may hold a foreground service notification back for ~10 s;
                // show it right away so it's clear why the camera indicator is on.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                }
            }
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            // NOTE: Only claim the camera type with the permission granted; Android 14+ throws
            // a SecurityException otherwise. Without it, streaming fails with PERMISSION_DENIED.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
            ) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            }
            startForeground(NOTIFICATION_ID, notification, types)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun accessoryFrom(intent: Intent?): UsbAccessory? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(UsbManager.EXTRA_ACCESSORY, UsbAccessory::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(UsbManager.EXTRA_ACCESSORY)
        }
}
