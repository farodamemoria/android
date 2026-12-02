package com.faro.memoria.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NotificationSpeechTest {

  @Test
  fun `mensaje de whatsapp se lee con remitente y texto`() {
    assertEquals(
        "Mensaje de Bibiana: Hola Leonardo, ¿cómo estás?",
        NotificationSpeech.phraseFor(
            "com.whatsapp",
            "Bibiana",
            "Hola Leonardo, ¿cómo estás?",
            "msg",
        ),
    )
  }

  @Test
  fun `llamada entrante dice quien llama`() {
    assertEquals(
        "Llamada de José María",
        NotificationSpeech.phraseFor("com.android.dialer", "José María", "", "call"),
    )
  }

  @Test
  fun `llamada por categoria aunque el paquete no este en la lista`() {
    assertEquals(
        "Llamada de Bibiana",
        NotificationSpeech.phraseFor("com.otra.app", "Bibiana", "", "call"),
    )
  }

  @Test
  fun `mensaje sin texto usa solo el remitente`() {
    assertEquals(
        "Mensaje de Cloe",
        NotificationSpeech.phraseFor("org.telegram.messenger", "Cloe", "", "msg"),
    )
  }

  @Test
  fun `apps que no son mensajeria ni llamadas se ignoran`() {
    assertNull(NotificationSpeech.phraseFor("com.android.settings", "Ajustes", "Batería baja", null))
  }

  @Test
  fun `notificacion vacia se ignora`() {
    assertNull(NotificationSpeech.phraseFor("com.whatsapp", "", "", "msg"))
  }
}
