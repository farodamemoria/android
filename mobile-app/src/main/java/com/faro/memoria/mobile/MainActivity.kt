package com.faro.memoria.mobile

import android.Manifest
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.io.File
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : ComponentActivity() {
  private lateinit var controller: MobileVoiceController
  private lateinit var locationAnswers: MobileLocationAnswerCoordinator
  private lateinit var status: TextView
  private lateinit var devices: TextView
  private lateinit var subtitle: TextView
  private lateinit var toggle: Button
  private lateinit var preview: ImageView
  private lateinit var previewHint: TextView
  private lateinit var pairingCode: EditText
  private lateinit var pair: Button
  private lateinit var pairingCard: LinearLayout
  private lateinit var cameraOverlay: FrameLayout
  private lateinit var cameraPreviewView: PreviewView
  private lateinit var shutterButton: Button
  private lateinit var imageOverlay: FrameLayout
  private lateinit var mapsButton: Button
  private lateinit var imageView: ImageView
  private lateinit var imageCaption: TextView
  private val uiHandler = Handler(Looper.getMainLooper())
  private var hideImageRunnable: Runnable? = null
  private var imageCapture: ImageCapture? = null
  private var cameraProvider: ProcessCameraProvider? = null
  private val http = DohDns.install(OkHttpClient.Builder()).build()
  private val preferences by lazy { getSharedPreferences("faro-mobile", MODE_PRIVATE) }
  private lateinit var notificationsButton: Button
  private lateinit var bleButton: Button
  private var bleScanning = false
  private val trackerScanLock = Any()
  private var listening = false
  private val cameraGate = CameraCaptureGate()
  private var autoCapturePending = false

  private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
    if (granted[Manifest.permission.RECORD_AUDIO] == true) startFaro() else status.text = "El micrófono es necesario"
  }

  private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val deep = ContextCompat.getColor(this, R.color.faro_deep)
    val green = ContextCompat.getColor(this, R.color.faro_green)
    val muted = ContextCompat.getColor(this, R.color.faro_muted)
    val cream = ContextCompat.getColor(this, R.color.faro_cream)

    status = TextView(this).apply {
      text = "Faro está en pausa"
      textSize = 19f
      setTextColor(deep)
      typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    devices = TextView(this).apply {
      text = "Comprobando dispositivos…"
      textSize = 12.5f
      setTextColor(muted)
      setLineSpacing(dp(3).toFloat(), 1f)
    }
    subtitle = TextView(this).apply {
      textSize = 17f
      setTextColor(cream)
      background = ContextCompat.getDrawable(this@MainActivity, R.drawable.chip_deep)
      gravity = Gravity.CENTER
      setPadding(dp(20), dp(14), dp(20), dp(14))
      visibility = View.GONE
    }
    toggle = Button(this).apply {
      text = "Hablar con Faro"
      isAllCaps = false
      textSize = 17f
      setTextColor(Color.WHITE)
      typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
      background = ContextCompat.getDrawable(this@MainActivity, R.drawable.button_primary)
      backgroundTintList = null
      minHeight = dp(58)
      setOnClickListener { if (listening) stopFaro() else requestStart() }
    }
    preview = ImageView(this).apply {
      adjustViewBounds = true
      scaleType = ImageView.ScaleType.CENTER_CROP
      setBackgroundColor(Color.TRANSPARENT)
    }
    previewHint = TextView(this).apply {
      text = "La cámara está en pausa\n\nPide una foto durante la conversación o usa el botón de abajo."
      textSize = 15f
      setTextColor(muted)
      gravity = Gravity.CENTER
      setPadding(dp(24), dp(24), dp(24), dp(24))
    }
    val previewBox = FrameLayout(this).apply {
      background = ContextCompat.getDrawable(this@MainActivity, R.drawable.preview_bg)
      clipToOutline = true
      addView(preview, FrameLayout.LayoutParams(-1, -1))
      addView(previewHint, FrameLayout.LayoutParams(-1, -1))
    }
    pairingCode = EditText(this).apply {
      hint = "Código de emparejamiento"
      textSize = 16f
      setTextColor(deep)
      setHintTextColor(muted)
      background = ContextCompat.getDrawable(this@MainActivity, R.drawable.input_bg)
      setPadding(dp(16), dp(12), dp(16), dp(12))
      gravity = Gravity.CENTER
      isAllCaps = true
    }
    pair = Button(this).apply {
      text = "Emparejar este móvil"
      isAllCaps = false
      textSize = 15f
      setTextColor(green)
      typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
      background = ContextCompat.getDrawable(this@MainActivity, R.drawable.button_secondary)
      backgroundTintList = null
      minHeight = dp(52)
      setOnClickListener { claimPairing() }
    }
    pairingCard = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      background = ContextCompat.getDrawable(this@MainActivity, R.drawable.card_soft)
      setPadding(dp(18), dp(16), dp(18), dp(16))
      addView(TextView(this@MainActivity).apply {
        text = "CONECTAR ESTE MÓVIL"
        textSize = 11f
        letterSpacing = 0.12f
        setTextColor(green)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
      })
      addView(pairingCode, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
      addView(pair, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
    }
    val photo = Button(this).apply {
      text = "Hacer foto con el móvil"
      isAllCaps = false
      textSize = 15f
      setTextColor(green)
      typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
      background = ContextCompat.getDrawable(this@MainActivity, R.drawable.button_secondary)
      backgroundTintList = null
      minHeight = dp(54)
      setOnClickListener { autoCapturePending = false; if (cameraGate.beginUser()) showCameraOverlay() }
    }
    // KAN-152: leer notificaciones y llamadas en voz alta.
    notificationsButton = Button(this).apply {
      isAllCaps = false
      textSize = 14f
      setTextColor(deep)
      typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
      background = ContextCompat.getDrawable(this@MainActivity, R.drawable.button_secondary)
      backgroundTintList = null
      minHeight = dp(48)
      setOnClickListener { toggleNotifications() }
    }
    updateNotificationsButton()
    // KAN-185: diagnostico del llavero BLE.
    bleButton = Button(this).apply {
      text = "Diagnóstico llavero BLE"
      isAllCaps = false
      textSize = 14f
      setTextColor(deep)
      typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
      background = ContextCompat.getDrawable(this@MainActivity, R.drawable.button_secondary)
      backgroundTintList = null
      minHeight = dp(48)
      setOnClickListener { requestBleDiagnostics() }
    }
    val logo = TextView(this).apply {
      text = "F"
      textSize = 22f
      setTextColor(Color.WHITE)
      gravity = Gravity.CENTER
      background = ContextCompat.getDrawable(this@MainActivity, R.drawable.circle_logo)
      typeface = Typeface.create("serif", Typeface.BOLD)
    }
    val headerText = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(dp(12), 0, 0, 0)
      addView(TextView(this@MainActivity).apply {
        text = "Faro Móvil"
        textSize = 25f
        setTextColor(deep)
        typeface = Typeface.create("serif", Typeface.BOLD)
      })
      addView(TextView(this@MainActivity).apply {
        text = "Compañía y memoria, sin gafas"
        textSize = 12f
        setTextColor(muted)
      })
    }
    val header = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      addView(logo, LinearLayout.LayoutParams(dp(52), dp(52)))
      addView(headerText)
    }
    val statusCard = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      background = ContextCompat.getDrawable(this@MainActivity, R.drawable.card_white)
      setPadding(dp(18), dp(16), dp(18), dp(16))
      addView(status)
      addView(devices, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
    }
    val footer = TextView(this).apply {
      text = "Faro da Memoria · cuidado y compañía"
      textSize = 11f
      setTextColor(muted)
      gravity = Gravity.CENTER
      setPadding(0, dp(8), 0, 0)
    }
    val layout = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_screen)
      setPadding(dp(20), dp(12), dp(20), dp(12))
      addView(header)
      addView(statusCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(18) })
      addView(pairingCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })
      addView(previewBox, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(16); bottomMargin = dp(14) })
      addView(subtitle, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
      addView(toggle, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
      addView(photo, LinearLayout.LayoutParams(-1, -2))
      addView(notificationsButton, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
      addView(bleButton, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
      addView(footer)
    }
    cameraPreviewView = PreviewView(this)
    shutterButton = Button(this).apply {
      text = "Hacer foto"
      isAllCaps = false
      textSize = 16f
      setTextColor(Color.WHITE)
      background = ContextCompat.getDrawable(this@MainActivity, R.drawable.button_primary)
      backgroundTintList = null
      setPadding(dp(36), dp(14), dp(36), dp(14))
      setOnClickListener { takePhoto() }
    }
    val cancelCamera = Button(this).apply {
      text = "Cancelar"
      isAllCaps = false
      textSize = 14f
      setTextColor(deep)
      background = ContextCompat.getDrawable(this@MainActivity, R.drawable.button_overlay)
      backgroundTintList = null
      setPadding(dp(20), dp(10), dp(20), dp(10))
      setOnClickListener { closeCamera(cancelled = true) }
    }
    cameraOverlay = FrameLayout(this).apply {
      visibility = View.GONE
      setBackgroundColor(Color.rgb(10, 20, 22))
      addView(cameraPreviewView, FrameLayout.LayoutParams(-1, -1))
      addView(shutterButton, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(120) })
      addView(cancelCamera, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { topMargin = dp(60); rightMargin = dp(24) })
    }
    imageView = ImageView(this).apply {
      scaleType = ImageView.ScaleType.FIT_CENTER
      adjustViewBounds = true
      setBackgroundColor(Color.BLACK)
      contentDescription = "Imagen mostrada por Faro"
    }
    imageCaption = TextView(this).apply {
      textSize = 15f
      setTextColor(Color.WHITE)
      gravity = Gravity.CENTER
      setPadding(dp(20), dp(12), dp(20), dp(12))
      setBackgroundColor(Color.argb(170, 0, 0, 0))
    }
    val closeImage = Button(this).apply {
      text = "Cerrar"
      isAllCaps = false
      textSize = 14f
      setTextColor(deep)
      background = ContextCompat.getDrawable(this@MainActivity, R.drawable.button_overlay)
      backgroundTintList = null
      setPadding(dp(20), dp(10), dp(20), dp(10))
      setOnClickListener { hideImage() }
    }
    // KAN-259: si Faro ensena un mapa, se ofrece abrirlo en Google Maps.
    mapsButton = Button(this).apply {
      text = "Abrir en Maps"
      isAllCaps = false
      textSize = 14f
      visibility = View.GONE
      setTextColor(deep)
      background = ContextCompat.getDrawable(this@MainActivity, R.drawable.button_overlay)
      backgroundTintList = null
      setPadding(dp(20), dp(10), dp(20), dp(10))
    }
    imageOverlay = FrameLayout(this).apply {
      visibility = View.GONE
      setBackgroundColor(Color.BLACK)
      addView(imageView, FrameLayout.LayoutParams(-1, -1))
      addView(imageCaption, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(96) })
      addView(mapsButton, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START).apply { bottomMargin = dp(36); leftMargin = dp(20) })
      addView(closeImage, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { topMargin = dp(40); rightMargin = dp(20) })
    }
    val root = FrameLayout(this).apply {
      addView(layout, FrameLayout.LayoutParams(-1, -1))
      addView(cameraOverlay, FrameLayout.LayoutParams(-1, -1))
      addView(imageOverlay, FrameLayout.LayoutParams(-1, -1))
    }
    setContentView(root)
    androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(layout) { view, insets ->
      val bars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
      view.setPadding(dp(20), dp(12) + bars.top, dp(20), dp(12) + bars.bottom)
      insets
    }
    androidx.core.view.ViewCompat.requestApplyInsets(layout)
    initCamera()
    controller = MobileVoiceController(
      this,
      { preferences.getString("device_credential", "").orEmpty() },
      { message -> runOnUiThread {
        status.text = message
        if (message.contains("pausa", ignoreCase = true)) {
          listening = false
          toggle.text = "Hablar con Faro"
          window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
      } },
      { callId -> runOnUiThread { onCameraRequested(callId) } },
      { callId -> locationAnswers.answer(callId) },
      { text -> runOnUiThread { subtitle.text = text; subtitle.visibility = View.VISIBLE } },
      { payload -> runOnUiThread { showImage(payload) } },
    )
    locationAnswers = MobileLocationAnswerCoordinator(
      this,
      { preferences.getString("device_credential", "").orEmpty() },
      { result -> controller.submitLocationAnswer(result) },
    )
    updatePairingState()
    startDeviceStatusPolling()
    startLiveViewPolling()
    startTrackerScanLoop()
    // KAN-259: la escucha de peticiones vive en el servicio en primer plano.
    if (preferences.getString("device_credential", "").orEmpty().isNotBlank()) {
      runCatching { TrackerScanService.start(this) }
    }
  }

  private fun initCamera() {
    val providerFuture = ProcessCameraProvider.getInstance(this)
    providerFuture.addListener({
      cameraProvider = runCatching { providerFuture.get() }.getOrNull()
    }, ContextCompat.getMainExecutor(this))
  }

  /** KAN-145: cámara integrada (CameraX) para no perder la sesión de voz al hacer la foto. */
  private fun showCameraOverlay() {
    cameraOverlay.visibility = android.view.View.VISIBLE
    shutterButton.isEnabled = false
    cameraPreviewView.previewStreamState.observe(this) { state ->
      val streaming = state == PreviewView.StreamState.STREAMING
      shutterButton.isEnabled = streaming
      if (streaming && autoCapturePending) {
        autoCapturePending = false
        cameraPreviewView.postDelayed({ takePhoto() }, 400)
      }
    }
    val provider = cameraProvider ?: return
    val cameraPreview = Preview.Builder().build().also { it.setSurfaceProvider(cameraPreviewView.surfaceProvider) }
    imageCapture = ImageCapture.Builder()
        .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
        .build()
    try {
      provider.unbindAll()
      provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, cameraPreview, imageCapture)
    } catch (error: Exception) {
      cameraOverlay.visibility = android.view.View.GONE
      status.text = "No he podido abrir la cámara"
      cameraGate.finish()?.let { pending -> controller.submitCameraError(pending, "No he podido abrir la cámara") }
    }
  }

  private fun takePhoto() {
    if (!shutterButton.isEnabled) return
    val capture = imageCapture ?: return
    val file = File(cacheDir, "faro-photo.jpg")
    val output = ImageCapture.OutputFileOptions.Builder(file).build()
    capture.takePicture(output, ContextCompat.getMainExecutor(this), object : ImageCapture.OnImageSavedCallback {
      override fun onImageSaved(results: ImageCapture.OutputFileResults) = finishPhoto(file, null)
      override fun onError(exception: ImageCaptureException) = finishPhoto(null, exception.message ?: "erro")
    })
  }

  private fun finishPhoto(file: File?, errorMessage: String?) {
    val callId = cameraGate.finish()
    cameraOverlay.visibility = android.view.View.GONE
    cameraProvider?.unbindAll()
    if (errorMessage != null) {
      status.text = "No he podido hacer la foto"
      callId?.let { controller.submitCameraError(it, "No he podido hacer la foto") }
      return
    }
    if (file == null) return
    preview.setImageBitmap(BitmapFactory.decodeFile(file.absolutePath))
    previewHint.visibility = android.view.View.GONE
    callId?.let { controller.submitImage(it, compressJpegForSend(file)) }
  }

  /** KAN-150: reduce la foto antes de enviarla (evita superar el limite del socket/backend). */
  private fun compressJpegForSend(file: java.io.File, maxDimension: Int = 1280, quality: Int = 75): ByteArray {
    return try {
      val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
      BitmapFactory.decodeFile(file.absolutePath, bounds)
      var sample = 1
      val maxSide = maxOf(bounds.outWidth, bounds.outHeight)
      while (maxSide / sample > maxDimension) sample *= 2
      val options = BitmapFactory.Options().apply { inSampleSize = sample }
      val bitmap = BitmapFactory.decodeFile(file.absolutePath, options) ?: return file.readBytes()
      val stream = java.io.ByteArrayOutputStream()
      bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, quality, stream)
      bitmap.recycle()
      stream.toByteArray()
    } catch (error: Exception) {
      file.readBytes()
    }
  }

  private fun closeCamera(cancelled: Boolean) {
    val callId = cameraGate.finish()
    cameraOverlay.visibility = android.view.View.GONE
    cameraProvider?.unbindAll()
    if (cancelled && callId != null) controller.submitCameraError(callId, "El usuario canceló la foto")
  }

  private fun showImage(payload: String) {
    val json = runCatching { JSONObject(payload) }.getOrNull() ?: return
    val url = json.optString("url").trim()
    val base64 = json.optString("image_base64").trim()
    val caption = json.optString("caption").trim()
    val seconds = json.optInt("duration_seconds", 20).coerceIn(5, 120)
    imageView.setImageDrawable(null)
    imageCaption.text = caption
    imageCaption.visibility = if (caption.isBlank()) View.GONE else View.VISIBLE
    // KAN-259: boton "Abrir en Maps" cuando la imagen es un mapa con coordenadas.
    val mapsLink = mapsLinkFor(url)
    if (mapsLink != null) {
      mapsButton.visibility = View.VISIBLE
      mapsButton.setOnClickListener {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(mapsLink))) }
        hideImage()
      }
    } else {
      mapsButton.visibility = View.GONE
      mapsButton.setOnClickListener(null)
    }
    imageOverlay.visibility = View.VISIBLE
    hideImageRunnable?.let { uiHandler.removeCallbacks(it) }
    val hide = Runnable { imageOverlay.visibility = View.GONE }
    hideImageRunnable = hide
    uiHandler.postDelayed(hide, seconds * 1000L)
    when {
      base64.isNotBlank() ->
          Thread {
                val bitmap =
                    runCatching {
                          val bytes = Base64.decode(base64, Base64.DEFAULT)
                          BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        }
                        .getOrNull()
                runOnUiThread {
                  if (bitmap != null) imageView.setImageBitmap(bitmap)
                  else imageCaption.text = "No se pudo mostrar la imagen"
                }
              }
              .start()
      url.isNotBlank() ->
          Thread {
                val bitmap = loadBitmap(url)
                runOnUiThread {
                  if (bitmap != null) imageView.setImageBitmap(bitmap)
                  else imageCaption.text = "No se pudo cargar la imagen"
                }
              }
              .start()
      else -> imageCaption.text = "La IA no ha enviado ninguna imagen"
    }
  }

  private fun loadBitmap(url: String): android.graphics.Bitmap? =
      runCatching {
            val request =
                Request.Builder()
                    .url(url)
                    .apply {
                      if (url.startsWith(BuildConfig.API_URL.trimEnd('/'))) {
                        header(
                            "Authorization",
                            "Bearer ${preferences.getString("device_credential", "").orEmpty()}",
                        )
                      }
                    }
                    .build()
            http.newCall(request).execute().use { response ->
              if (!response.isSuccessful) return@use null
              response.body?.byteStream()?.use { BitmapFactory.decodeStream(it) }
            }
          }
          .getOrNull()

  private fun hideImage() {
    hideImageRunnable?.let { uiHandler.removeCallbacks(it) }
    imageOverlay.visibility = View.GONE
  }

  private fun updatePairingState() {
    val linked = preferences.getString("device_credential", "").orEmpty().isNotBlank()
    pairingCard.visibility = if (linked) View.GONE else View.VISIBLE
    if (linked) {
      status.text = "Móvil emparejado. Faro está en pausa"
      startDeviceStatusPolling()
    } else {
      devices.text = "Empareja este móvil para ver el estado de los dispositivos"
    }
  }

  private var deviceStatusThread: Thread? = null

  private fun startDeviceStatusPolling() {
    if (deviceStatusThread?.isAlive == true) return
    deviceStatusThread =
        Thread {
              while (!isFinishing) {
                val credential = preferences.getString("device_credential", "").orEmpty()
                if (credential.isNotBlank()) {
                  sendHeartbeat(credential)
                  val text = fetchDeviceSummary(credential)
                  runOnUiThread { if (!isFinishing) devices.text = text }
                }
                try {
                  Thread.sleep(60_000)
                } catch (interrupted: InterruptedException) {
                  return@Thread
                }
              }
            }
            .also { it.start() }
  }

  // KAN-209: transmision en directo desde el portal.
  private var liveViewThread: Thread? = null

  @Volatile private var liveViewBusy = false

  private fun startLiveViewPolling() {
    if (liveViewThread?.isAlive == true) return
    liveViewThread =
        Thread {
              while (!isFinishing) {
                try {
                  val credential = preferences.getString("device_credential", "").orEmpty()
                  if (credential.isNotBlank() && !liveViewBusy) {
                    val viewId = fetchPendingLiveView(credential)
                    if (viewId != null) streamLiveView(credential, viewId)
                  }
                } catch (error: Exception) {
                  // sin red o sin permiso: se reintenta en el siguiente ciclo
                }
                try {
                  Thread.sleep(2000)
                } catch (interrupted: InterruptedException) {
                  return@Thread
                }
              }
            }
            .also { it.start() }
  }

  private fun fetchPendingLiveView(credential: String): String? =
      runCatching {
            val request =
                Request.Builder()
                    .url(BuildConfig.API_URL.trimEnd('/') + "/v1/live-views")
                    .header("Authorization", "Bearer $credential")
                    .get()
                    .build()
            http.newCall(request).execute().use { response ->
              if (!response.isSuccessful) return@use null
              val views = JSONArray(response.body?.string() ?: "[]")
              var found: String? = null
              for (index in 0 until views.length()) {
                val item = views.optJSONObject(index) ?: continue
                if (item.optString("source") != "phone") continue
                val status = item.optString("status")
                if (status == "pending" || status == "active") {
                  found = item.optString("id")
                  break
                }
              }
              found
            }
          }
          .getOrNull()

  private fun streamLiveView(credential: String, viewId: String) {
    liveViewBusy = true
    try {
      var failures = 0
      while (!isFinishing && failures < 3) {
        val bytes = captureLiveViewFrame() ?: break
        if (!uploadLiveFrame(credential, viewId, bytes)) failures++
        if (!liveViewStillOpen(credential, viewId)) break
        try {
          Thread.sleep(1200)
        } catch (interrupted: InterruptedException) {
          break
        }
      }
    } finally {
      liveViewBusy = false
    }
  }

  private fun liveViewStillOpen(credential: String, viewId: String): Boolean =
      runCatching {
            val request =
                Request.Builder()
                    .url(BuildConfig.API_URL.trimEnd('/') + "/v1/live-views/$viewId")
                    .header("Authorization", "Bearer $credential")
                    .get()
                    .build()
            http.newCall(request).execute().use { response ->
              if (!response.isSuccessful) return@use false
              val status = JSONObject(response.body?.string() ?: "{}").optString("status")
              status == "pending" || status == "active"
            }
          }
          .getOrDefault(false)

  private var liveCapture: ImageCapture? = null

  private fun captureLiveViewFrame(): ByteArray? {
    if (cameraOverlay.visibility == View.VISIBLE) return null
    val provider = cameraProvider ?: return null
    val latch = java.util.concurrent.CountDownLatch(1)
    var result: ByteArray? = null
    runOnUiThread {
      try {
        val capture =
            liveCapture
                ?: ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .build()
                    .also { created ->
                      provider.unbindAll()
                      provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, created)
                      liveCapture = created
                    }
        val file = File(cacheDir, "live-view.jpg")
        val options = ImageCapture.OutputFileOptions.Builder(file).build()
        capture.takePicture(
            options,
            ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageSavedCallback {
              override fun onImageSaved(results: ImageCapture.OutputFileResults) {
                result = compressJpegForSend(file, 960, 60)
                latch.countDown()
              }

              override fun onError(exception: ImageCaptureException) {
                android.util.Log.w("FaroMovil", "live view capture: ${exception.message}")
                latch.countDown()
              }
            },
        )
      } catch (error: Exception) {
        android.util.Log.w("FaroMovil", "live view bind: ${error.message}")
        latch.countDown()
      }
    }
    try {
      latch.await(6, java.util.concurrent.TimeUnit.SECONDS)
    } catch (interrupted: InterruptedException) {
      Thread.currentThread().interrupt()
    }
    return result
  }

  private fun uploadLiveFrame(credential: String, viewId: String, bytes: ByteArray): Boolean =
      runCatching {
            val request =
                Request.Builder()
                    .url(BuildConfig.API_URL.trimEnd('/') + "/v1/live-views/$viewId/frame")
                    .header("Authorization", "Bearer $credential")
                    .header("X-Faro-Device-Source", "phone")
                    .post(bytes.toRequestBody("image/jpeg".toMediaType()))
                    .build()
            http.newCall(request).execute().use { it.isSuccessful }
          }
          .getOrDefault(false)

  private fun sendHeartbeat(credential: String) {
    runCatching {
      val payload = JSONObject().put("source", "phone")
      batteryPercent()?.let { payload.put("battery_percent", it) }
      val request =
          Request.Builder()
              .url(BuildConfig.API_URL.trimEnd('/') + "/v1/devices/heartbeat")
              .header("Authorization", "Bearer $credential")
              .post(payload.toString().toRequestBody("application/json".toMediaType()))
              .build()
      http.newCall(request).execute().use { }
    }
  }

  private fun batteryPercent(): Int? {
    val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
    val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
    return if (level >= 0 && scale > 0) (level * 100 / scale).coerceIn(0, 100) else null
  }

  private fun fetchDeviceSummary(credential: String): String =
      runCatching {
            val request =
                Request.Builder()
                    .url(BuildConfig.API_URL.trimEnd('/') + "/v1/devices/summary")
                    .header("Authorization", "Bearer $credential")
                    .get()
                    .build()
            http.newCall(request).execute().use { response ->
              if (!response.isSuccessful) return@use "Estado no disponible (${response.code})"
              val json = JSONObject(response.body?.string() ?: "{}")
              val sources = json.optJSONArray("sources")
              fun sourceLine(kind: String): String {
                val item =
                    (0 until (sources?.length() ?: 0))
                        .mapNotNull { index -> sources?.optJSONObject(index) }
                        .firstOrNull { it.optString("source") == kind }
                val last = item?.optString("last_event_at")?.takeIf { it.isNotBlank() && it != "null" }
                val age = last?.let { minutesSince(it) }
                return when {
                  kind == "backend" -> "activo"
                  age == null -> "sin señal"
                  age < 15 -> "en línea"
                  else -> "hace ${formatAge(age)}"
                }
              }
              val watch = json.optJSONObject("watch")
              val watchAge = watch?.optLong("age_minutes", -1)?.takeIf { it >= 0 }
              val watchText =
                  if (watch?.optBoolean("available") == true) {
                    val heart = watch.optInt("heart_rate_bpm")
                    val oxygen = watch.optDouble("oxygen_percent", 0.0)
                    val suffix = if (watchAge != null && watchAge > 45) " · hace ${formatAge(watchAge)}" else ""
                    "$heart lpm · ${"%.0f".format(oxygen)} %$suffix"
                  } else {
                    "sin datos"
                  }
              val camera = json.optJSONObject("camera")
              val cameraText = if (camera?.optBoolean("online") == true) "en línea" else "sin señal"
              val trackers = json.optJSONArray("trackers")
              val tracker = trackers?.optJSONObject(0)
              val trackerText = tracker?.optString("name")?.ifBlank { "Llavero" } ?: "sin llavero"
              "Gafas: ${sourceLine("glasses")} · Servicio: ${sourceLine("backend")}\n" +
                  "Reloj: $watchText\n" +
                  "Cámara: $cameraText · Portal: ${sourceLine("portal")} · Móvil: ${sourceLine("phone")}\n" +
                  "Llavero: $trackerText"
            }
          }
          .getOrElse { "Estado no disponible" }

  private fun minutesSince(iso: String): Long? =
      runCatching {
            java.time.Duration.between(java.time.Instant.parse(iso), java.time.Instant.now())
                .toMinutes()
                .coerceAtLeast(0)
          }
          .getOrNull()

  private fun formatAge(minutes: Long): String {
    if (minutes < 60) return "$minutes min"
    val hours = minutes / 60
    if (hours < 24) return "$hours h"
    return "${hours / 24} d"
  }

  private fun claimPairing() {
    val code = pairingCode.text.toString().trim().uppercase()
    if (code.length != 8) { status.text = "Introduce el código de ocho caracteres"; return }
    status.text = "Emparejando el móvil…"
    pair.isEnabled = false
    Thread {
      val result = runCatching {
        val body = JSONObject().put("code", code).toString()
          .toRequestBody("application/json".toMediaType())
        val request = Request.Builder().url("${BuildConfig.API_URL}/v1/pairing/claim").post(body).build()
        http.newCall(request).execute().use { response ->
          if (!response.isSuccessful) error("pairing rejected")
          JSONObject(response.body?.string().orEmpty()).getString("device_credential")
        }
      }
      runOnUiThread {
        pair.isEnabled = true
        result.onSuccess { credential ->
          preferences.edit().putString("device_credential", credential).apply()
          runCatching { TrackerScanService.start(this@MainActivity) }
          pairingCode.text.clear()
          pairingCode.clearFocus()
          getSystemService(InputMethodManager::class.java)
            .hideSoftInputFromWindow(pairingCode.windowToken, 0)
          updatePairingState()
        }.onFailure { status.text = "El código no es válido o ha caducado" }
      }
    }.start()
  }

  /** KAN-68: abre la cámara una sola vez por petición; el resto se responden sin reabrirla. */
  private fun onCameraRequested(callId: String) {
    if (!cameraGate.beginAuto(callId)) {
      controller.submitCameraError(callId, "No puedo abrir la cámara ahora")
      return
    }
    autoCapturePending = true
    showCameraOverlay()
  }

  private fun notificationsAllowed(): Boolean {
    val enabled =
        android.provider.Settings.Secure.getString(contentResolver, "enabled_notification_listeners")
            .orEmpty()
    return enabled.contains(packageName)
  }

  private fun updateNotificationsButton() {
    if (!::notificationsButton.isInitialized) return
    val on = preferences.getBoolean("read_notifications", true) && notificationsAllowed()
    notificationsButton.text =
        if (on) "Notificaciones en voz alta: SÍ" else "Notificaciones en voz alta: NO"
  }

  /** KAN-152: activa la lectura de notificaciones y llamadas (necesita permiso del usuario). */
  private fun toggleNotifications() {
    val current = preferences.getBoolean("read_notifications", true)
    if (notificationsAllowed()) {
      preferences.edit().putBoolean("read_notifications", !current).apply()
      updateNotificationsButton()
      status.text =
          if (!current) "Leeré las notificaciones en voz alta" else "No leeré las notificaciones"
      return
    }
    preferences.edit().putBoolean("read_notifications", true).apply()
    runCatching {
      startActivity(android.content.Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"))
    }.onFailure {
      status.text = "Abre Ajustes > Acceso a notificaciones y activa Faro Móvil"
    }
  }

  override fun onResume() {
    super.onResume()
    updateNotificationsButton()
  }

  private val blePermissionLauncher =
      registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted.values.all { it }) startBleScan()
        else status.text = "Permiso de Bluetooth necesario para buscar el llavero"
      }

  private fun blePermissionsNeeded(): Array<String> =
      if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
        arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
      } else {
        arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
      }

  private fun requestBleDiagnostics() {
    val missing =
        blePermissionsNeeded().filter {
          ContextCompat.checkSelfPermission(this, it) !=
              android.content.pm.PackageManager.PERMISSION_GRANTED
        }
    if (missing.isNotEmpty()) {
      blePermissionLauncher.launch(missing.toTypedArray())
      return
    }
    startBleScan()
  }

  private fun startBleScan() {
    if (bleScanning) return
    val manager = getSystemService(BLUETOOTH_SERVICE) as? BluetoothManager
    val adapter = manager?.adapter
    if (adapter == null || !adapter.isEnabled) {
      status.text = "Activa el Bluetooth para buscar el llavero"
      return
    }
    val scanner = adapter.bluetoothLeScanner
    if (scanner == null) {
      status.text = "Este móvil no puede escanear BLE"
      return
    }
    bleScanning = true
    status.text = "Buscando llaveros BLE (15 s)…"
    val found = sortedSetOf<String>()
    val callback =
        object : ScanCallback() {
          override fun onScanResult(callbackType: Int, result: ScanResult?) {
            val device = result?.device
            val record = result?.scanRecord
            val name = record?.deviceName ?: device?.name ?: ""
            val address = device?.address ?: "?"
            // KAN-265: el P27 rota la MAC y anuncia sin nombre; se registran UUID y datos para identificarlo.
            val uuids = record?.serviceUuids?.joinToString(",") { it.toString() } ?: ""
            val serviceData = record?.serviceData?.keys?.joinToString(",") { it.toString() } ?: ""
            val serviceValues =
                record?.serviceData?.entries?.joinToString(",") { entry ->
                  "%s=%s".format(
                      entry.key.toString().substring(4, 8),
                      android.util.Base64.encodeToString(entry.value, 0).trim(),
                  )
                } ?: ""
            val manufacturer = record?.manufacturerSpecificData
            val mfr =
                if (manufacturer != null && manufacturer.size() > 0) {
                  (0 until manufacturer.size()).joinToString(",") { index ->
                    "%04X=%s".format(
                        manufacturer.keyAt(index),
                        android.util.Base64.encodeToString(manufacturer.valueAt(index), 0).trim(),
                    )
                  }
                } else ""
            val entry =
                "name=$name address=$address rssi=${result?.rssi} uuids=[$uuids] svcData=[$serviceData] svcVals=[$serviceValues] mfr=[$mfr]"
            if (found.add(entry)) {
              android.util.Log.i("FaroBLE", entry)
            }
          }

          override fun onScanFailed(errorCode: Int) {
            android.util.Log.w("FaroBLE", "scan failed error=$errorCode")
            bleScanning = false
          }
        }
    val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
    runCatching { scanner.startScan(null, settings, callback) }
    Handler(Looper.getMainLooper())
        .postDelayed(
            {
              runCatching { scanner.stopScan(callback) }
              bleScanning = false
              status.text = "Escaneo terminado (${found.size} anuncios). Mira el registro."
              android.util.Log.i("FaroBLE", "scan done count=${found.size}")
            },
            15_000,
        )
  }

  // KAN-185: escaneo periodico del llavero BLE y actualizacion de su posicion conocida.
  private var trackerScanThread: Thread? = null
  private val trackerAddress = "56:4F:EB:B4:6D:A2"
  private val trackerName = "Micflip P27"

  private fun startTrackerScanLoop() {
    if (trackerScanThread?.isAlive == true) return
    trackerScanThread =
        Thread {
              while (!isFinishing) {
                try {
                  val credential = preferences.getString("device_credential", "").orEmpty()
                  if (credential.isNotBlank()) scanTrackerOnce(credential)
                } catch (error: Exception) {
                  android.util.Log.w("FaroBLE", "tracker scan error: ${error.message}")
                }
                try {
                  Thread.sleep(180_000)
                } catch (interrupted: InterruptedException) {
                  return@Thread
                }
              }
            }
            .also { it.start() }
  }

  private fun scanTrackerOnce(credential: String) {
    val manager = getSystemService(BLUETOOTH_SERVICE) as? BluetoothManager
    val scanner = manager?.adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner ?: return
    var bestRssi: Int? = null
    val callback =
        object : ScanCallback() {
          override fun onScanResult(callbackType: Int, result: ScanResult?) {
            val device = result?.device ?: return
            val name = result.scanRecord?.deviceName ?: device.name ?: ""
            // KAN-265: tambien por servicio FD44 (fuera del modo emparejamiento no hay nombre ni MAC fija).
            val match = FaroTrackerFilter.matches(name, device.address, result.scanRecord)
            if (match) bestRssi = maxOf(bestRssi ?: Int.MIN_VALUE, result.rssi)
          }
        }
    runOnUiThread {
      runCatching {
        scanner.startScan(
            null,
            ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
            callback,
        )
      }
    }
    try {
      Thread.sleep(8_000)
    } catch (interrupted: InterruptedException) {
      runOnUiThread { runCatching { scanner.stopScan(callback) } }
      return
    }
    runOnUiThread { runCatching { scanner.stopScan(callback) } }
    val rssi = bestRssi
    if (rssi == null) {
      // Sin señal no se borra la ultima posicion conocida: solo se informa en el escaneo.
      android.util.Log.i("FaroBLE", "llavero no detectado; se conserva la ultima posicion")
      return
    }
    val status = if (rssi >= -80) "near" else "far"
    val place = "cerca del móvil ($rssi dBm)"
    android.util.Log.i("FaroBLE", "tracker status=$status place=$place")
    postTrackerStatus(credential, status, place)
  }

  /**
   * KAN-259: comprobacion bajo demanda desde el portal ("Probar ahora" en Dispositivos).
   * Cada 15 s se pregunta al backend si hay peticiones; si las hay, se escanea y se responde.
   */
  private var scanRequestThread: Thread? = null

  private fun startScanRequestLoop() {
    if (scanRequestThread?.isAlive == true) return
    scanRequestThread =
        Thread {
              while (!isFinishing) {
                try {
                  val credential = preferences.getString("device_credential", "").orEmpty()
                  if (credential.isNotBlank()) pollPendingScans(credential)
                } catch (error: Exception) {
                  android.util.Log.w("FaroBLE", "scan request error: ${error.message}")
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

  /** KAN-259: en movil la resolucion DNS de api.loginea.com falla a ratos; reintenta. */
  private fun <T> withNetworkRetry(attempts: Int = 3, block: () -> T?): T? {
    var lastError: Exception? = null
    for (index in 0 until attempts) {
      try {
        return block()
      } catch (error: Exception) {
        lastError = error
        android.util.Log.w("FaroBLE", "red fallo (intento ${index + 1}): ${error.message}")
        try {
          Thread.sleep(2_000L * (index + 1))
        } catch (interrupted: InterruptedException) {
          return null
        }
      }
    }
    android.util.Log.w("FaroBLE", "red no disponible: ${lastError?.message}")
    return null
  }

  private fun pollPendingScans(credential: String) {
    val request =
        Request.Builder()
            .url(BuildConfig.API_URL.trimEnd('/') + "/v1/trackers/scans/pending")
            .header("Authorization", "Bearer $credential")
            .get()
            .build()
    val pending =
        withNetworkRetry {
          http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
              android.util.Log.w("FaroBLE", "pending scans http=${response.code}")
              null
            } else {
              JSONArray(response.body?.string() ?: "[]")
            }
          }
        } ?: return
    if (pending.length() == 0) return
    android.util.Log.i("FaroBLE", "portal pide comprobar el llavero (${pending.length()})")
    val rssi = scanTrackerRssi()
    for (index in 0 until pending.length()) {
      val scanId = pending.optJSONObject(index)?.optString("id").orEmpty()
      if (scanId.isBlank()) continue
      reportScanResult(credential, scanId, rssi != null, rssi)
    }
    if (rssi != null) postTrackerStatus(credential, "near", "cerca del movil ($rssi dBm)")
  }

  private fun reportScanResult(credential: String, scanId: String, found: Boolean, rssi: Int?) {
    val body = JSONObject().put("found", found)
    if (found && rssi != null) {
      body.put("rssi", rssi).put("device_name", trackerName)
    }
    val request =
        Request.Builder()
            .url(BuildConfig.API_URL.trimEnd('/') + "/v1/trackers/scans/$scanId/result")
            .header("Authorization", "Bearer $credential")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
    var code = -1
    for (attempt in 1..3) {
      code =
          try {
            http.newCall(request).execute().use { it.code }
          } catch (error: Exception) {
            android.util.Log.w(
                "FaroBLE",
                "fallo al publicar el resultado (intento $attempt): ${error.message}",
            )
            -1
          }
      if (code in 200..299) break
      try {
        Thread.sleep(3_000)
      } catch (interrupted: InterruptedException) {
        break
      }
    }
    android.util.Log.i("FaroBLE", "resultado comprobacion llavero: found=$found rssi=$rssi http=$code")
  }

  private fun scanTrackerRssi(): Int? =
      synchronized(TrackerScanService.gate) {
        val manager = getSystemService(BLUETOOTH_SERVICE) as? BluetoothManager
        val scanner = manager?.adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner ?: return null
        var bestRssi: Int? = null
        val callback =
            object : ScanCallback() {
              override fun onScanResult(callbackType: Int, result: ScanResult?) {
                val device = result?.device ?: return
                val name = result.scanRecord?.deviceName ?: device.name ?: ""
                val match =
                    name.contains(trackerName, ignoreCase = true) ||
                        device.address.equals(trackerAddress, ignoreCase = true)
                if (match) bestRssi = maxOf(bestRssi ?: Int.MIN_VALUE, result.rssi)
              }

              override fun onScanFailed(errorCode: Int) {
                android.util.Log.w("FaroBLE", "scan fallido error=$errorCode")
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
        if (!started) {
          android.util.Log.w("FaroBLE", "no se pudo iniciar el escaneo del llavero")
          return null
        }
        try {
          Thread.sleep(8_000)
        } catch (interrupted: InterruptedException) {
          runCatching { scanner.stopScan(callback) }
          return null
        }
        runCatching { scanner.stopScan(callback) }
        android.util.Log.i("FaroBLE", "escaneo llavero terminado rssi=$bestRssi")
        bestRssi
      }

  private fun postTrackerStatus(credential: String, status: String, place: String) {
    val trackerId =
        runCatching {
              val request =
                  Request.Builder()
                      .url(BuildConfig.API_URL.trimEnd('/') + "/v1/trackers")
                      .header("Authorization", "Bearer $credential")
                      .get()
                      .build()
              http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val trackers = JSONArray(response.body?.string() ?: "[]")
                var found: String? = null
                for (index in 0 until trackers.length()) {
                  val item = trackers.optJSONObject(index) ?: continue
                  val name = item.optString("name").lowercase()
                  if (item.optString("kind") == "keys" || name.contains("llave")) {
                    found = item.optString("id")
                    break
                  }
                }
                found
              }
            }
            .getOrNull() ?: return
    val body = JSONObject().put("status", status).put("place", place).put("source", "ble")
    val location = lastKnownLocation()
    if (location != null) {
      body.put("latitude", location.first)
      body.put("longitude", location.second)
      body.put("location_accuracy_meters", location.third.toDouble())
    }
    runCatching {
      val request =
          Request.Builder()
              .url(BuildConfig.API_URL.trimEnd('/') + "/v1/trackers/$trackerId/status")
              .header("Authorization", "Bearer $credential")
              .post(body.toString().toRequestBody("application/json".toMediaType()))
              .build()
      http.newCall(request).execute().use { it.isSuccessful }
    }
  }

  private fun lastKnownLocation(): Triple<Double, Double, Float>? {
    val manager = getSystemService(LOCATION_SERVICE) as? android.location.LocationManager ?: return null
    var best: android.location.Location? = null
    for (provider in listOf(android.location.LocationManager.GPS_PROVIDER, android.location.LocationManager.NETWORK_PROVIDER)) {
      val current = runCatching { manager.getLastKnownLocation(provider) }.getOrNull() ?: continue
      if (best == null || current.time > best!!.time) best = current
    }
    val location = best ?: return null
    return Triple(location.latitude, location.longitude, location.accuracy)
  }

  private fun requestStart() {
    permissions.launch(arrayOf(
      Manifest.permission.RECORD_AUDIO,
      Manifest.permission.CAMERA,
      Manifest.permission.ACCESS_COARSE_LOCATION,
      Manifest.permission.ACCESS_FINE_LOCATION,
    ))
  }
  private fun startFaro() { if (controller.start()) { listening=true; toggle.text="Detener Faro"; subtitle.text=""; subtitle.visibility=android.view.View.GONE; window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); android.util.Log.i("FaroMovil", "pantalla encendida durante la conversacion") } }
  private fun stopFaro() { controller.stop(); listening=false; toggle.text="Hablar con Faro"; subtitle.text=""; subtitle.visibility=android.view.View.GONE; window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); android.util.Log.i("FaroMovil", "pantalla liberada tras la conversacion") }
  override fun onDestroy() { controller.stop(); locationAnswers.close(); cameraProvider?.unbindAll(); window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); super.onDestroy() }
}

