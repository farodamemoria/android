package com.faro.memoria.mobile

import java.net.InetAddress
import java.net.UnknownHostException
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/**
 * KAN-259: en el Pixel la resolucion DNS del sistema falla a ratos para todas las apps
 * ("Unable to resolve host api.loginea.com"), aunque el resto de la red funciona.
 * Se usa el resolutor del sistema y, si falla, se pregunta por DNS sobre HTTPS a Cloudflare
 * (1.1.1.1) y a Google (8.8.8.8), que se piden por IP fija sin necesitar DNS.
 */
class DohDns(private val resolver: OkHttpClient) : Dns {

  override fun lookup(hostname: String): List<InetAddress> {
    try {
      val direct = Dns.SYSTEM.lookup(hostname)
      if (direct.isNotEmpty()) return direct
    } catch (_: UnknownHostException) {
      // Se intenta por DNS sobre HTTPS.
    }
    for (endpoint in endpoints(hostname)) {
      val addresses = query(endpoint)
      if (addresses.isNotEmpty()) return addresses
    }
    throw UnknownHostException("Sin DNS para $hostname")
  }

  private fun endpoints(hostname: String): List<String> =
      listOf(
          "https://1.1.1.1/dns-query?name=$hostname&type=A",
          "https://8.8.8.8/resolve?name=$hostname&type=A",
      )

  private fun query(url: String): List<InetAddress> =
      try {
        val request = Request.Builder().url(url).header("Accept", "application/dns-json").build()
        resolver.newCall(request).execute().use { response ->
          if (!response.isSuccessful) return emptyList()
          val payload = JSONObject(response.body?.string().orEmpty())
          val answers = payload.optJSONArray("Answer") ?: return emptyList()
          val found = mutableListOf<InetAddress>()
          for (index in 0 until answers.length()) {
            val data = answers.optJSONObject(index)?.optString("data").orEmpty()
            val looksLikeIpv4 = data.count { it == '.' } == 3 && data.all { it.isDigit() || it == '.' }
            if (!looksLikeIpv4) continue
            runCatching { InetAddress.getByName(data) }.getOrNull()?.let(found::add)
          }
          found
        }
      } catch (_: Exception) {
        emptyList()
      }

  companion object {
    fun install(builder: OkHttpClient.Builder): OkHttpClient.Builder {
      val resolver = OkHttpClient()
      return builder.dns(DohDns(resolver))
    }
  }
}
