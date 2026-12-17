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
                    if (credential.isNotBlank()) {
                      poll(credential)
                      pollRings(credential)
                    }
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
              if (FaroTrackerFilter.matches(result)) { // KAN-265: nombre o servicio FD44
                best = maxOf(best ?: Int.MIN_VALUE, result.rssi)
                val uuids = result.scanRecord?.serviceUuids?.joinToString(",") { it.uuid.toString() }
                val man = result.scanRecord?.manufacturerSpecificData
                val manText =
                    if (man == null || man.size() == 0) ""
                    else (0 until man.size()).joinToString(",") {
                      "%04X=%s".format(man.keyAt(it), man.valueAt(it).joinToString("") { b -> "%02X".format(b) })
                    }
                android.util.Log.i(
                    "FaroBLE",
                    "anuncio llavero rssi=${result.rssi} uuids=[$uuids] man=[$manText]",
                )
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

  private fun pollRings(credential: String) {
    val request =
        Request.Builder()
            .url(BuildConfig.API_URL.trimEnd('/') + "/v1/trackers/rings/pending")
            .header("Authorization", "Bearer $credential")
            .get()
            .build()
    val pending =
        try {
          http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) null else JSONArray(response.body?.string() ?: "[]")
          }
        } catch (error: Exception) {
          null
        } ?: return
    if (pending.length() == 0) return
    android.util.Log.i("FaroBLE", "servicio: peticion de sonido (${pending.length()})")
    val result = ringTracker()
    for (index in 0 until pending.length()) {
      val ringId = pending.optJSONObject(index)?.optString("id").orEmpty()
      if (ringId.isBlank()) continue
      reportRing(credential, ringId, result.first, result.second)
    }
  }

  /** Se conecta al llavero y escribe la alerta inmediata (0x2A06) si existe. */
  private fun ringTracker(): Pair<Boolean, String> =
      synchronized(gate) {
        val device = findTrackerDevice() ?: return false to "llavero no detectado"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) !=
                PackageManager.PERMISSION_GRANTED) {
          return false to "falta permiso de conexion Bluetooth"
        }
        val done = java.util.concurrent.CountDownLatch(1)
        var played = false
        var detail = "sin respuesta del llavero"
        val callback =
            object : android.bluetooth.BluetoothGattCallback() {
              override fun onConnectionStateChange(
                  gatt: android.bluetooth.BluetoothGatt,
                  status: Int,
                  newState: Int,
              ) {
                if (newState == android.bluetooth.BluetoothProfile.STATE_CONNECTED) {
                  gatt.discoverServices()
                } else if (newState == android.bluetooth.BluetoothProfile.STATE_DISCONNECTED) {
                  done.countDown()
                }
              }

              override fun onServicesDiscovered(
                  gatt: android.bluetooth.BluetoothGatt,
                  status: Int,
              ) {
                for (service in gatt.services) {
                  val chars =
                      service.characteristics.joinToString(",") { c ->
                          "${c.uuid}(props=${c.properties})"
                      }
                  android.util.Log.i("FaroBLE", "gatt servicio ${service.uuid} -> $chars")
                }
                val target = IMMEDIATE_ALERT
                val characteristic =
                    gatt.getService(IMMEDIATE_ALERT_SERVICE)?.getCharacteristic(target)
                        ?: gatt.services
                            .flatMap { it.characteristics }
                            .firstOrNull { it.uuid == target }
                if (characteristic == null) {
                  detail = "el llavero no expone el comando de sonido"
                } else {
                  val written: Boolean =
                      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        gatt.writeCharacteristic(
                            characteristic,
                            byteArrayOf(0x02),
                            android.bluetooth.BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
                        ) == android.bluetooth.BluetoothStatusCodes.SUCCESS
                      } else {
                        @Suppress("DEPRECATION")
                        run {
                          characteristic.value = byteArrayOf(0x02)
                          characteristic.writeType =
                              android.bluetooth.BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                          @Suppress("DEPRECATION")
                          gatt.writeCharacteristic(characteristic)
                        }
                      }
                  played = written
                  detail = if (written) "alerta enviada al llavero" else "no se pudo escribir la alerta"
                }
                gatt.disconnect()
                done.countDown()
              }
            }
        val gatt =
            runCatching {
                  if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    device.connectGatt(this, false, callback, android.bluetooth.BluetoothDevice.TRANSPORT_LE)
                  } else {
                    device.connectGatt(this, false, callback)
                  }
                }
                .getOrNull()
        if (gatt == null) return false to "no se pudo conectar con el llavero"
        done.await(12, java.util.concurrent.TimeUnit.SECONDS)
        runCatching { gatt.close() }
        android.util.Log.i("FaroBLE", "servicio: sonar llavero played=$played ($detail)")
        played to detail
      }

  private fun findTrackerDevice(): android.bluetooth.BluetoothDevice? {
    val manager = getSystemService(BLUETOOTH_SERVICE) as? BluetoothManager
    val scanner = manager?.adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner ?: return null
    val found = java.util.concurrent.atomic.AtomicReference<android.bluetooth.BluetoothDevice?>()
    val callback =
        object : ScanCallback() {
          override fun onScanResult(callbackType: Int, result: ScanResult?) {
            val device = result?.device ?: return
            val name = result.scanRecord?.deviceName ?: device.name ?: ""
            if (FaroTrackerFilter.matches(result)) { // KAN-265: nombre o servicio FD44
              found.compareAndSet(null, device)
            }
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
      var waited = 0
      while (waited < 6_000 && found.get() == null) {
        Thread.sleep(250)
        waited += 250
      }
    } finally {
      runCatching { scanner.stopScan(callback) }
    }
    return found.get()
  }

  private fun reportRing(credential: String, ringId: String, played: Boolean, detail: String) {
    val body = JSONObject().put("played", played).put("detail", detail.take(180))
    val request =
        Request.Builder()
            .url(BuildConfig.API_URL.trimEnd('/') + "/v1/trackers/rings/$ringId/result")
            .header("Authorization", "Bearer $credential")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
    try {
      http.newCall(request).execute().use { response ->
        android.util.Log.i("FaroBLE", "servicio: sonido publicado http=${response.code}")
      }
    } catch (error: Exception) {
      android.util.Log.w("FaroBLE", "servicio: fallo al publicar sonido ${error.message}")
    }
  }

  private fun buildNotification(): Notification {    val manager = getSystemService(NotificationManager::class.java)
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

    /** Alerta inmediata del estandar BLE (Find Me / proximidad). */
    private val IMMEDIATE_ALERT = java.util.UUID.fromString("00002a06-0000-1000-8000-00805f9b34fb")
    private val IMMEDIATE_ALERT_SERVICE =
        java.util.UUID.fromString("00001802-0000-1000-8000-00805f9b34fb")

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
