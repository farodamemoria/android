/*
 * KAN-249: disparador de QA por USB para probar la lectura del reloj sin depender de la voz.
 * Uso: adb shell am broadcast -a com.faro.memoria.VITALS_TEST
 */

package com.meta.wearable.dat.externalsampleapps.cameraaccess.health

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.meta.wearable.dat.externalsampleapps.cameraaccess.camera.CameraViewModel

class VitalsTestReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    CameraViewModel.debugVitalsTrigger?.invoke()
  }
}
