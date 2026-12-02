package com.faro.memoria.mobile

import android.app.Notification

/**
 * KAN-152: decide que notificaciones se leen en voz alta y con que frase.
 * Separado del servicio para poder probarlo con tests unitarios.
 */
object NotificationSpeech {
  private val MESSAGING_PACKAGES =
      setOf(
          "com.whatsapp",
          "com.whatsapp.w4b",
          "org.telegram.messenger",
          "com.google.android.apps.messaging",
          "com.android.mms",
          "com.samsung.android.messaging",
      )
  private val CALL_PACKAGES =
      setOf(
          "com.android.dialer",
          "com.google.android.dialer",
          "com.android.incallui",
          "com.samsung.android.dialer",
      )

  fun phraseFor(packageName: String, title: String, text: String, category: String?): String? {
    val cleanTitle = title.trim()
    val cleanText = text.trim()
    val isCall = category == Notification.CATEGORY_CALL || packageName in CALL_PACKAGES
    if (!isCall && packageName !in MESSAGING_PACKAGES) return null
    return when {
      isCall -> "Llamada de ${cleanTitle.ifBlank { "un contacto" }}"
      cleanTitle.isNotBlank() && cleanText.isNotBlank() -> "Mensaje de $cleanTitle: $cleanText"
      cleanTitle.isNotBlank() -> "Mensaje de $cleanTitle"
      cleanText.isNotBlank() -> "Mensaje: $cleanText"
      else -> null
    }
  }
}
