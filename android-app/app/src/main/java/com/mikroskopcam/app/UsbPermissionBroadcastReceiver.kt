package com.mikroskopcam.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Explicit Manifest BroadcastReceiver untuk balasan UsbManager.requestPermission().
 * Wajib eksplisit (memiliki ComponentName) agar kompatibel 100% dengan aturan keamanan
 * PendingIntent.FLAG_MUTABLE pada Android 14, Android 15, dan Android 16 (targetSdk 35+).
 */
class UsbPermissionBroadcastReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_USB_PERMISSION_UVC = "com.mikroskopcam.app.USB_PERMISSION_UVC"
        const val ACTION_USB_PERMISSION_SERIAL = "com.mikroskopcam.app.USB_PERMISSION_SERIAL"

        @Volatile
        var onUvcPermissionResult: ((Intent) -> Unit)? = null

        @Volatile
        var onSerialPermissionResult: ((Intent) -> Unit)? = null
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_USB_PERMISSION_UVC -> onUvcPermissionResult?.invoke(intent)
            ACTION_USB_PERMISSION_SERIAL -> onSerialPermissionResult?.invoke(intent)
        }
    }
}
