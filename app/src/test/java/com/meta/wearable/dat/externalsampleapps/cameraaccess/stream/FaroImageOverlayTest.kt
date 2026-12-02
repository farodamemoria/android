package com.meta.wearable.dat.externalsampleapps.cameraaccess.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** KAN-259: el boton "Abrir en Maps" debe resolver mapas de OSM y de Yandex. */
class FaroImageOverlayTest {
  @Test
  fun yandexMapBuildsGoogleMapsLink() {
    val overlay =
        FaroImageOverlay(
            url =
                "https://static-maps.yandex.ru/1.x/?ll=-8.6621,42.6601&z=17&size=600,400&l=map"
                    + "&pt=-8.6621,42.6601,pm2rdm"
        )
    assertEquals(
        "https://www.google.com/maps/search/?api=1&query=42.6601,-8.6621",
        mapsLinkFor(overlay),
    )
  }

  @Test
  fun osmCenterBuildsGoogleMapsLink() {
    val overlay =
        FaroImageOverlay(url = "https://ejemplo.com/map?center=42.66,-8.66&zoom=15&size=600x400")
    assertEquals(
        "https://www.google.com/maps/search/?api=1&query=42.66,-8.66",
        mapsLinkFor(overlay),
    )
  }

  @Test
  fun photoHasNoMapsLink() {
    assertNull(mapsLinkFor(FaroImageOverlay(imageBase64 = "AAAA", caption = "Bibiana")))
  }
}
