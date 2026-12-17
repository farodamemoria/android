package com.faro.memoria.mobile

import android.bluetooth.le.ScanRecord
import android.util.Base64
import java.util.UUID

/**
 * KAN-265: el llavero Micflip P27, fuera del modo emparejamiento, anuncia con MAC aleatoria y
 * sin nombre; solo se reconoce por su servicio FD44 y su identificador estable en los datos.
 */
object FaroTrackerFilter {
  const val NAME = "Micflip P27"
  const val ADDRESS = "56:4F:EB:B4:6D:A2"

  private val SERVICE_UUID = UUID.fromString("0000fd44-0000-1000-8000-00805f9b34fb")

  /** Prefijo en base64 de los 8 primeros bytes del ID que anuncia el P27 (estable entre rotaciones). */
  private const val ID_PREFIX = "5UEP4Q6yJ7w"

  fun matches(name: String?, address: String?, record: ScanRecord?): Boolean {
    if (!name.isNullOrBlank() && name.contains("Micflip", ignoreCase = true)) return true
    if (!address.isNullOrBlank() && address.equals(ADDRESS, ignoreCase = true)) return true
    val data =
        record?.serviceData?.entries?.firstOrNull { it.key.uuid == SERVICE_UUID }?.value ?: return false
    val encoded = Base64.encodeToString(data, Base64.NO_WRAP)
    return encoded.startsWith(ID_PREFIX)
  }

  fun matches(result: android.bluetooth.le.ScanResult?): Boolean {
    val device = result?.device
    val name = result?.scanRecord?.deviceName ?: device?.name
    return matches(name, device?.address, result?.scanRecord)
  }
}
