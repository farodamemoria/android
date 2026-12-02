/*
 * KAN-247: estado de los dispositivos de Faro para verlos de un vistazo en Camera Access.
 * Reloj DM56 (datos de Health Connect), camara Tapo (Ojo) y llavero localizador.
 */

package com.meta.wearable.dat.externalsampleapps.cameraaccess.camera

data class DeviceStatusItem(
    val label: String,
    val detail: String,
    /** ok = conectado, warn = datos antiguos, bad = sin conexion. */
    val level: String,
)

data class DeviceStatus(
    val items: List<DeviceStatusItem> = emptyList(),
)
