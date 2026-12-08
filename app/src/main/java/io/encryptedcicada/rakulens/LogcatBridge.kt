package io.encryptedcicada.rakulens

import android.util.Log
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger

/**
 * Routes the `:core` module's java.util.logging output (logger names "rakulens.*") to logcat
 * under the "rakulens" tag, so `adb logcat -s rakulens` shows session and transport logs.
 */
object LogcatBridge {
    private const val TAG = "rakulens"
    @Volatile private var installed = false

    fun install() {
        if (installed) return
        installed = true
        val root = Logger.getLogger("rakulens")
        root.useParentHandlers = false
        root.level = Level.FINE
        root.addHandler(object : Handler() {
            override fun publish(record: LogRecord) {
                val message = "${record.loggerName}: ${record.message}" +
                    (record.thrown?.let { "\n" + Log.getStackTraceString(it) } ?: "")
                when {
                    record.level.intValue() >= Level.SEVERE.intValue() -> Log.e(TAG, message)
                    record.level.intValue() >= Level.WARNING.intValue() -> Log.w(TAG, message)
                    record.level.intValue() >= Level.INFO.intValue() -> Log.i(TAG, message)
                    else -> Log.d(TAG, message)
                }
            }

            override fun flush() = Unit
            override fun close() = Unit
        })
    }
}
