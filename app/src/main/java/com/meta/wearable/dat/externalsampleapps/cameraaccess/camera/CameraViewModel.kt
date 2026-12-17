/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 * All rights reserved.
 *
 * This source code is licensed under the license found in the
 * LICENSE file in the root directory of this source tree.
 */

// CameraViewModel - DAT camera lifecycle, capture, and recording
//
// Drives the camera screen by exercising the SDK's camera lifecycle as explicit steps: create and
// start a DeviceSession, add and start a Stream, capture a photo or record video, stop the stream,
// end the session. Owns the screen-scoped pieces - the DeviceSession, its Stream, the on-device
// HEVC preview decoder, and the passthrough video recorder. The UI binds to the SDK's own
// DeviceSessionState / StreamState so the sample shows the real state machine.

package com.meta.wearable.dat.externalsampleapps.cameraaccess.camera

import android.app.Application
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.PixelCopy
import android.view.Surface
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.meta.wearable.dat.camera.Camera
import com.meta.wearable.dat.camera.Stream
import com.meta.wearable.dat.camera.addCamera
import com.meta.wearable.dat.camera.types.PhotoData
import com.meta.wearable.dat.camera.types.StreamConfiguration
import com.meta.wearable.dat.camera.types.StreamState
import com.meta.wearable.dat.camera.types.VideoFrame
import com.meta.wearable.dat.camera.types.VideoQuality
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.selectors.DeviceSelector
import com.meta.wearable.dat.core.session.DeviceSession
import com.meta.wearable.dat.core.session.DeviceSessionState
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionStatus
import com.meta.wearable.dat.externalsampleapps.cameraaccess.R
import com.meta.wearable.dat.externalsampleapps.cameraaccess.BuildConfig
import com.meta.wearable.dat.externalsampleapps.cameraaccess.face.FaceAnnouncer
import com.meta.wearable.dat.externalsampleapps.cameraaccess.face.FaceRecognitionApi
import com.meta.wearable.dat.externalsampleapps.cameraaccess.face.LocalFaceDetector
import com.meta.wearable.dat.externalsampleapps.cameraaccess.stream.AmbientListeningService
import com.meta.wearable.dat.externalsampleapps.cameraaccess.stream.AudioInputHandler
import com.meta.wearable.dat.externalsampleapps.cameraaccess.stream.closeHttpClientQuietly
import com.meta.wearable.dat.externalsampleapps.cameraaccess.stream.HevcDecoder
import com.meta.wearable.dat.externalsampleapps.cameraaccess.stream.HevcParameterSetCollector
import com.meta.wearable.dat.externalsampleapps.cameraaccess.stream.OpenAiVoiceController
import com.meta.wearable.dat.externalsampleapps.cameraaccess.stream.FamilyHelpCoordinator
import com.meta.wearable.dat.externalsampleapps.cameraaccess.stream.RecordingResult
import com.meta.wearable.dat.externalsampleapps.cameraaccess.stream.StreamingService
import com.meta.wearable.dat.externalsampleapps.cameraaccess.stream.VideoRecorder
import com.meta.wearable.dat.externalsampleapps.cameraaccess.stream.VoiceConnectionState
import com.meta.wearable.dat.externalsampleapps.cameraaccess.wearables.WearablesViewModel
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.time.Duration
import java.time.Instant
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

class CameraViewModel(
    application: Application,
    private val wearablesViewModel: WearablesViewModel,
) : AndroidViewModel(application) {

  private data class FaceRecognitionOutcome(
      val success: Boolean,
      val status: String,
      val message: String,
      val displayName: String? = null,
  )

  companion object {
    private const val TAG = "CameraAccess:CameraViewModel"
    // KAN-249 QA: disparador por broadcast para probar la lectura del reloj sin voz.
    @Volatile var debugVitalsTrigger: (() -> Unit)? = null
    // A fluid preview is important because this decoded surface also supplies face-review frames.
    // Twenty-four FPS avoids the heavy motion smearing observed in the previous seven-FPS preview.
    private const val FRAME_RATE = 24
    private const val FARO_IMAGE_MAX_SIDE = 1600
    private const val KEYFRAME_WAIT_STEP_MS = 25L
    private const val KEYFRAME_WAIT_MAX_MS = 500L
    // Scene understanding does not need video-rate uploads. A fresh frame every three seconds
    // keeps the assistant visually grounded while reducing JPEG work and upstream traffic.
    private const val LIVE_VISION_FRAME_INTERVAL_MS = 3_000L
    private const val AUTOMATIC_FACE_INTERVAL_MS = 15_000L
  }

  private val deviceSelector: DeviceSelector = wearablesViewModel.deviceSelector

  private val _uiState = MutableStateFlow(CameraUiState())
  val uiState: StateFlow<CameraUiState> = _uiState.asStateFlow()

  // KAN-247: estado de reloj, camara Tapo y llavero para mostrarlo en la pantalla principal.
  private val _deviceStatus = MutableStateFlow(DeviceStatus())
  val deviceStatus: StateFlow<DeviceStatus> = _deviceStatus.asStateFlow()

  private var session: DeviceSession? = null
  private var camera: Camera? = null
  private var stream: Stream? = null

  // Recording pieces. The single compressed-HEVC stream feeds both the on-screen decoder and the
  // passthrough MP4 writer.
  private val audioInputHandler = AudioInputHandler(application)
  // KAN-249: lector de pulso/oxigeno del reloj DM56 via Health Connect.
  private val healthVitalsReader =
      com.meta.wearable.dat.externalsampleapps.cameraaccess.health.HealthVitalsReader(application)
  private val realtimePreferences =
      application.getSharedPreferences("faro-realtime", Application.MODE_PRIVATE)
  private val pairingHttpClient = OkHttpClient()
  private val openAiVoiceController =
      OpenAiVoiceController(application) {
        realtimePreferences.getString("device_credential", "").orEmpty()
      }
  private val familyHelpCoordinator = FamilyHelpCoordinator(application, viewModelScope)
  private var voiceRequested = false
  private val videoRecorder = VideoRecorder(application, viewModelScope)
  private val faceDetector = LocalFaceDetector()
  private val faceRecognitionApi =
      FaceRecognitionApi(BuildConfig.AURA_BACKEND_URL, BuildConfig.AURA_ACCESS_TOKEN)
  private val faceAnnouncer = FaceAnnouncer(application)

  // Per-frame work (byte copy, NAL parsing, MediaMuxer writes, decoder feed) runs at frame rate and
  // must stay off the main thread. A single-threaded dispatcher keeps frames serialized so the
  // MediaMuxer/MediaCodec see in-order calls from one consistent thread.
  private val frameDispatcher = Dispatchers.Default.limitedParallelism(1)

  // Guards decoder create/teardown so a frame can't bind a new decoder to a Surface that
  // setSurface(null) just released - the @Volatile refs alone can't fix that check-then-act.
  private val decoderLock = Any()

  // @Volatile: single refs shared by the frame-collector and main threads, nulled at teardown.
  @Volatile private var hevcDecoder: HevcDecoder? = null
  @Volatile private var decoderSurface: Surface? = null
  @Volatile private var latestFrameWidth = 0
  @Volatile private var latestFrameHeight = 0

  // Accumulates the stream's HEVC parameter sets (VPS/SPS/PPS) so a recording (or decoder) started
  // mid-stream can be primed with a complete format. The SDK emits the VPS once at stream start, so
  // a partial set yields an unfinalizable file ("Missing codec specific data"). Internally
  // synchronized.
  private val csdCollector = HevcParameterSetCollector()

  private var sessionStateJob: Job? = null
  private var sessionErrorJob: Job? = null
  private var videoJob: Job? = null
  private var streamStateJob: Job? = null
  private var streamErrorJob: Job? = null
  // KAN-202: si el canal DAT se cae (gafas dormidas, BT, error del runtime) reabrimos solos.
  @Volatile private var userStopRequested = false
  private var reconnectAttempts = 0
  private var visionAuditSent = false
  private var liveVisionJob: Job? = null
  private var automaticFaceJob: Job? = null
  private var liveVisionSequence = 0L
  private val faceRecognitionMutex = Mutex()

  init {
    videoRecorder.setAudioInputHandler(audioInputHandler)
    // KAN-209: atender las peticiones de transmision en directo del portal.
    startLiveViewPolling()

    // Mirror the recorder's intent/elapsed into UI state.
    viewModelScope.launch {
      videoRecorder.isRecording.collect { recording ->
        _uiState.update { it.copy(isRecording = recording) }
      }
    }
    viewModelScope.launch {
      videoRecorder.recordingElapsedSeconds.collect { seconds ->
        _uiState.update { it.copy(recordingElapsedSeconds = seconds) }
      }
    }
    // Stop a recording gracefully if the mic is interrupted (e.g. a phone call).
    viewModelScope.launch {
      audioInputHandler.wasInterrupted.collect { interrupted ->
        if (interrupted && _uiState.value.isRecording) {
          Log.w(TAG, "Audio interrupted - stopping recording")
          stopVideoRecording()
        }
      }
    }
    viewModelScope.launch {
      openAiVoiceController.state.collect { state ->
        _uiState.update { it.copy(voiceConnectionState = state) }
        if (state == VoiceConnectionState.STOPPED) visionAuditSent = false
        maybeStartVisionAudit()
        updateLiveVisionStreaming()
        updateAutomaticFaceRecognition()
      }
    }

    viewModelScope.launch {
      openAiVoiceController.error.collect { error ->
        _uiState.update { it.copy(voiceError = error) }
        if (error != null) wearablesViewModel.setRecentError(error)
      }
    }
    viewModelScope.launch {
      // KAN-201: banda de subtitulos con lo que dice Faro y lo que escucha del paciente.
      openAiVoiceController.subtitle.collect { subtitle ->
        _uiState.update { it.copy(subtitle = subtitle) }
      }
    }
    // KAN-259: imagen pedida por Faro (foto de familiar, mapa del llavero...).
    viewModelScope.launch {
      openAiVoiceController.imageOverlay.collect { overlay ->
        _uiState.update { it.copy(imageOverlay = overlay) }
      }
    }
    viewModelScope.launch {
      openAiVoiceController.cameraRequests.collect { request ->
        if (request.safetyInvestigation) {
          familyHelpCoordinator.ensureSafetyTracking()
              .onFailure { error ->
                Log.w(TAG, "Safety location unavailable; continuing with camera evidence", error)
              }
        }
        captureForFaro(request.callId)
      }
    }
    viewModelScope.launch {
      openAiVoiceController.familyHelpRequests.collect { request ->
        val evidenceJpeg =
            if (_uiState.value.isStreaming) capturePreviewSurfaceJpeg(quality = 82) else null
        Log.i(
            TAG,
            "Family help evidence prepared; photo=${evidenceJpeg != null}, bytes=${evidenceJpeg?.size ?: 0}",
        )
        familyHelpCoordinator.handle(request, evidenceJpeg)
            .onSuccess { message -> openAiVoiceController.submitFamilyHelpResult(request.callId, true, message) }
            .onFailure { error ->
              val message = error.message ?: "No se ha podido avisar a la familia"
              openAiVoiceController.submitFamilyHelpResult(request.callId, false, message)
              wearablesViewModel.setRecentError(message)
            }
      }
    }
    viewModelScope.launch {
      openAiVoiceController.currentLocationRequests.collect { request ->
        familyHelpCoordinator.answerCurrentLocation()
            .onSuccess { answer ->
              openAiVoiceController.submitCurrentLocationResult(request.callId, true, answer)
            }
            .onFailure { error ->
              val message = error.message ?: "No he podido comprobar dónde estás"
              openAiVoiceController.submitCurrentLocationResult(
                  request.callId, false, errorMessage = message,
              )
              Log.w(TAG, "Current location answer failed", error)
            }
      }
    }
    viewModelScope.launch {
      openAiVoiceController.faceRecognitionRequests.collect { request ->
        val wasStreaming = _uiState.value.isStreaming
        val outcome = recognizeFace(manual = false, announce = false)
        openAiVoiceController.submitFaceRecognitionResult(
            callId = request.callId,
            success = outcome.success,
            status = outcome.status,
            message = outcome.message,
            displayName = outcome.displayName,
        )
        if (!wasStreaming && _uiState.value.isStreaming) {
          delay(400)
          stopStreaming()
        }
      }
    }
    // KAN-249: pulso, oxigeno y pasos del reloj DM56 via Health Connect.
    viewModelScope.launch {
      openAiVoiceController.healthVitalsRequests.collect { request ->
        handleHealthVitals(request.callId)
      }
    }
    debugVitalsTrigger = {
      viewModelScope.launch {
        handleHealthVitals("debug-vitals-${System.currentTimeMillis()}")
        pushHealthVitals()
        pushDeviceHeartbeat()
      }
    }
    // KAN-247: envia las constantes del reloj al backend para que salgan en los avisos de WhatsApp.
    viewModelScope.launch {
      delay(8_000)
      while (true) {
        pushHealthVitals()
        pushDeviceHeartbeat()
        delay(5 * 60_000L)
      }
    }
    // KAN-247: refresca el estado de reloj, camara y llavero cada minuto.
    viewModelScope.launch {
      delay(4_000)
      while (true) {
        refreshDeviceStatus()
        delay(60_000L)
      }
    }
    // The receiver owns the HFP lifecycle. La voz NO se detiene si el HFP parpadea: mantenemos la
    // sesion de voz viva para que el paciente no pierda la conversacion (evita cortes).
    viewModelScope.launch {
      audioInputHandler.isHfpConnected.collect { connected ->
        if (
            connected &&
                voiceRequested &&
                _uiState.value.voiceConnectionState == VoiceConnectionState.STOPPED
        ) {
          delay(750)
          openAiVoiceController.start()
        }
      }
    }
  }

  // MARK: - Surface

  /** KAN-249: lee el reloj (Health Connect) y responde por el socket de voz. */
  private suspend fun handleHealthVitals(callId: String) {
    android.util.Log.i("FaroVitals", "request callId=$callId")
    val outcome = runCatching { healthVitalsReader.latest() }.getOrElse { error ->
      com.meta.wearable.dat.externalsampleapps.cameraaccess.health.HealthVitals(
          status = "error",
          message = "No he podido leer el reloj: ${error.message}",
      )
    }
    android.util.Log.i(
        "FaroVitals",
        "result success=${outcome.success} status=${outcome.status} message=${outcome.message}",
    )
    openAiVoiceController.submitHealthVitalsResult(
        callId = callId,
        success = outcome.success,
        status = outcome.status,
        message = outcome.message,
        heartRateBpm = outcome.heartRateBpm,
        heartRateAt = outcome.heartRateAt,
        heartRateAgeMinutes = outcome.heartRateAgeMinutes,
        oxygenPercent = outcome.oxygenPercent,
        oxygenAt = outcome.oxygenAt,
        oxygenAgeMinutes = outcome.oxygenAgeMinutes,
        stepsToday = outcome.stepsToday,
        distanceMetersToday = outcome.distanceMetersToday,
        caloriesToday = outcome.caloriesToday,
        sleepMinutesLastNight = outcome.sleepMinutesLastNight,
    )
  }

  /** KAN-247: publica las constantes en el backend para que salgan en los avisos de WhatsApp. */
  private suspend fun pushHealthVitals() {
    val outcome = runCatching { healthVitalsReader.latest() }.getOrElse { error ->
      android.util.Log.w("FaroVitals", "push read failed: ${error.message}")
      return
    }
    if (!outcome.success) return
    val payload =
        JSONObject().apply {
          outcome.heartRateBpm?.let { put("heart_rate_bpm", it) }
          outcome.oxygenPercent?.let { put("oxygen_percent", it) }
          outcome.stepsToday?.let { put("steps_today", it) }
          outcome.distanceMetersToday?.let { put("distance_meters_today", it) }
          outcome.caloriesToday?.let { put("calories_today", it) }
          outcome.sleepMinutesLastNight?.let { put("sleep_minutes_last_night", it) }
          outcome.heartRateAt?.let { put("measured_at", it) }
          put("source", "watch-dm56")
        }
    withContext(Dispatchers.IO) {
      runCatching {
            val request =
                Request.Builder()
                    .url(
                        BuildConfig.AURA_BACKEND_URL.trimEnd('/') + "/v1/health/vitals"
                    )
                    .header("Authorization", "Bearer ${BuildConfig.AURA_ACCESS_TOKEN}")
                    .post(payload.toString().toRequestBody("application/json".toMediaType()))
                    .build()
            pairingHttpClient.newCall(request).execute().use { response ->
              android.util.Log.i("FaroVitals", "push http=${response.code}")
            }
          }
          .onFailure { android.util.Log.w("FaroVitals", "push failed: ${it.message}") }
    }
  }

  /** KAN-247: latido del movil (y de las gafas conectadas) para el estado del portal. */
  private suspend fun pushDeviceHeartbeat() {
    val sources = mutableListOf("phone")
    if (wearablesViewModel.uiState.value.hasActiveDevice) sources.add("glasses")
    for (source in sources) {
      val payload = JSONObject().put("source", source)
      if (source == "phone") {
        batteryPercent()?.let { payload.put("battery_percent", it) }
      }
      withContext(Dispatchers.IO) {
        runCatching {
              val request =
                  Request.Builder()
                      .url(
                          BuildConfig.AURA_BACKEND_URL.trimEnd('/') + "/v1/devices/heartbeat"
                      )
                      .header("Authorization", "Bearer ${BuildConfig.AURA_ACCESS_TOKEN}")
                      .post(
                          payload.toString()
                              .toRequestBody("application/json".toMediaType())
                      )
                      .build()
              pairingHttpClient.newCall(request).execute().use { response ->
                android.util.Log.i("FaroVitals", "heartbeat $source http=${response.code}")
              }
            }
            .onFailure {
              android.util.Log.w("FaroVitals", "heartbeat $source failed: ${it.message}")
            }
      }
    }
  }

  /** KAN-247: bateria del movil para el estado de dispositivos. */
  private fun batteryPercent(): Int? {
    val intent =
        getApplication<Application>()
            .registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
    val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
    return if (level >= 0 && scale > 0) (level * 100 / scale).coerceIn(0, 100) else null
  }

  /** KAN-247: consulta camara y llavero y mezcla su estado con los datos del reloj. */
  private suspend fun refreshDeviceStatus() {
    val wearables = wearablesViewModel.uiState.value
    val glasses =
        when {
          wearables.hasActiveDevice -> DeviceStatusItem("Gafas", "conectadas", "ok")
          wearables.isRegistered -> DeviceStatusItem("Gafas", "sin conexion", "bad")
          else -> DeviceStatusItem("Gafas", "sin registrar", "warn")
        }
    val vitals = runCatching { healthVitalsReader.latest() }.getOrNull()
    // KAN-264: el reloj puede estar sincronizando sin pulso (p. ej. solo oxigeno/pasos).
    // Antes el cartel solo miraba el pulso y decia "sin datos recientes" aunque hubiera datos frescos.
    val freshAge =
        listOfNotNull(vitals?.heartRateAgeMinutes, vitals?.oxygenAgeMinutes).minOrNull()
    val watch =
        when {
          vitals == null || vitals.status == "unavailable" ->
              DeviceStatusItem("Reloj", "sin acceso a salud", "bad")
          freshAge == null ->
              DeviceStatusItem("Reloj", "sin datos recientes", "warn")
          freshAge <= 15 && vitals.heartRateAgeMinutes == null ->
              DeviceStatusItem("Reloj", "hace $freshAge min (sin pulso)", "ok")
          freshAge <= 15 -> DeviceStatusItem("Reloj", "hace $freshAge min", "ok")
          else -> DeviceStatusItem("Reloj", "hace $freshAge min", "warn")
        }

    val cameraJson = backendJson("/v1/camera/status")
    val camera =
        when {
          cameraJson == null -> DeviceStatusItem("Ojo Tapo", "sin servidor", "bad")
          cameraJson.optBoolean("online", false) -> {
            val last = cameraJson.optString("last_frame_at").takeIf { it.isNotBlank() }
            val age = last?.let { minutesSince(it) }
            DeviceStatusItem(
                "Ojo Tapo",
                if (age != null && age > 5) "imagen ${formatAge(age)}" else "en linea",
                "ok",
            )
          }
          else -> DeviceStatusItem("Ojo Tapo", "sin conexion", "bad")
        }

    val trackers = backendJsonArray("/v1/trackers")
    val trackerJson = if (trackers != null && trackers.length() > 0) trackers.optJSONObject(0) else null
    val tracker =
        if (trackerJson == null) {
          DeviceStatusItem("Llavero", "sin llavero configurado", "warn")
        } else {
          val name = trackerJson.optString("name").ifBlank { "Llavero" }
          val place =
              trackerJson.optString("place").ifBlank { trackerJson.optString("status", "sin datos") }
          val lastSeen = trackerJson.optString("last_seen_at").takeIf { it.isNotBlank() }
          val age = lastSeen?.let { minutesSince(it) }
          val level = if (age == null || age > 12 * 60) "warn" else "ok"
          DeviceStatusItem(
              name,
              if (age != null) "hace ${formatAge(age)}" else place,
              level,
          )
        }

    _deviceStatus.value = DeviceStatus(listOf(glasses, watch, camera, tracker))
  }

  private suspend fun backendJson(path: String): JSONObject? =
      backendGet(path)?.let { body -> runCatching { JSONObject(body) }.getOrNull() }

  private suspend fun backendJsonArray(path: String): JSONArray? =
      backendGet(path)?.let { body -> runCatching { JSONArray(body) }.getOrNull() }

  private suspend fun backendGet(path: String): String? =
      withContext(Dispatchers.IO) {
        runCatching {
              val request =
                  Request.Builder()
                      .url(BuildConfig.AURA_BACKEND_URL.trimEnd('/') + path)
                      .header("Authorization", "Bearer ${BuildConfig.AURA_ACCESS_TOKEN}")
                      .get()
                      .build()
              pairingHttpClient.newCall(request).execute().use { response ->
                if (response.isSuccessful) response.body?.string() else null
              }
            }
            .getOrNull()
      }

  private fun minutesSince(iso: String): Long? =
      runCatching {
            Duration.between(Instant.parse(iso), Instant.now()).toMinutes().coerceAtLeast(0)
          }
          .getOrNull()

  private fun formatAge(minutes: Long): String {
    if (minutes < 60) return "$minutes min"
    val hours = minutes / 60
    if (hours < 24) return "$hours h"
    return "${hours / 24} d"
  }

  fun setSurface(surface: Surface?) {
    synchronized(decoderLock) {
      decoderSurface = surface
      if (surface == null) {
        hevcDecoder?.stop()
        hevcDecoder = null
      }
    }
  }

  // MARK: - Lifecycle step 1: session

  /** Creates and starts a [DeviceSession] (no stream yet). */
  fun startSession() {
    Log.i(TAG, "startSession requested; current=${_uiState.value.sessionState}, hasSession=${_uiState.value.hasSession}")
    if (_uiState.value.hasSession) return
    // Publish the in-flight state before launching. A second tap can otherwise arrive during the
    // HFP shutdown delay and create another DAT session before the SDK emits STARTING.
    _uiState.update { it.copy(isStartingSession = true) }

    viewModelScope.launch {
      try {
        // La voz NO se detiene al abrir DAT (prioridad: que no se corte la voz).
        Wearables.createSession(deviceSelector)
            .onSuccess { created ->
              session = created
              if (androidx.core.content.ContextCompat.checkSelfPermission(
                      getApplication(),
                      android.Manifest.permission.RECORD_AUDIO,
                  ) == android.content.pm.PackageManager.PERMISSION_GRANTED
              ) {
                AmbientListeningService.start(getApplication())
              } else {
                Log.w(TAG, "Sin permiso de microfono: la escucha ambiental no arranca")
              }
              // Subscribe before start() so no initial transitions are missed.
              observeSession(created)
              _uiState.update {
                it.copy(
                    sessionState = DeviceSessionState.STARTING,
                    isStartingSession = false,
                )
              }
              created.start()
            }
            .onFailure { error, _ ->
              Log.e(TAG, "Failed to start session: ${error.description}")
              val message = when {
                  error.description.contains("eligible", ignoreCase = true) ->
                      "Error: Gafas no elegibles. Asegúrate de que 'Developer Mode' esté ON en la app Meta AI y que las gafas estén puestas."
                  error.description.contains("0xd001") || error.description.contains("unavailable", ignoreCase = true) ->
                      "Error: Gafas ocupadas (0xd001). Asegúrate de que no haya otra app usando la cámara y que las gafas no estén sincronizando medios."
                  else -> error.getLocalizedDescription(getApplication())
              }
              wearablesViewModel.setRecentError(message)
              cleanupSession()
            }
      } finally {
        _uiState.update { it.copy(isStartingSession = false) }
      }
    }
  }

  /**
   * Ends the device session. The stream and any in-progress recording are not torn down here
   * directly - stopping the session drives the SDK's stream to a terminal state, which the
   * stream-state collector observes (see [onStreamTerminated]) to stop recording and release stream
   * resources.
   */
  fun endSession() {
    val current = session ?: return
    _uiState.update { it.copy(sessionState = DeviceSessionState.STOPPING) }
    current.stop()
  }

  private fun observeSession(session: DeviceSession) {
    sessionStateJob = viewModelScope.launch {
      session.state.collect { state ->
        Log.i(TAG, "DAT session state -> $state")
        _uiState.update { it.copy(sessionState = state) }
        if (state == DeviceSessionState.STARTED) {
          autoStartListening()
        }
        if (state == DeviceSessionState.STOPPED) {
          cleanupSession()
        }
      }
    }
    sessionErrorJob = viewModelScope.launch {
      session.errors.collect { error ->
        // All session errors surface through the snackbar, including
        // DAT_APP_ON_THE_GLASSES_UPDATE_REQUIRED, which the SDK delivers as a one-shot event.
        Log.e(TAG, "Session error: ${error.description}")
        wearablesViewModel.setRecentError(error.getLocalizedDescription(getApplication()))
      }
    }
  }

  private fun autoStartListening() {
    if (voiceRequested) return
    if (_uiState.value.voiceConnectionState != VoiceConnectionState.STOPPED &&
        _uiState.value.voiceConnectionState != VoiceConnectionState.ERROR
    ) return
    voiceRequested = true
    viewModelScope.launch {
      delay(3500)
      if (!_uiState.value.isSessionActive) {
        voiceRequested = false
        return@launch
      }
      Log.i(TAG, "Escucha continua: arrancando la voz automaticamente")
      openAiVoiceController.start()
    }
  }

  private fun cleanupSession() {
    sessionStateJob?.cancel()
    sessionStateJob = null
    sessionErrorJob?.cancel()
    sessionErrorJob = null
    session = null
    AmbientListeningService.stop(getApplication())
  }

  // MARK: - Lifecycle step 2: stream (preview)

  /**
   * Starts the camera stream (preview). Requires an active session. Camera permission is checked
   * first (a query, no redirect); if it isn't granted, the actual request - which redirects to the
   * Meta AI app - is deferred to [confirmCameraPermissionRedirect] so the app-switch is confirmed.
   */
  fun startStreaming() {
    Log.i(TAG, "startStreaming requested; session=${_uiState.value.sessionState}, stream=${_uiState.value.streamState}")
    userStopRequested = false
    if (!_uiState.value.isSessionActive) {
      wearablesViewModel.setRecentError(
          getApplication<Application>().getString(R.string.error_start_session_first)
      )
      return
    }
    if (stream != null || _uiState.value.isStartingStream) return
    _uiState.update { it.copy(isStartingStream = true) }
    viewModelScope.launch {
      try {
        Wearables.checkPermissionStatus(Permission.CAMERA)
            .onSuccess { status ->
              if (status == PermissionStatus.Granted) {
                beginStream()
              } else {
                _uiState.update { it.copy(showCameraPermissionRedirectConfirm = true) }
              }
            }
            .onFailure { error, _ ->
              Log.e(TAG, "Failed to check camera permission: ${error.description}")
              wearablesViewModel.setRecentError(error.getLocalizedDescription(getApplication()))
            }
      } finally {
        _uiState.update { it.copy(isStartingStream = false) }
      }
    }
  }

  /** Confirmed from the permission prompt: requests camera access, then starts the stream. */
  fun confirmCameraPermissionRedirect(
      requestPermission: suspend (Permission) -> PermissionStatus,
  ) {
    _uiState.update { it.copy(showCameraPermissionRedirectConfirm = false) }
    if (!_uiState.value.isSessionActive || stream != null) return
    viewModelScope.launch {
      val status = requestPermission(Permission.CAMERA)
      if (status == PermissionStatus.Granted) {
        beginStream()
      } else {
        wearablesViewModel.setRecentError(
            getApplication<Application>().getString(R.string.error_camera_permission_denied)
        )
      }
    }
  }

  fun cancelCameraPermissionRedirect() {
    _uiState.update { it.copy(showCameraPermissionRedirectConfirm = false) }
  }

  private fun beginStream(autoStart: Boolean = true) {
    Log.i(TAG, "Attaching DAT camera capability; autoStart=$autoStart")
    val current = session ?: return
    if (stream != null) return
    // Foreground service keeps the stream/recording alive while backgrounded.
    StreamingService.start(getApplication())
    current
        .addCamera(
            StreamConfiguration(
                // The preview is also the source for face-review snapshots. MEDIUM at seven fps
                // produced smeared frames in normal head movement and silently prevented reviews.
                videoQuality = VideoQuality.HIGH,
                frameRate = FRAME_RATE,
                // Compressed HEVC so frames feed both the on-screen decoder and the passthrough
                // MP4 writer.
                compressVideo = true,
            )
        )
        .onSuccess { addedCamera ->
          camera = addedCamera
          val added = addedCamera.stream
          stream = added
          // Subscribe before start() so no initial transitions are missed.
          setupStreamListeners(added)

          if (autoStart) {
            _uiState.update { it.copy(streamState = StreamState.STARTING) }
            added.start().onFailure { error, _ ->
              Log.e(TAG, "Failed to start stream: ${error.description}")
              wearablesViewModel.setRecentError(error.getLocalizedDescription(getApplication()))
              // A failed start leaves the stream attached and the FGS running - tear both down so the
              // UI doesn't stick at STARTING, matching the addCamera() failure path below.
              clearStreamResources()
            }
          }
        }
        .onFailure { error, _ ->
          Log.e(TAG, "Failed to add camera: ${error.description}")
          StreamingService.stop(getApplication())
          wearablesViewModel.setRecentError(error.getLocalizedDescription(getApplication()))
        }
  }

  /** Stops the camera stream but keeps the [DeviceSession] connected. */
  fun stopStreaming() {
    val current = camera ?: return
    userStopRequested = true
    _uiState.update { it.copy(streamState = StreamState.STOPPING) }
    current.stop()
    // The stream-state collector converges teardown when STOPPED/CLOSED arrives.
  }

  private fun setupStreamListeners(stream: Stream) {
    videoJob =
        viewModelScope.launch(frameDispatcher) {
          stream.videoStream.collect { handleVideoFrame(it) }
        }
    streamStateJob = viewModelScope.launch {
      // state replays its current value (STOPPED) on subscribe, and we subscribe before start().
      var hasBeenActive = false
      stream.state.collect { state ->
        Log.i(TAG, "DAT camera stream state -> $state")
        _uiState.update { it.copy(streamState = state) }
        maybeStartVisionAudit()
        updateLiveVisionStreaming()
        updateAutomaticFaceRecognition()
        val isTerminal = state == StreamState.STOPPED || state == StreamState.CLOSED
        if (!isTerminal) {
          hasBeenActive = true
          if (state == StreamState.STREAMING) {
            reconnectAttempts = 0
          }
        } else if (hasBeenActive) {
          hasBeenActive = false
          onStreamTerminated()
          scheduleReconnect()
        }
      }
    }
    streamErrorJob = viewModelScope.launch {
      stream.errorStream.collect { error ->
        Log.e(TAG, "Stream error: ${error.description}")
        wearablesViewModel.setRecentError(error.getLocalizedDescription(getApplication()))
      }
    }
  }

  private fun scheduleReconnect() {
    // KAN-202: reabrir el stream solo si el usuario no lo paro y la sesion sigue viva.
    if (userStopRequested) return
    if (!_uiState.value.isSessionActive || _uiState.value.isPaused) return
    if (reconnectAttempts >= 6) {
      Log.w(TAG, "Auto-reconexion agotada tras ${reconnectAttempts} intentos")
      return
    }
    val attempt = reconnectAttempts
    reconnectAttempts += 1
    viewModelScope.launch {
      delay(2_500L * (attempt + 1))
      if (userStopRequested || !_uiState.value.isSessionActive || _uiState.value.isPaused) return@launch
      if (_uiState.value.streamState != StreamState.STOPPED) return@launch
      Log.i(TAG, "Auto-reconexion del stream DAT (intento ${attempt + 1})")
      startStreaming()
    }
  }

  private fun maybeStartVisionAudit() {
    // KAN-164: auditoria de vision automatica desactivada para no saturar el canal DAT.
  }

  private fun updateLiveVisionStreaming() {
    // KAN-164: el envio continuo de frames satura el canal DAT y provoca STREAM_ERROR ->
    // PAUSED. La vision se hace bajo demanda (look_through_glasses / reconocimiento).
  }

  fun toggleAutomaticFaceRecognition() {
    _uiState.update {
      val enabled = !it.automaticFaceRecognition
      it.copy(
          automaticFaceRecognition = enabled,
          faceRecognitionMessage = if (enabled) "Identificación automática activa" else "Identificación manual",
      )
    }
    updateAutomaticFaceRecognition()
  }

  private fun updateAutomaticFaceRecognition() {
    val enabled = _uiState.value.automaticFaceRecognition && _uiState.value.isStreaming
    if (!enabled) {
      automaticFaceJob?.cancel()
      automaticFaceJob = null
      return
    }
    if (automaticFaceJob != null) return
    automaticFaceJob = viewModelScope.launch {
      while (_uiState.value.automaticFaceRecognition && _uiState.value.isStreaming) {
        recognizeFace(manual = false)
        delay(AUTOMATIC_FACE_INTERVAL_MS)
      }
      automaticFaceJob = null
    }
  }

  fun recognizeFaceManually() {
    viewModelScope.launch { recognizeFace(manual = true) }
  }

  private suspend fun captureDatFrameJpeg(): ByteArray? {
    val currentStream = stream ?: return null
    val photo = currentStream.capturePhoto().getOrNull()
    if (photo != null) {
      val jpeg = withContext(Dispatchers.Default) {
        val decoded = decodePhoto(photo) ?: return@withContext null
        val maxSide = maxOf(decoded.width, decoded.height)
        val image =
            if (maxSide > FARO_IMAGE_MAX_SIDE) {
              val scale = FARO_IMAGE_MAX_SIDE.toFloat() / maxSide
              Bitmap.createScaledBitmap(decoded, (decoded.width * scale).toInt(), (decoded.height * scale).toInt(), true)
            } else {
              decoded
            }
        ByteArrayOutputStream().use { output ->
          if (image.compress(Bitmap.CompressFormat.JPEG, 90, output)) output.toByteArray() else null
        }
      }
      if (jpeg != null) return jpeg
    }
    // KAN-164: si la captura DAT falla, usa el ultimo frame del preview para no perder el reconocimiento.
    Log.i(TAG, "DAT still capture failed; falling back to live preview frame for recognition")
    return capturePreviewSurfaceJpeg(quality = 88)
  }

  private suspend fun recognizeFace(
      manual: Boolean,
      announce: Boolean = true,
  ): FaceRecognitionOutcome = faceRecognitionMutex.withLock {
    if (!_uiState.value.isSessionActive) {
      return@withLock FaceRecognitionOutcome(
          success = false,
          status = "unavailable",
          message = "La sesión de las gafas no está activa. Pulsa 'Start session' en el móvil.",
      )
    }
    if (_uiState.value.isPaused) {
      return@withLock FaceRecognitionOutcome(
          success = false,
          status = "unavailable",
          message = "La cámara de las gafas está en pausa. Toca el botón de las gafas para reanudarla.",
      )
    }
    if (!_uiState.value.isStreaming) {
      Log.i(TAG, "Starting camera stream for face recognition")
      startStreaming()
      val streaming = withTimeoutOrNull(15_000) { uiState.first { it.isStreaming } } != null
      if (!streaming) {
        return@withLock FaceRecognitionOutcome(
            success = false,
            status = "unavailable",
            message = "No se pudo activar la cámara de las gafas para identificar a la persona.",
        )
      }
    }
    _uiState.update { it.copy(isRecognizingFace = true, faceRecognitionMessage = "Buscando una cara...") }
    delay(2_000)
    val crops = mutableListOf<ByteArray>()
    // KAN-220: hasta 8 intentos y mas tiempo de enfoque para conseguir 3 caras validas.
    for (index in 0 until 8) {
      if (crops.size >= 3) break
      var jpeg = captureDatFrameJpeg()
      var frameAttempt = 0
      while (jpeg == null && frameAttempt < 5) {
        delay(300)
        jpeg = captureDatFrameJpeg()
        frameAttempt++
      }
      val crop = jpeg?.let { cropSingleFace(it) }
      // The on-phone detector can miss faces in the wide, portrait glasses preview even when
      // Rekognition can locate them reliably. Keep the precise crop when available, but send the
      // complete frame as a fallback; the backend still requires agreement across multiple frames
      // and a high mean similarity before confirming an identity.
      if (crop != null) {
        crops += crop
      } else if (jpeg != null) {
        crops += jpeg
      }
      if (crops.size < 3) delay(350)
    }
    if (crops.size != 3) {
      _uiState.update {
        it.copy(isRecognizingFace = false, faceRecognitionMessage = "No hay una sola cara clara")
      }
      return@withLock FaceRecognitionOutcome(
          success = true,
          status = "unknown",
          message = "No se pudo obtener una cara clara. Pide a la persona que mire hacia las gafas.",
      )
    }
    Log.i(TAG, "Face recognition: crops=${crops.size} sizes=${crops.map { it.size }}")
    return@withLock faceRecognitionApi.recognize(crops).fold(
        onSuccess = { result ->
          Log.i(TAG, "Face recognition result: status=${result.status} name=${result.displayName} confidence=${result.confidence}")
          if ((result.status == "confirmed" || result.status == "known") && !result.displayName.isNullOrBlank()) {
            val text = if (result.isPatient) "${result.displayName}, eres tú" else "${result.displayName}${result.relationship?.let { ", $it" } ?: ""}"
            _uiState.update { it.copy(isRecognizingFace = false, faceRecognitionMessage = text) }
            if (announce && result.status == "confirmed") {
              val spoken = if (result.isPatient) {
                "${result.displayName}, eres tú"
              } else {
                listOfNotNull(result.displayName, result.relationship).joinToString(", ")
              }
              if (!openAiVoiceController.announce(spoken)) {
                faceAnnouncer.announce(result.displayName, if (result.isPatient) "eres tú" else result.relationship)
              }
            }
            FaceRecognitionOutcome(
                success = true,
                status = result.status,
                message = text,
                displayName = result.displayName,
            )
          } else {
            val message = if (result.status == "review_required") "Pendiente de aclarar por la familia" else "Persona desconocida"
            _uiState.update { it.copy(isRecognizingFace = false, faceRecognitionMessage = message) }
            FaceRecognitionOutcome(
                success = true,
                status = result.status,
                message = if (result.status == "review_required") {
                  "La foto quedó guardada en Personas por aclarar."
                } else {
                  "No se pudo obtener una identificación clara."
                },
            )
          }
        },
        onFailure = { error ->
          Log.e(TAG, "Face recognition failed", error)
          _uiState.update { it.copy(isRecognizingFace = false, faceRecognitionMessage = "Identificación no disponible") }
          if (manual) wearablesViewModel.setRecentError("No se pudo identificar ahora. Inténtalo de nuevo.")
          FaceRecognitionOutcome(
              success = false,
              status = "unavailable",
              message = "No se pudo identificar a la persona ahora.",
          )
        },
    )
  }

  private suspend fun cropSingleFace(jpeg: ByteArray): ByteArray? = withContext(Dispatchers.Default) {
    val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return@withContext null
    try {
      val faces = faceDetector.detect(bitmap).getOrNull() ?: return@withContext null
      if (faces.size != 1) return@withContext null
      val bounds = faces.single().bounds
      val crop = Bitmap.createBitmap(bitmap, bounds.left, bounds.top, bounds.width(), bounds.height())
      try {
        ByteArrayOutputStream().use { output ->
          if (crop.compress(Bitmap.CompressFormat.JPEG, 88, output)) output.toByteArray() else null
        }
      } finally {
        crop.recycle()
      }
    } finally {
      bitmap.recycle()
    }
  }

  private fun handleVideoFrame(videoFrame: VideoFrame) {
    if (!videoFrame.isCompressed) return

    val buffer = videoFrame.buffer
    val width = videoFrame.width
    val height = videoFrame.height
    val presentationTimeUs = videoFrame.presentationTimeUs
    latestFrameWidth = width
    latestFrameHeight = height

    val byteArray = ByteArray(buffer.remaining())
    val originalPosition = buffer.position()
    buffer.get(byteArray)
    buffer.position(originalPosition)

    // Accumulate the parameter sets so a recording (or decoder) started after stream start can be
    // primed with a complete VPS+SPS+PPS set.
    csdCollector.offer(byteArray)

    // Append to the recorder (no-op unless recording); keeps writing while backgrounded.
    videoRecorder.writeCompressedFrame(
        byteArray,
        presentationTimeUs,
        width,
        height,
        videoFrame.isCodecConfig,
    )

    // Lazily create the decoder once a Surface is available; it renders directly to it. Prime it
    // with the cached config in case the surface arrived after the config frame. Guarded so a
    // concurrent setSurface(null) can't leave a decoder bound to a released Surface.
    synchronized(decoderLock) {
      val surface = decoderSurface
      if (hevcDecoder == null && surface != null) {
        hevcDecoder =
            HevcDecoder().also { decoder ->
              decoder.start(width, height, surface)
              csdCollector.complete()?.let { decoder.decodeFrame(it, 0) }
            }
      }
      // Feed under the lock so teardown can't null the decoder between check and feed.
      hevcDecoder?.decodeFrame(byteArray, presentationTimeUs)
    }

    if (!videoFrame.isCodecConfig && !_uiState.value.hasReceivedFirstFrame) {
      _uiState.update { it.copy(hasReceivedFirstFrame = true) }
    }
  }

  private fun onStreamTerminated() {
    // Finalize an in-progress recording before releasing the foreground service / wake lock, so the
    // MP4 mux on Dispatchers.IO isn't cut off when the stream stops while backgrounded.
    viewModelScope.launch {
      if (_uiState.value.isRecording) {
        stopVideoRecording()
      }
      clearStreamResources()
    }
  }

  private fun clearStreamResources() {
    videoJob?.cancel()
    videoJob = null
    streamStateJob?.cancel()
    streamStateJob = null
    streamErrorJob?.cancel()
    streamErrorJob = null
    synchronized(decoderLock) {
      hevcDecoder?.stop()
      hevcDecoder = null
    }
    csdCollector.reset()
    StreamingService.stop(getApplication())
    // STOPPED is restartable, so only stop() detaches the capability; without it the next
    // addCamera() fails with "a capability of this type is already active". Stopping the camera
    // cascades to its stream child.
    stopCamera(camera)
    camera = null
    stream = null
    _uiState.update { it.copy(streamState = StreamState.STOPPED, hasReceivedFirstFrame = false) }
  }

  /**
   * Stops the camera by closing it. Accepting a [java.io.Closeable] parameter satisfies the
   * AutoCloseableUse detector, which skips methods that take an AutoCloseable argument - the camera
   * outlives any single `use {}` block, so it is stopped explicitly here rather than auto-closed.
   */
  private fun stopCamera(capability: java.io.Closeable?) {
    capability?.close()
  }

  // MARK: - Capture

  fun capturePhoto() {
    if (_uiState.value.isCapturingPhoto || !_uiState.value.isStreaming) return
    _uiState.update { it.copy(isCapturingPhoto = true) }
    viewModelScope.launch {
      stream
          ?.capturePhoto()
          ?.onSuccess { photoData ->
            // Decode/rotate is CPU-bound and blocking; keep it off the main thread so capture
            // doesn't jank the UI. Resumes on main for the state update.
            val bitmap = withContext(Dispatchers.Default) { decodePhoto(photoData) }
            if (bitmap != null) {
              _uiState.update {
                it.copy(isCapturingPhoto = false, activePreview = CapturePreview.Photo(bitmap))
              }
            } else {
              _uiState.update { it.copy(isCapturingPhoto = false) }
              wearablesViewModel.setRecentError(
                  getApplication<Application>().getString(R.string.error_photo_capture_failed)
              )
            }
          }
          ?.onFailure { error, _ ->
            Log.e(TAG, "Failed to capture photo: ${error.description}")
            _uiState.update { it.copy(isCapturingPhoto = false) }
            wearablesViewModel.setRecentError(error.getLocalizedDescription(getApplication()))
          } ?: _uiState.update { it.copy(isCapturingPhoto = false) }
    }
  }

  // MARK: - Recording

  fun toggleRecording(requestRecordAudioPermission: suspend () -> Boolean) {
    if (_uiState.value.isRecording) {
      viewModelScope.launch { stopVideoRecording() }
    } else {
      startVideoRecording(requestRecordAudioPermission)
    }
  }

  fun startVideoRecording(requestRecordAudioPermission: suspend () -> Boolean) {
    if (!_uiState.value.isStreaming || _uiState.value.isRecording) return
    viewModelScope.launch {
      // Request the mic permission only when sound-in-video is on; record video-only if it's off or
      // the user declines. The prompt appears in context on the first record with the mic on.
      val includeAudio = _uiState.value.includeAudioInStream && requestRecordAudioPermission()
      if (!_uiState.value.isStreaming || _uiState.value.isRecording) return@launch
      // If the user wanted sound but denied the mic, reflect it so the mic icon doesn't stay "on".
      if (_uiState.value.includeAudioInStream && !includeAudio) {
        _uiState.update { it.copy(includeAudioInStream = false) }
      }
      videoRecorder.setIncludeAudio(includeAudio)
      videoRecorder.startRecording(csdCollector.complete())
    }
  }

  suspend fun stopVideoRecording() {
    if (!_uiState.value.isRecording) return
    // The writer starts on the first keyframe. If stop lands just before that frame, wait briefly
    // so even a quick recording finalizes to a file instead of being discarded.
    var waited = 0L
    while (!videoRecorder.hasStartedWriting.value && waited < KEYFRAME_WAIT_MAX_MS) {
      delay(KEYFRAME_WAIT_STEP_MS)
      waited += KEYFRAME_WAIT_STEP_MS
    }
    when (val result = videoRecorder.stopRecording()) {
      is RecordingResult.Completed ->
          _uiState.update { it.copy(activePreview = CapturePreview.Video(result.uri)) }
      RecordingResult.NoRecording ->
          wearablesViewModel.setRecentError(
              getApplication<Application>().getString(R.string.error_recording_too_short)
          )
      RecordingResult.Failed ->
          wearablesViewModel.setRecentError(
              getApplication<Application>().getString(R.string.error_recording_save_failed)
          )
    }
  }

  fun toggleMic() {
    if (!_uiState.value.isStreaming || _uiState.value.isRecording) return
    _uiState.update { it.copy(includeAudioInStream = !it.includeAudioInStream) }
  }

  /** Starts DAT camera access when needed and returns a fresh glasses photo to Faro. */
  private suspend fun captureForFaro(callId: String) {
    Log.i(TAG, "Faro requested glasses vision; callId=$callId")

    // Si no hay sesión activa, tenemos un problema de prioridades.
    // Iniciar una sesión DAT mientras HFP (voz) está activo suele fallar o requiere detener la voz.
    if (!_uiState.value.isSessionActive) {
      Log.w(TAG, "Voice is active but DAT session is not. Cannot start session without dropping voice.")
      openAiVoiceController.submitCameraError(
          callId,
          "La sesión de las gafas no está activa. Por favor, pulsa 'Start Session' en la pantalla del móvil primero."
      )
      return
    }

    val startedHere = !_uiState.value.isStreaming
    if (!_uiState.value.isStreaming) {
      Log.i(TAG, "Starting camera stream for Faro request")
      startStreaming()
      val streaming = withTimeoutOrNull(15_000) { uiState.first { it.isStreaming } } != null
      if (!streaming) {
        openAiVoiceController.submitCameraError(
            callId,
            "No se pudo activar la cámara de las gafas. Comprueba los permisos en la app Meta AI.",
        )
        return
      }
    }

    val currentStream = stream
    if (currentStream == null) {
      openAiVoiceController.submitCameraError(callId, "The glasses camera is unavailable")
      return
    }

    _uiState.update { it.copy(isCapturingPhoto = true) }
    Log.i(TAG, "Capturing fresh photo from DAT glasses stream; callId=$callId")
    currentStream.capturePhoto()
        .onSuccess { photoData ->
          val jpeg =
              withContext(Dispatchers.Default) {
                val decoded = decodePhoto(photoData) ?: return@withContext null
                val maxSide = maxOf(decoded.width, decoded.height)
                val image =
                    if (maxSide > FARO_IMAGE_MAX_SIDE) {
                      val scale = FARO_IMAGE_MAX_SIDE.toFloat() / maxSide
                      Bitmap.createScaledBitmap(
                          decoded,
                          (decoded.width * scale).toInt(),
                          (decoded.height * scale).toInt(),
                          true,
                      )
                    } else {
                      decoded
                    }
                ByteArrayOutputStream().use { output ->
                  if (!image.compress(Bitmap.CompressFormat.JPEG, 90, output)) null
                  else output.toByteArray()
                }
              }
          _uiState.update { it.copy(isCapturingPhoto = false) }
          if (jpeg == null) {
            Log.e(TAG, "Failed to encode DAT photo; callId=$callId")
            openAiVoiceController.submitCameraError(callId, "The captured photo could not be encoded")
          } else {
            Log.i(TAG, "Sending DAT photo to Faro; callId=$callId, jpegBytes=${jpeg.size}")
            openAiVoiceController.submitCameraImage(callId, jpeg)
          }
        }
        .onFailure { error, _ ->
          Log.e(TAG, "DAT photo capture failed; callId=$callId: ${error.description}")
          val previewJpeg = capturePreviewSurfaceJpeg()
          _uiState.update { it.copy(isCapturingPhoto = false) }
          if (previewJpeg != null) {
            Log.i(
                TAG,
                "Using live preview frame after DAT still capture failure; callId=$callId, jpegBytes=${previewJpeg.size}",
            )
            openAiVoiceController.submitCameraImage(callId, previewJpeg)
          } else {
            openAiVoiceController.submitCameraError(callId, error.description)
          }
        }
    if (startedHere) {
      delay(400)
      stopStreaming()
    }
  }

  private suspend fun capturePreviewSurfaceJpeg(quality: Int = 82): ByteArray? {
    val surface = decoderSurface?.takeIf { it.isValid } ?: return null
    val width = latestFrameWidth.takeIf { it > 0 } ?: return null
    val height = latestFrameHeight.takeIf { it > 0 } ?: return null
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val copyResult =
        suspendCancellableCoroutine { continuation ->
          PixelCopy.request(
              surface,
              bitmap,
              { result -> if (continuation.isActive) continuation.resume(result) },
              Handler(Looper.getMainLooper()),
          )
        }
    if (copyResult != PixelCopy.SUCCESS) {
      Log.e(TAG, "PixelCopy of live glasses preview failed: result=$copyResult")
      bitmap.recycle()
      return null
    }
    return withContext(Dispatchers.Default) {
      ByteArrayOutputStream().use { output ->
        if (bitmap.compress(Bitmap.CompressFormat.JPEG, quality, output)) output.toByteArray() else null
      }.also { bitmap.recycle() }
    }
  }

  fun toggleFaroVoice(requestRecordAudioPermission: suspend () -> Boolean) {
    if (_uiState.value.voiceConnectionState != VoiceConnectionState.STOPPED &&
        _uiState.value.voiceConnectionState != VoiceConnectionState.ERROR) {
      voiceRequested = false
      openAiVoiceController.stop()
      return
    }
    voiceRequested = true
    viewModelScope.launch {
      if (!requestRecordAudioPermission()) {
        wearablesViewModel.setRecentError("Se necesita permiso de micrófono para hablar con Faro")
        return@launch
      }

      // La camara y la voz conviven: no detenemos el stream al empezar a hablar para que el
      // preview y el reconocimiento facial sigan funcionando.
      openAiVoiceController.start()
    }
  }

  fun isRealtimePaired(): Boolean =
      realtimePreferences.getString("device_credential", "").orEmpty().isNotBlank()

  fun pairRealtime(code: String, onResult: (Boolean) -> Unit) {
    viewModelScope.launch(Dispatchers.IO) {
      val credential =
          runCatching {
                val payload = JSONObject().put("code", code.trim().uppercase()).toString()
                val request =
                    Request.Builder()
                        .url("${BuildConfig.AURA_BACKEND_URL}/v1/pairing/claim")
                        .post(payload.toRequestBody("application/json".toMediaType()))
                        .build()
                pairingHttpClient.newCall(request).execute().use { response ->
                  if (!response.isSuccessful) error("pairing rejected")
                  JSONObject(response.body?.string().orEmpty()).getString("device_credential")
                }
              }
              .getOrNull()
      if (!credential.isNullOrBlank()) {
        realtimePreferences.edit().putString("device_credential", credential).apply()
      }
      withContext(Dispatchers.Main) { onResult(!credential.isNullOrBlank()) }
    }
  }

  // MARK: - Dismissers

  fun dismissCapturePreview() {
    val preview = _uiState.value.activePreview
    _uiState.update { it.copy(activePreview = null) }
    if (preview is CapturePreview.Video) {
      // The clip lives in the cache dir, exposed as a FileProvider content URI; delete through the
      // resolver so it resolves back to the real cache file (the URI's path is the provider
      // mapping,
      // not a filesystem path). Photos are held in memory - nothing on disk to clean up.
      viewModelScope.launch(Dispatchers.IO) {
        runCatching {
          getApplication<Application>().contentResolver.delete(preview.uri, null, null)
        }
            .onFailure { Log.w(TAG, "Failed to delete temp recording", it) }
      }
    }
  }

  // MARK: - Photo decoding

  private fun decodePhoto(photo: PhotoData): Bitmap? =
      when (photo) {
        is PhotoData.Bitmap -> photo.bitmap
        is PhotoData.HEIC -> decodeWithOrientation(photo.data)
      }

  // The glasses store orientation in an EXIF tag that BitmapFactory/ImageDecoder don't apply for
  // HEIC, so read TAG_ORIENTATION and rotate - otherwise the preview and shared image are sideways.
  private fun decodeWithOrientation(data: ByteBuffer): Bitmap? {
    val buffer = data.duplicate().apply { rewind() }
    val bytes = ByteArray(buffer.remaining())
    buffer.get(bytes)

    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    if (bitmap == null || bitmap.width == 0 || bitmap.height == 0) {
      bitmap?.recycle()
      Log.e(TAG, "Failed to decode captured photo")
      return null
    }

    val matrix = exifOrientationMatrix(bytes)
    if (matrix.isIdentity) return bitmap

    // Rotating allocates a second full-size bitmap; recycle the source, and fall back to the
    // unrotated image if the device is too low on memory to make the copy.
    return try {
      Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true).also {
        bitmap.recycle()
      }
    } catch (e: OutOfMemoryError) {
      Log.e(TAG, "Failed to rotate captured photo", e)
      bitmap
    }
  }

  private fun exifOrientationMatrix(bytes: ByteArray): Matrix {
    val orientation =
        try {
          ByteArrayInputStream(bytes).use { input ->
            ExifInterface(input)
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
          }
        } catch (e: IOException) {
          Log.w(TAG, "Failed to read EXIF orientation", e)
          ExifInterface.ORIENTATION_NORMAL
        }
    val matrix = Matrix()
    when (orientation) {
      ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
      ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
      ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
      ExifInterface.ORIENTATION_TRANSPOSE -> {
        matrix.postRotate(90f)
        matrix.postScale(-1f, 1f)
      }
      ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
      ExifInterface.ORIENTATION_TRANSVERSE -> {
        matrix.postRotate(270f)
        matrix.postScale(-1f, 1f)
      }
      ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
    }
    return matrix
  }

  // KAN-209: transmision en directo desde el portal (gafas).
  private var liveViewJob: Job? = null

  @Volatile private var liveViewBusy = false

  private fun startLiveViewPolling() {
    if (liveViewJob?.isActive == true) return
    liveViewJob =
        viewModelScope.launch {
          while (true) {
            try {
              val credential =
                  realtimePreferences.getString("device_credential", "").orEmpty()
              if (credential.isNotBlank() && !liveViewBusy) {
                val viewId = fetchPendingLiveView(credential)
                if (viewId != null) streamLiveView(credential, viewId)
              }
            } catch (error: Exception) {
              Log.w(TAG, "live view poll failed: ${error.message}")
            }
            delay(2000)
          }
        }
  }

  private suspend fun fetchPendingLiveView(credential: String): String? =
      withContext(Dispatchers.IO) {
        val request =
            Request.Builder()
                .url(BuildConfig.AURA_BACKEND_URL.trimEnd('/') + "/v1/live-views")
                .header("Authorization", "Bearer $credential")
                .get()
                .build()
        pairingHttpClient.newCall(request).execute().use { response ->
          if (!response.isSuccessful) return@withContext null
          val views = JSONArray(response.body?.string() ?: "[]")
          var found: String? = null
          for (index in 0 until views.length()) {
            val item = views.optJSONObject(index) ?: continue
            if (item.optString("source") != "glasses") continue
            val status = item.optString("status")
            if (status == "pending" || status == "active") {
              found = item.optString("id")
              break
            }
          }
          found
        }
      }

  private suspend fun streamLiveView(credential: String, viewId: String) {
    liveViewBusy = true
    try {
      var failures = 0
      while (failures < 3) {
        val jpeg = captureDatFrameJpeg() ?: break
        if (!uploadLiveFrame(credential, viewId, jpeg)) failures++
        if (!liveViewStillOpen(credential, viewId)) break
        delay(1200)
      }
    } finally {
      liveViewBusy = false
    }
  }

  private suspend fun liveViewStillOpen(credential: String, viewId: String): Boolean =
      withContext(Dispatchers.IO) {
        val request =
            Request.Builder()
                .url(BuildConfig.AURA_BACKEND_URL.trimEnd('/') + "/v1/live-views/$viewId")
                .header("Authorization", "Bearer $credential")
                .get()
                .build()
        pairingHttpClient.newCall(request).execute().use { response ->
          if (!response.isSuccessful) return@withContext false
          val status = JSONObject(response.body?.string() ?: "{}").optString("status")
          status == "pending" || status == "active"
        }
      }

  private suspend fun uploadLiveFrame(
      credential: String,
      viewId: String,
      bytes: ByteArray,
  ): Boolean =
      withContext(Dispatchers.IO) {
        val request =
            Request.Builder()
                .url(BuildConfig.AURA_BACKEND_URL.trimEnd('/') + "/v1/live-views/$viewId/frame")
                .header("Authorization", "Bearer $credential")
                .header("X-Faro-Device-Source", "glasses")
                .post(bytes.toRequestBody("image/jpeg".toMediaType()))
                .build()
        runCatching { pairingHttpClient.newCall(request).execute().use { it.isSuccessful } }
            .getOrDefault(false)
      }

  override fun onCleared() {
    liveViewJob?.cancel()
    super.onCleared()
    clearStreamResources()
    session?.stop()
    cleanupSession()
    audioInputHandler.cleanup()
    openAiVoiceController.close()
    familyHelpCoordinator.close()
    automaticFaceJob?.cancel()
    faceDetector.close()
    faceAnnouncer.close()
    closeHttpClientQuietly(pairingHttpClient, "CameraViewModel")
    videoRecorder.close()
  }

  fun dismissImageOverlay() {
    openAiVoiceController.dismissImageOverlay()
  }

  class Factory(
      private val application: Application,
      private val wearablesViewModel: WearablesViewModel,
  ) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
      if (modelClass.isAssignableFrom(CameraViewModel::class.java)) {
        @Suppress("UNCHECKED_CAST")
        return CameraViewModel(application, wearablesViewModel) as T
      }
      throw IllegalArgumentException("Unknown ViewModel class")
    }
  }
}

