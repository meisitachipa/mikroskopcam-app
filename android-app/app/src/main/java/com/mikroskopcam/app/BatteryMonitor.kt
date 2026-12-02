package com.mikroskopcam.app

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager

data class PhoneBatteryInfo(
    val voltageV: Float,
    val currentMa: Int?,
    val tempC: Float,
    val percent: Int
)

class BatteryMonitor(private val context: Context) {

    private val batteryManager =
        context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager

    fun read(): PhoneBatteryInfo {
        val intent = try {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        } catch (_: Exception) {
            null
        }

        val voltageMv = intent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0
        val tempTenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100

        val pct = if (level >= 0 && scale > 0) (level * 100) / scale else 0
        val voltageV = if (voltageMv > 100) voltageMv / 1000f else voltageMv.toFloat()
        val tempC = tempTenths / 10f

        var currentMa: Int? = null
        if (batteryManager != null) {
            val raw = try {
                batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
            } catch (_: Exception) {
                Int.MIN_VALUE
            }
            if (raw != Int.MIN_VALUE && raw != 0) {
                // Mayoritas Android melaporkan mikroampere (uA), beberapa HP lama langsung mA
                currentMa = if (kotlin.math.abs(raw) > 10_000) raw / 1000 else raw
            }
        }

        return PhoneBatteryInfo(
            voltageV = voltageV,
            currentMa = currentMa,
            tempC = tempC,
            percent = pct
        )
    }
}
