package com.meta.wearable.dat.externalsampleapps.cameraaccess.stream

import android.util.Log
import okhttp3.OkHttpClient

/**
 * KAN-233: cerrar un OkHttpClient (shutdown del dispatcher y expulsión de la pool) abre y cierra
 * sockets, y Android prohibe el acceso a red en el hilo principal (NetworkOnMainThreadException al
 * destruir la Activity). Se libera siempre desde un hilo daemon.
 */
fun closeHttpClientQuietly(client: OkHttpClient, tag: String = "HttpClientCloser") {
  Thread({
        try {
          client.dispatcher.executorService.shutdown()
          client.connectionPool.evictAll()
        } catch (error: Throwable) {
          Log.w(tag, "No se pudo cerrar el cliente HTTP: ${error.message}")
        }
      },
      "http-client-close",
  )
      .apply { isDaemon = true }
      .start()
}
