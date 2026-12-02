package com.faro.memoria.mobile

/**
 * KAN-259: enlace a Google Maps cuando la imagen que envia Faro es un mapa con coordenadas.
 * Soporta el formato de OSM (center=lat,lon) y el de Yandex (ll=lon,lat).
 */
internal fun mapsLinkFor(url: String): String? {
  if (url.isBlank()) return null
  Regex("(?:center|markers)=(-?\\d+(?:\\.\\d+)?)[,%2C]+(-?\\d+(?:\\.\\d+)?)").find(url)?.let {
    return "https://www.google.com/maps/search/?api=1&query=${it.groupValues[1]},${it.groupValues[2]}"
  }
  Regex("[?&](?:ll|pt)=(-?\\d+(?:\\.\\d+)?),(-?\\d+(?:\\.\\d+)?)").find(url)?.let {
    return "https://www.google.com/maps/search/?api=1&query=${it.groupValues[2]},${it.groupValues[1]}"
  }
  return null
}
