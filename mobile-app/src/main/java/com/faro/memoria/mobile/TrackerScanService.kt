package com.faro.memoria.mobile

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * KAN-259: con la pantalla apagada Android bloquea la red de la app en segundo plano, asi que el
 * boton "Probar ahora" del portal no obtenia respuesta. Este servicio en primer plano mantiene la
 * escucha de peticiones del llavero y el escaneo BLE aunque el movil este en reposo.
 */
class TrackerScanService : Service() {

  private val http = DohDns.install(OkHttpClient.Builder()).build()
  private var worker: Thread? = null

  override fun onCreate() {
    super.onCreate()
    startForeground(NOTIFICATION_ID, buildNotification())
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    if (worker?.isAlive != true) {
      worker =
          Thread {
                while (!stopped) {
                  try {
                    val credential = deviceCredential()
                    if (credential.isNotBlank()) poll(credential)
                  } catch (error: Exception) {
                    android.util.Log.w("FaroBLE", "servicio llavero: ${error.message}")
                  }
                  try {
                    Thread.sleep(15_000)
                  } catch (interrupted: InterruptedException) {
                    return@Thread
                  }
                }
              }
              .also { it.start() }
    }
    return START_STICKY
  }

  override fun onDestroy() {
    stopped = true
    worker?.interrupt()
    super.onDestroy()
  }

  override fun onBind(intent: Intent?): IBinder? = null

  @Volatile private var stopped = false

  private fun deviceCredential(): String =
      getSharedPreferences("faro-mobile", MODE_PRIVATE)
          .getString("device_credential", "")
          .orEmpty()

  private fun poll(credential: String) {
    val request =
        Request.Builder()
            .url(BuildConfig.API_URL.trimEnd('/') + "/v1/trackers/scans/pending")
            .header("Authorization", "Bearer $credential")
            .get()
            .build()
    val pending =
        try {
          http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) null
            else JSONArray(response.body?.string() ?: "[]")
          }
        } catch (error: Exception) {
          android.util.Log.w("FaroBLE", "servicio: sin red (${error.message})")
          null
        } ?: return
    if (pending.length() == 0) return
    android.util.Log.i("FaroBLE", "servicio: peticion de llavero (${pending.length()})")
    val rssi = scanTracker()
    for (index in 0 until pending.length()) {
      val scanId = pending.optJSONObject(index)?.optString("id").orEmpty()
      if (scanId.isBlank()) continue
      report(credential, scanId, rssi)
    }
  }

  private fun scanTracker(): Int? {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
        checkSelfPermission(android.Manifest.permission.BLUETOOTH_SCAN) !=
            PackageManager.PERMISSION_GRANTED) {
      android.util.Log.w("FaroBLE", "servicio: falta permiso de escaneo")
      return null
    }
    return synchronized(gate) {
      val manager = getSystemService(BLUETOOTH_SERVICE) as? BluetoothManager
      val scanner = manager?.adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner ?: return null
      var best: Int? = null
      val callback =
          object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult?) {
              val device = result?.device ?: return
              val name = result.scanRecord?.deviceName ?: device.name ?: ""
              if (name.contains("Micflip", ignoreCase = true)) {
                best = maxOf(best ?: Int.MIN_VALUE, result.rssi)
              }
            }

            override fun onScanFailed(errorCode: Int) {
              android.util.Log.w("FaroBLE", "servicio: escaneo fallido $errorCode")
            }
          }
      val started =
          runCatching {
                scanner.startScan(
                    null,
                    ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
                    callback,
                )
              }
              .isSuccess
      if (!started) return null
      try {
        Thread.sleep(8_000)
      } finally {
        runCatching { scanner.stopScan(callback) }
      }
      best
    }
  }

  private fun report(credential: String, scanId: String, rssi: Int?) {
    val body = JSONObject().put("found", rssi != null)
    if (rssi != null) body.put("rssi", rssi).put("device_name", "Micflip P27")
    var code = -1
    for (attempt in 1..3) {
      val request =
          Request.Builder()
              .url(BuildConfig.API_URL.trimEnd('/') + "/v1/trackers/scans/$scanId/result")
              .header("Authorization", "Bearer $credential")
              .post(body.toString().toRequestBody("application/json".toMediaType()))
              .build()
      code =
          try {
            http.newCall(request).execute().use { it.code }
          } catch (error: Exception) {
            android.util.Log.w("FaroBLE", "servicio: fallo ($attempt) ${error.message}")
            -1
          }
      if (code in 200..299) break
      try {
        Thread.sleep(3_000)
      } catch (interrupted: InterruptedException) {
        break
      }
    }
    android.util.Log.i("FaroBLE", "servicio: resultado found=${rssi != null} http=$code")
  }

  private fun buildNotification(): Notification {
    val manager = getSystemService(NotificationManager::class.java)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val channel =
          NotificationChannel(CHANNEL_ID, "Llavero Faro", NotificationManager.IMPORTANCE_LOW)
      channel.description = "Escucha las peticiones del llavero desde Faro Familia"
      manager?.createNotificationChannel(channel)
    }
    val open =
        PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    val builder =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(this, CHANNEL_ID)
        else Notification.Builder(this)
    return builder
        .setContentTitle("Faro vigila el llavero")
        .setContentText("Puedes probar la conexión desde Faro Familia cuando quieras.")
        .setSmallIcon(android.R.drawable.ic_menu_mylocation)
        .setContentIntent(open)
        .setOngoing(true)
        .build()
  }

  companion object {
    private const val CHANNEL_ID = "faro-llavero"
    private const val NOTIFICATION_ID = 41

    /** Evita que dos escaneos BLE (app y servicio) coincidan y fallen. */
    val gate = Any()

    fun start(context: Context) {
      val intent = Intent(context, TrackerScanService::class.java)
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        context.startForegroundService(intent)
      } else {
        context.startService(intent)
      }
    }
  }
}
