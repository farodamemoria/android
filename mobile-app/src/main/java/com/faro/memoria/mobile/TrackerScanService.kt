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
    if (!result.first && result.second.startsWith("llavero no detectado")) {
      // KAN-266: el P27 solo anuncia a ratos; si aun no se anuncia, la peticion sigue pendiente
      // y se reintentara en el siguiente ciclo (hasta que el backend la marque vencida).
      android.util.Log.i("FaroBLE", "servicio: llavero aun no anunciado; el sonido queda pendiente")
      return
    }
    for (index in 0 until pending.length()) {
      val ringId = pending.optJSONObject(index)?.optString("id").orEmpty()
      if (ringId.isBlank()) continue
      reportRing(credential, ringId, result.first, result.second)
    }
  }

  /**
   * KAN-266: puede haber varios anuncios que encajen con FD44 (falso positivo de otro accesorio).
   * Se prueban todos los candidatos y se usa el que exponga el comando de sonido.
   */
  private fun ringTracker(): Pair<Boolean, String> =
      synchronized(gate) {
        val devices = findTrackerDevices()
        if (devices.isEmpty()) return false to "llavero no detectado"
        var lastDetail = "sin respuesta del llavero"
        for (device in devices) {
          val result = ringDevice(device)
          if (result.first) return result
          lastDetail = result.second
        }
        false to lastDetail
      }

  /** Intenta hacer sonar UN dispositivo concreto (alerta inmediata 0x2A06 o DULT). */
  private fun ringDevice(device: android.bluetooth.BluetoothDevice): Pair<Boolean, String> {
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
                // 1) Alerta inmediata clasica (0x2A06). 2) Accesorios Google Find My Device (DULT):
                //    escribir 0x00 0x03 en 8e0c0001-... inicia el sonido (protocolo DULT).
                val immediateAlert =
                    gatt.getService(IMMEDIATE_ALERT_SERVICE)?.getCharacteristic(IMMEDIATE_ALERT)
                        ?: gatt.services
                            .flatMap { it.characteristics }
                            .firstOrNull { it.uuid == IMMEDIATE_ALERT }
                val dultControl =
                    gatt.getService(DULT_SERVICE)?.getCharacteristic(DULT_CHARACTERISTIC)
                        ?: gatt.services
                            .flatMap { it.characteristics }
                            .firstOrNull { it.uuid == DULT_CHARACTERISTIC }
                val characteristic = immediateAlert ?: dultControl
                val payload =
                    if (immediateAlert != null) byteArrayOf(0x02) else byteArrayOf(0x00, 0x03)
                if (characteristic == null) {
                  detail = "el llavero no expone el comando de sonido"
                  gatt.disconnect()
                  done.countDown()
                } else {
                  // KAN-266: AirGuard activa las notificaciones de la caracteristica antes de escribir
                  // y NO desconecta hasta recibir onCharacteristicWrite (si se corta antes, el llavero no suena).
                  runCatching { gatt.setCharacteristicNotification(characteristic, true) }
                  val written: Boolean =
                      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        gatt.writeCharacteristic(
                            characteristic,
                            payload,
                            android.bluetooth.BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
                        ) == android.bluetooth.BluetoothStatusCodes.SUCCESS
                      } else {
                        @Suppress("DEPRECATION")
                        run {
                          characteristic.value = payload
                          characteristic.writeType =
                              android.bluetooth.BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                          @Suppress("DEPRECATION")
                          gatt.writeCharacteristic(characteristic)
                        }
                      }
                  val via = if (immediateAlert != null) "alerta inmediata" else "DULT (Find My Device)"
                  if (!written) {
                    detail = "no se pudo escribir el comando de sonido"
                    gatt.disconnect()
                    done.countDown()
                  } else {
                    detail = "comando enviado, esperando confirmacion ($via)"
                  }
                }
              }

              override fun onCharacteristicWrite(
                  gatt: android.bluetooth.BluetoothGatt,
                  characteristic: android.bluetooth.BluetoothGattCharacteristic,
                  status: Int,
              ) {
                played = status == android.bluetooth.BluetoothGatt.GATT_SUCCESS
                detail =
                    if (played) "sonido confirmado por el llavero"
                    else "el llavero rechazo el comando (status=$status)"
                // Mantener la conexion unos segundos para que el llavero reproduzca el sonido.
                Thread {
                      Thread.sleep(3_500)
                      runCatching { gatt.disconnect() }
                      done.countDown()
                    }
                    .start()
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
        return played to detail
  }

  private fun findTrackerDevices(): List<android.bluetooth.BluetoothDevice> {
    val manager = getSystemService(BLUETOOTH_SERVICE) as? BluetoothManager
    val scanner = manager?.adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner ?: return emptyList()
    val found = java.util.concurrent.CopyOnWriteArrayList<android.bluetooth.BluetoothDevice>()
    val callback =
        object : ScanCallback() {
          override fun onScanResult(callbackType: Int, result: ScanResult?) {
            val device = result?.device ?: return
            if (FaroTrackerFilter.matches(result) && found.none { it.address == device.address }) {
              found.add(device)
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
    if (!started) return emptyList()
    try {
      var waited = 0
      while (waited < 15_000 && found.isEmpty()) {
        Thread.sleep(250)
        waited += 250
      }
      // deja un margen corto para captar otros candidatos (p. ej. otro accesorio con FD44)
      Thread.sleep(1_500)
    } finally {
      runCatching { scanner.stopScan(callback) }
    }
    return found.toList()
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

    // KAN-266: servicio "accessory non-owner" del protocolo DULT (accesorios Google Find My Device).
    private val DULT_SERVICE =
        java.util.UUID.fromString("15190001-12f4-c226-88ed-2ac5579f2a85")
    private val DULT_CHARACTERISTIC =
        java.util.UUID.fromString("8e0c0001-1d68-fb92-bf61-48377421680e")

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
