package br.pontecam

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import org.json.JSONObject
import java.util.Locale

/** Bateria e temperatura do aparelho, para a tela do celular e para o PC. */
data class DeviceState(
    val battery: Int,          // %
    val charging: Boolean,
    val temperature: Float,    // °C, medida na bateria
    val thermal: Int,          // PowerManager.THERMAL_STATUS_*
) {
    val heating get() = thermal >= PowerManager.THERMAL_STATUS_MODERATE || temperature >= HOT_CELSIUS
    val lowBattery get() = battery <= 15 && !charging

    fun label() = "$battery%" + (if (charging) " carregando" else "") +
        String.format(Locale.getDefault(), "  ·  %.0f °C", temperature) +
        (if (heating) "  ·  aquecendo" else "")

    fun json() = JSONObject()
        .put("bateria", battery)
        .put("carregando", charging)
        .put("temperatura", temperature.toDouble())
        .put("aquecendo", heating)
        .toString()

    companion object {
        private const val HOT_CELSIUS = 43f

        fun read(context: Context): DeviceState {
            // O último aviso de bateria fica guardado no sistema: lê sem registrar nada.
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) ?: 0
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            val plugged = intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
            val tenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
            return DeviceState(
                battery = level * 100 / scale.coerceAtLeast(1),
                charging = plugged != 0,
                temperature = tenths / 10f,
                thermal = context.getSystemService(PowerManager::class.java).currentThermalStatus,
            )
        }
    }
}
