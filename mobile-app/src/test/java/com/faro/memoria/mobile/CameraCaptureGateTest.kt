package com.faro.memoria.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraCaptureGateTest {

  @Test
  fun `una peticion abre la camara y la segunda no la reabre`() {
    val gate = CameraCaptureGate()
    assertTrue(gate.beginAuto("call-1"))
    assertFalse(gate.beginAuto("call-2"))
    assertTrue(gate.isInFlight)
  }

  @Test
  fun `finish devuelve el call id pendiente una sola vez`() {
    val gate = CameraCaptureGate()
    gate.beginAuto("call-1")
    assertEquals("call-1", gate.finish())
    assertNull(gate.finish())
    assertFalse(gate.isInFlight)
  }

  @Test
  fun `tras terminar no reabre hasta pasar el enfriamiento`() {
    var now = 1_000L
    val gate = CameraCaptureGate { now }
    assertTrue(gate.beginAuto("call-1"))
    gate.finish()
    assertFalse(gate.beginAuto("call-2"))
    now += CameraCaptureGate.AUTO_COOLDOWN_MS + 1
    assertTrue(gate.beginAuto("call-3"))
    assertFalse(gate.beginAuto("call-4"))
  }

  @Test
  fun `el usuario puede abrir aunque este en enfriamiento`() {
    var now = 1_000L
    val gate = CameraCaptureGate { now }
    gate.beginAuto("call-1")
    gate.finish()
    assertTrue(gate.beginUser())
  }

  @Test
  fun `la captura del usuario no responde a ningun call id`() {
    val gate = CameraCaptureGate()
    assertTrue(gate.beginUser())
    assertFalse(gate.beginAuto("call-1"))
    assertNull(gate.finish())
  }

  @Test
  fun `mientras hay captura en curso el usuario no puede abrir otra`() {
    val gate = CameraCaptureGate()
    assertTrue(gate.beginAuto("call-1"))
    assertFalse(gate.beginUser())
  }
}
