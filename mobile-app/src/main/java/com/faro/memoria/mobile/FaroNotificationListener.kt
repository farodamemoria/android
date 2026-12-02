package com.faro.memoria.mobile

import android.app.Notification
import android.content.Context
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.speech.tts.TextToSpeech
import java.util.Locale

/**
 * KAN-152: lee en voz alta las notificaciones (WhatsApp, Telegram, SMS...) y avisa de las
 * llamadas entrantes con el nombre del contacto. Requiere que el usuario conceda
 * "Acceso a notificaciones" y se puede pausar desde Faro Movil.
 */
class FaroNotificationListener : NotificationListenerService() {
  private var tts: TextToSpeech? = null
  private val lastSpoken = HashMap<String, Long>()

  companion object {
    private const val DEDUP_MS = 20_000L
  }

  override fun onCreate() {
    super.onCreate()
    tts =
        TextToSpeech(this) { status ->
          if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale("es", "ES")
          }
        }
  }

  override fun onNotificationPosted(sbn: StatusBarNotification?) {
    val notification = sbn?.notification ?: return
    val packageName = sbn.packageName ?: return
    if (packageName == applicationContext.packageName) return
    val preferences = getSharedPreferences("faro-mobile", Context.MODE_PRIVATE)
    if (!preferences.getBoolean("read_notifications", true)) return
    val extras = notification.extras ?: return
    val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
    val text =
        (extras.getCharSequence(Notification.EXTRA_TEXT)
                ?: extras.getCharSequence(Notification.EXTRA_BIG_TEXT))
            ?.toString()
            ?.trim()
            .orEmpty()
    val phrase =
        NotificationSpeech.phraseFor(packageName, title, text, notification.category) ?: return
    val key = "$packageName|$title|$text"
    val moment = System.currentTimeMillis()
    val previous = lastSpoken[key]
    if (previous != null && moment - previous < DEDUP_MS) return
    if (lastSpoken.size > 50) lastSpoken.clear()
    lastSpoken[key] = moment
    tts?.speak(phrase.take(300), TextToSpeech.QUEUE_ADD, null, "faro-notification")
    android.util.Log.i("FaroNotify", "Notificacion leida: ${phrase.take(120)}")
  }

  override fun onDestroy() {
    tts?.stop()
    tts?.shutdown()
    tts = null
    super.onDestroy()
  }
}
