package echo.music.iad1tya.lyrics

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody

internal object LyricsHttp {
  private val client =
    OkHttpClient.Builder()
      .connectTimeout(5, TimeUnit.SECONDS)
      .readTimeout(5, TimeUnit.SECONDS)
      .writeTimeout(5, TimeUnit.SECONDS)
      .followRedirects(true)
      .build()

  suspend fun get(
    url: String,
    headers: Map<String, String> = emptyMap(),
  ): String? =
    withContext(Dispatchers.IO) {
      val request =
        Request.Builder()
          .url(url)
          .apply { headers.forEach { (k, v) -> header(k, v) } }
          .get()
          .build()
      execute(request)
    }

  suspend fun post(
    url: String,
    body: RequestBody,
    headers: Map<String, String> = emptyMap(),
  ): String? =
    withContext(Dispatchers.IO) {
      val request =
        Request.Builder()
          .url(url)
          .apply { headers.forEach { (k, v) -> header(k, v) } }
          .post(body)
          .build()
      execute(request)
    }

  private fun execute(request: Request): String? =
    runCatching {
        client.newCall(request).execute().use { response ->
          if (!response.isSuccessful) return@use null
          response.body?.string()
        }
      }
      .getOrNull()
}
