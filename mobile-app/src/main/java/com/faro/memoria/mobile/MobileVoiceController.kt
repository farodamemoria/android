package com.faro.memoria.mobile

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import androidx.core.app.ActivityCompat
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject

class MobileVoiceController(
    context: Context,
    private val credentialProvider: () -> String,
    private val onStatus: (String) -> Unit,
    private val onCameraRequest: (String) -> Unit,
    private val onLocationAnswerRequest: (String) -> Unit,
    private val onFaroText: (String) -> Unit,
    private val onShowImage: (String) -> Unit,
) {
  private val app = context.applicationContext
  private val audioManager = app.getSystemService(AudioManager::class.java)
  private val client =
      OkHttpClient.Builder()
          .retryOnConnectionFailure(true)
          .pingInterval(20, TimeUnit.SECONDS)
          .build()
  private val running = AtomicBoolean(false)
  @Volatile private var socket: WebSocket? = null
  @Volatile private var recorder: AudioRecord? = null
  private var echoCanceler: AcousticEchoCanceler? = null
  private var noiseSuppressor: NoiseSuppressor? = null
  private var playback: InterruptiblePlayback? = null
  private var captureThread: Thread? = null
  private var reconnectScheduled = false
  private var deviceCallback: AudioDeviceCallback? = null
  private var focusRequest: AudioFocusRequest? = null
  @Volatile private var lastReadAt = 0L
  private var watchdogThread: Thread? = null

  @Synchronized fun start(): Boolean {
    if (ActivityCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
      onStatus("Permite el micrófono para hablar con Faro")
      return false
    }
    if (!running.compareAndSet(false, true)) return true
    lastReadAt = SystemClock.elapsedRealtime()
    startWatchdog()
    val credential = credentialProvider()
    if (credential.isBlank()) {
      running.set(false)
      onStatus("Empareja este móvil antes de hablar con Faro")
      return false
    }
    connect()
    return true
  }

  private fun connect() {
    val credential = credentialProvider()
    if (credential.isBlank()) {
      running.set(false)
      onStatus("Empareja este móvil antes de hablar con Faro")
      return
    }
    audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
    audioManager.isSpeakerphoneOn = true
    applySpeakerRoute()
    requestAudioFocus()
    onStatus("Conectando con Faro…")
    val request = Request.Builder().url(BuildConfig.REALTIME_URL).apply {
      header("Authorization", "Bearer $credential")
      header("X-Faro-Camera-Source", "phone")
    }.build()
    // KAN-250: cancelar el socket anterior de inmediato; el servidor no debe ver dos sesiones.
    socket?.cancel()
    socket = client.newWebSocket(request, listener)
  }

  private fun applySpeakerRoute() {
    val speaker =
        audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
    if (speaker != null) {
      runCatching { audioManager.setCommunicationDevice(speaker) }
    }
  }

  private fun applyPreferredDevices() {
    val record = recorder ?: return
    val mic =
        audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
    if (mic != null) runCatching { record.setPreferredDevice(mic) }
    applySpeakerRoute()
  }

  private fun requestAudioFocus() {
    if (focusRequest != null) return
    val attributes =
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    val request =
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(attributes)
            .setOnAudioFocusChangeListener { }
            .build()
    focusRequest = request
    runCatching { audioManager.requestAudioFocus(request) }
  }

  private fun scheduleReconnect(statusMessage: String, delayMs: Long = 2500) {
    if (!running.get() || reconnectScheduled) return
    reconnectScheduled = true
    releaseAudio()
    socket?.cancel()
    socket = null
    onStatus(statusMessage)
    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
      synchronized(this@MobileVoiceController) {
        reconnectScheduled = false
        if (running.get()) connect()
      }
    }, delayMs)
  }

  private fun startWatchdog() {
    if (watchdogThread?.isAlive == true) return
    watchdogThread =
        Thread {
              while (running.get()) {
                try {
                  Thread.sleep(3000)
                } catch (interrupted: InterruptedException) {
                  return@Thread
                }
                if (!running.get()) return@Thread
                val last = lastReadAt
                if (last > 0 && SystemClock.elapsedRealtime() - last > 8000) {
                  lastReadAt = SystemClock.elapsedRealtime()
                  onStatus("Reiniciando el audio de Faro…")
                  scheduleReconnect("Reiniciando el audio…")
                }
              }
            }
            .also { it.start() }
  }

  @Synchronized fun stop() {
    running.set(false)
    socket?.close(1000, "Sesión finalizada")
    socket = null
    releaseAudio()
    focusRequest?.let { runCatching { audioManager.abandonAudioFocusRequest(it) } }
    focusRequest = null
    runCatching { audioManager.clearCommunicationDevice() }
    audioManager.mode = AudioManager.MODE_NORMAL
    audioManager.isSpeakerphoneOn = false
    onStatus("Faro está en pausa")
  }

  fun submitImage(callId: String, jpeg: ByteArray) {
    val message = JSONObject().put("type", "camera_image").put("call_id", callId)
        .put("mime_type", "image/jpeg").put("data", Base64.encodeToString(jpeg, Base64.NO_WRAP)).toString()
    if (socket?.send(message) != true) onStatus("No se pudo enviar la imagen")
  }

  /** KAN-68: tells the backend an image could not be captured, so it never retries and reopens the camera. */
  fun submitCameraError(callId: String, message: String) {
    val event = JSONObject().put("type", "camera_error").put("call_id", callId).put("message", message).toString()
    socket?.send(event)
  }

  internal fun submitLocationAnswer(result: LocationAnswerResult) {
    if (socket?.send(result.toWireMessage()) != true) {
      onStatus("No se pudo enviar la respuesta de ubicación")
    }
  }

  private val listener = object : WebSocketListener() {
    override fun onOpen(webSocket: WebSocket, response: Response): Unit = synchronized(this@MobileVoiceController) {
      if (!running.get() || socket !== webSocket) return@synchronized
      reconnectScheduled = false
      if (!initAudio()) {
        // KAN-251: si otro dispositivo/app tiene el microfono, se reintenta; la sesion NO se cierra.
        scheduleReconnect("Micrófono ocupado; reintentando…", delayMs = 6000)
        return@synchronized
      }
      onStatus("Faro está escuchando · di «Faro»")
      captureThread = Thread({ capture(webSocket) }, "Faro-Mobile-Audio").also { it.start() }
    }
    override fun onMessage(webSocket: WebSocket, bytes: ByteString): Unit = synchronized(this@MobileVoiceController) {
      if (!running.get() || socket !== webSocket) return@synchronized
      // KAN-251: si la cola de audio se llena, se descarta el excedente; NUNCA se corta la conversacion.
      val active = playback ?: return@synchronized
      if (!active.enqueue(bytes.toByteArray())) {
        runCatching { active.clearAll() }
        if (!active.enqueue(bytes.toByteArray())) {
          android.util.Log.w("FaroMovil", "audio descartado: cola llena (${bytes.size} bytes)")
        }
      }
    }
    override fun onMessage(webSocket: WebSocket, text: String): Unit = synchronized(this@MobileVoiceController) {
      if (!running.get() || socket !== webSocket) return@synchronized
      if (text.startsWith("AUDIO_START:")) {
        runCatching { JSONObject(text.removePrefix("AUDIO_START:")) }.onSuccess {
          playback?.begin(it.optString("item_id"), it.optInt("content_index"))
        }
      } else if (text == "AUDIO_CLEAR") {
        playback?.clearAll()?.forEach {
          webSocket.send(JSONObject().put("type", "audio_playback_cleared")
              .put("item_id", it.itemId).put("content_index", it.contentIndex)
              .put("audio_end_ms", it.audioEndMs).toString())
        }
      } else if (text.startsWith("FARO_TEXT:")) {
        FaroTextProtocol.parse(text)?.let(onFaroText)
      } else if (text.startsWith("SHOW_IMAGE:")) {
        onShowImage(text.removePrefix("SHOW_IMAGE:"))
      } else if (text.startsWith("CAMERA_REQUEST:")) {
        val raw = text.removePrefix("CAMERA_REQUEST:")
        val callId = runCatching { JSONObject(raw).optString("call_id") }.getOrDefault(raw)
        if (callId.isNotBlank()) onCameraRequest(callId)
      } else {
        LocationAnswerProtocol.requestCallId(text)?.let(onLocationAnswerRequest)
        if (text.startsWith("ERROR:")) onStatus("Faro no está disponible ahora")
      }
    }
    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?): Unit = synchronized(this@MobileVoiceController) {
      if (socket !== webSocket) return@synchronized
      if (running.get()) scheduleReconnect("O conexión caeu; reconectando…") else stop()
    }
    override fun onClosed(webSocket: WebSocket, code: Int, reason: String): Unit = synchronized(this@MobileVoiceController) {
      if (socket !== webSocket) return@synchronized
      if (running.get()) scheduleReconnect("Faro perdeu a conexión; reconectando…") else stop()
    }
  }

  private fun initAudio(): Boolean {
    // Permission can be revoked while the WebSocket is connecting, so repeat the start-time check
    // immediately before constructing AudioRecord.
    if (
        ActivityCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
    ) {
      onStatus("Permite el micrófono para hablar con Faro")
      return false
    }
    val inSize = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, FORMAT)
    val outSize = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, FORMAT)
    if (inSize <= 0 || outSize <= 0) return false
    audioManager.isMicrophoneMute = false
    recorder = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE, AudioFormat.CHANNEL_IN_MONO, FORMAT, inSize * 2)
    // KAN-247: con las gafas conectadas el sistema puede enrutar el micro al HFP de las gafas,
    // que no entrega audio fiable. Forzamos el microfono del propio movil.
    val phoneMic = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
    if (phoneMic != null) runCatching { recorder?.setPreferredDevice(phoneMic) }
    lastReadAt = SystemClock.elapsedRealtime()
    val callback =
        object : AudioDeviceCallback() {
          override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            applyPreferredDevices()
          }
          override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            applyPreferredDevices()
          }
        }
    deviceCallback = callback
    runCatching {
      audioManager.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper()))
    }
    val player = AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        .setAudioFormat(AudioFormat.Builder().setEncoding(FORMAT).setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
        .setBufferSizeInBytes(outSize * 4).setTransferMode(AudioTrack.MODE_STREAM).build()
    if (recorder?.state != AudioRecord.STATE_INITIALIZED || player.state != AudioTrack.STATE_INITIALIZED) { player.release(); releaseAudio(); return false }
    player.play()
    // KAN-247: la voz de Faro debe salir por el altavoz del movil, no por las gafas.
    val phoneSpeaker = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
    if (phoneSpeaker != null) runCatching { player.setPreferredDevice(phoneSpeaker) }
    val activeRecord = recorder
    if (activeRecord != null) {
      if (AcousticEchoCanceler.isAvailable()) {
        echoCanceler = runCatching { AcousticEchoCanceler.create(activeRecord.audioSessionId) }.getOrNull()
        echoCanceler?.setEnabled(true)
      }
      if (NoiseSuppressor.isAvailable()) {
        noiseSuppressor = runCatching { NoiseSuppressor.create(activeRecord.audioSessionId) }.getOrNull()
        noiseSuppressor?.setEnabled(true)
      }
    }
    playback = InterruptiblePlayback(object : InterruptiblePlayback.Sink {
      override fun write(data: ByteArray, offset: Int, count: Int) = player.write(data, offset, count, AudioTrack.WRITE_NON_BLOCKING)
      override fun playedFrames() = player.playbackHeadPosition.toLong() and 0xffffffffL
      override fun flush() { player.pause(); player.flush(); player.play() }
      override fun release() { try { player.pause(); player.flush() } finally { player.release() } }
    }, onError = { error ->
      // KAN-251: un fallo del altavoz no debe tumbar la conversacion; se registra y se sigue escuchando.
      android.util.Log.w("FaroMovil", "fallo de reproduccion: ${error.message}")
    })
    return true
  }

  private fun capture(webSocket: WebSocket) {
    val record = recorder ?: return
    val buffer = ByteArray(2400)
    runCatching {
      record.startRecording()
      while (running.get() && socket === webSocket && recorder === record && !Thread.currentThread().isInterrupted) {
        val count = record.read(buffer, 0, buffer.size)
        if (count > 0) {
          lastReadAt = SystemClock.elapsedRealtime()
          normalize(buffer, count)
          if (!webSocket.send(buffer.toByteString(0, count))) break
        }
      }
    }
  }

  /** AGC simple: amplifica tramas flojas (hasta 8x) para que Faro oiga sonidos bajos (p.ej. fuego). */
  private fun normalize(buffer: ByteArray, count: Int) {
    var maxAbs = 0
    var i = 0
    while (i + 1 < count) {
      val s = ((buffer[i].toInt() and 0xFF) or (buffer[i + 1].toInt() shl 8)).toShort().toInt()
      val a = if (s < 0) -s else s
      if (a > maxAbs) maxAbs = a
      i += 2
    }
    if (maxAbs < 300) return
    var gain = 20000.0 / maxAbs
    if (gain < 1.0) gain = 1.0
    if (gain > 4.0) gain = 4.0
    if (gain <= 1.0) return
    i = 0
    while (i + 1 < count) {
      val s = ((buffer[i].toInt() and 0xFF) or (buffer[i + 1].toInt() shl 8)).toShort().toInt()
      var v = (s * gain).toInt()
      if (v > 32767) v = 32767 else if (v < -32768) v = -32768
      buffer[i] = (v and 0xFF).toByte()
      buffer[i + 1] = ((v shr 8) and 0xFF).toByte()
      i += 2
    }
  }

  private fun releaseAudio() {
    deviceCallback?.let { runCatching { audioManager.unregisterAudioDeviceCallback(it) } }
    deviceCallback = null
    echoCanceler?.release()
    echoCanceler = null
    noiseSuppressor?.release()
    noiseSuppressor = null
    val record = recorder
    recorder = null
    runCatching { record?.stop() }
    captureThread?.interrupt()
    captureThread?.join(1000)
    captureThread = null
    record?.release()
    playback?.close()
    playback = null
  }

  companion object { const val RATE = 24_000; const val FORMAT = AudioFormat.ENCODING_PCM_16BIT }
}
