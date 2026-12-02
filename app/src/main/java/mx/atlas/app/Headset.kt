package mx.atlas.app

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build

/**
 * Micrófono de los audífonos Bluetooth. Android graba por defecto con el micrófono del teléfono;
 * para oír por los audífonos hay que pedir el canal de llamada (SCO). Mientras está activo, la
 * música suena con calidad de llamada, así que solo se pide mientras Atlas escucha.
 */
object Headset {
    private val bluetoothTypes = buildSet {
        add(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        if (Build.VERSION.SDK_INT >= 31) { add(AudioDeviceInfo.TYPE_BLE_HEADSET) }
    }
    @Volatile private var holders = 0

    private fun am(ctx: Context) = ctx.getSystemService(AudioManager::class.java)

    /** ¿Hay audífonos Bluetooth con micrófono conectados? */
    fun connected(ctx: Context): Boolean {
        val a = am(ctx) ?: return false
        return if (Build.VERSION.SDK_INT >= 31) a.availableCommunicationDevices.any { it.type in bluetoothTypes }
        else a.getDevices(AudioManager.GET_DEVICES_INPUTS).any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
    }

    /** Pasa la grabación al micrófono de los audífonos. Devuelve true si quedó en los audífonos. */
    @Synchronized
    fun acquire(ctx: Context): Boolean {
        if (!Prefs.headsetMic || !connected(ctx)) return false
        val a = am(ctx) ?: return false
        val ok = runCatching {
            if (Build.VERSION.SDK_INT >= 31) {
                val dev = a.availableCommunicationDevices.firstOrNull { it.type in bluetoothTypes } ?: return false
                a.communicationDevice?.type in bluetoothTypes || a.setCommunicationDevice(dev)
            } else {
                @Suppress("DEPRECATION")
                a.startBluetoothSco()
                @Suppress("DEPRECATION")
                a.isBluetoothScoOn = true
                true
            }
        }.getOrDefault(false)
        if (ok) holders++
        return ok
    }

    /** Regresa la grabación al teléfono cuando ya nadie escucha por los audífonos. */
    @Synchronized
    fun release(ctx: Context) {
        if (holders == 0) return
        holders--
        if (holders > 0) return
        val a = am(ctx) ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= 31) a.clearCommunicationDevice()
            else {
                @Suppress("DEPRECATION")
                a.isBluetoothScoOn = false
                @Suppress("DEPRECATION")
                a.stopBluetoothSco()
            }
        }
    }
}
