package echo.music.iad1tya.ai

import android.content.Context
import echo.music.iad1tya.api.OpenRouterService
import echo.music.iad1tya.constants.AiModelProviderKey
import echo.music.iad1tya.constants.AiProviderKey
import echo.music.iad1tya.constants.OpenRouterApiKey
import echo.music.iad1tya.constants.OpenRouterBaseUrlKey
import echo.music.iad1tya.constants.OpenRouterModelKey
import echo.music.iad1tya.utils.dataStore
import echo.music.iad1tya.utils.get
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

internal object AiChatHelper {
  private val client =
    OkHttpClient.Builder()
      .connectTimeout(30, TimeUnit.SECONDS)
      .readTimeout(90, TimeUnit.SECONDS)
      .writeTimeout(30, TimeUnit.SECONDS)
      .build()

  suspend fun requestChatCompletion(
    context: Context,
    messages: JSONArray,
    fallbackContent: String,
    onLog: (suspend (String) -> Unit)? = null,
  ): String? {
    val aiProvider = context.dataStore.get(AiProviderKey, "OpenRouter")
    val apiKey = context.dataStore.get(OpenRouterApiKey, "")
    val baseUrl =
      context.dataStore.get(
        OpenRouterBaseUrlKey,
        "https://openrouter.ai/api/v1/chat/completions",
      )
    val model = context.dataStore.get(OpenRouterModelKey, "openrouter/free")
    val modelProvider = context.dataStore.get(AiModelProviderKey, "")

    if (apiKey.isEmpty() && aiProvider != "Custom") {
      onLog?.invoke("API Key is missing. Please set it in Settings.")
      return null
    }

    if (!OpenRouterService.isUrlSafe(baseUrl)) {
      onLog?.invoke("Restricted or unsafe AI endpoint destination.")
      return null
    }

    val requestBody =
      JSONObject()
        .apply {
          put("model", model)
          put("messages", messages)
          OpenRouterService.applyProviderRouting(this, modelProvider)
          OpenRouterService.applyReasoningSuppression(this, baseUrl)
        }
        .toString()
        .toRequestBody("application/json".toMediaType())

    val request =
      Request.Builder()
        .url(baseUrl)
        .apply {
          if (apiKey.isNotBlank()) {
            addHeader("Authorization", "Bearer $apiKey")
          }
        }
        .post(requestBody)
        .build()

    return try {
      val response = client.newCall(request).execute()
      response.use {
        if (!it.isSuccessful) {
          onLog?.invoke("AI Request failed: ${it.code}")
          return null
        }

        val responseString = it.body?.string() ?: return null
        val responseJson = JSONObject(responseString)
        val choices = responseJson.optJSONArray("choices") ?: return null
        choices.optJSONObject(0)?.optJSONObject("message")?.optString("content") ?: fallbackContent
      }
    } catch (e: Exception) {
      onLog?.invoke("Network error: ${e.message}")
      null
    }
  }
}
