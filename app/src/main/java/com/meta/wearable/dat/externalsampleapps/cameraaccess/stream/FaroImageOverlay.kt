package com.meta.wearable.dat.externalsampleapps.cameraaccess.stream

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import com.meta.wearable.dat.externalsampleapps.cameraaccess.BuildConfig
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * KAN-259: imagen que Faro pide enseñar en el movil (foto de un familiar, mapa del llavero...).
 * El servidor la manda como `SHOW_IMAGE:{url|image_base64, caption, duration_seconds}`.
 */
data class FaroImageOverlay(
    val url: String? = null,
    val imageBase64: String? = null,
    val caption: String = "",
    val durationSeconds: Int = 20,
)

object FaroImageLoader {
  private val client =
      OkHttpClient.Builder()
          .connectTimeout(10, TimeUnit.SECONDS)
          .readTimeout(20, TimeUnit.SECONDS)
          .build()

  /** Descarga/decodifica la imagen. Se llama siempre fuera del hilo principal. */
  fun load(overlay: FaroImageOverlay): Bitmap? {
    val bytes =
        overlay.imageBase64?.let { raw ->
          runCatching { Base64.decode(raw, Base64.DEFAULT) }.getOrNull()
        } ?: overlay.url?.let { fetch(it) }
    if (bytes == null || bytes.isEmpty()) return null
    return runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }.getOrNull()
  }

  private fun fetch(url: String): ByteArray? =
      runCatching {
            val builder = Request.Builder().url(url).header("User-Agent", "FaroCamara/1.0")
            if (url.startsWith(BuildConfig.AURA_BACKEND_URL.trimEnd('/'))) {
              builder.header("Authorization", "Bearer ${BuildConfig.AURA_ACCESS_TOKEN}")
            }
            client.newCall(builder.build()).execute().use { response ->
              if (!response.isSuccessful) null else response.body?.bytes()
            }
          }
          .getOrNull()
}

/** Enlace a Google Maps si la imagen es un mapa con coordenadas. */
fun mapsLinkFor(overlay: FaroImageOverlay): String? {
  val url = overlay.url ?: return null
  // OSM: center=lat,lon | markers=lat,lon
  Regex("(?:center|markers)=(-?\\d+(?:\\.\\d+)?)[,%2C]+(-?\\d+(?:\\.\\d+)?)").find(url)?.let {
    return "https://www.google.com/maps/search/?api=1&query=${it.groupValues[1]},${it.groupValues[2]}"
  }
  // Yandex: ll=lon,lat | pt=lon,lat  (ojo: longitud primero)
  Regex("[?&](?:ll|pt)=(-?\\d+(?:\\.\\d+)?),(-?\\d+(?:\\.\\d+)?)").find(url)?.let {
    return "https://www.google.com/maps/search/?api=1&query=${it.groupValues[2]},${it.groupValues[1]}"
  }
  return null
}
