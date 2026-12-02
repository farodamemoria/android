package com.faro.memoria.mobile

/**
 * KAN-68: una sola captura de cámara a la vez.
 *
 * Las peticiones extra del backend se responden con un camera_error en vez de reabrir la cámara,
 * y la cámara nunca se relanza automáticamente al terminar un análisis.
 */
class CameraCaptureGate(private val clock: () -> Long = System::currentTimeMillis) {
  private var inFlight = false
  private var pendingCallId: String? = null
  private var startedAtMs = 0L
  private var lastFinishedAtMs = 0L

  companion object {
    // KAN-68: tras cerrar la camara no se reabre sola durante este tiempo.
    const val AUTO_COOLDOWN_MS = 15_000L
  }

  val isInFlight: Boolean
    get() = inFlight

  private fun stale(): Boolean = clock() - startedAtMs > 20_000

  private fun coolingDown(): Boolean =
      lastFinishedAtMs > 0 && clock() - lastFinishedAtMs < AUTO_COOLDOWN_MS

  /** Petición del backend: true cuando la cámara debe abrirse ahora. */
  fun beginAuto(callId: String): Boolean {
    if (inFlight && !stale()) return false
    // KAN-68: si acaba de cerrarse, se responde sin reabrir (el analisis ya esta hecho).
    if (coolingDown()) return false
    pendingCallId = callId
    inFlight = true
    startedAtMs = clock()
    return true
  }

  /** Captura pedida por el usuario (botón): true cuando la cámara debe abrirse ahora. */
  fun beginUser(): Boolean {
    if (inFlight && !stale()) return false
    pendingCallId = null
    inFlight = true
    startedAtMs = clock()
    return true
  }

  /** Captura terminada (o fallida): devuelve el call id que hay que responder, si lo hay. */
  fun finish(): String? {
    inFlight = false
    lastFinishedAtMs = clock()
    val id = pendingCallId
    pendingCallId = null
    return id
  }
}
