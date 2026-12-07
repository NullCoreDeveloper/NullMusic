package echo.music.iad1tya.lyrics

import android.content.Context
import com.music.echo.metadata.cleaner.MetadataCleaner
import echo.music.iad1tya.constants.EnableMusixmatchKey
import echo.music.iad1tya.utils.dataStore
import echo.music.iad1tya.utils.get
import java.net.URLEncoder
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

object MusixmatchLyricsProvider : LyricsProvider {
  override val name = "Musixmatch"

  private const val BASE_URL = "https://apic-desktop.musixmatch.com/ws/1.1"
  private const val APP_ID = "web-desktop-app-v1.0"
  private val HEADERS =
    mapOf(
      "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36",
      "Accept" to "application/json",
      "Origin" to "https://www.musixmatch.com",
      "Referer" to "https://www.musixmatch.com/",
    )

  private val tokenMutex = Mutex()
  @Volatile private var cachedToken: String? = null
  @Volatile private var tokenFetchedAtMs: Long = 0L
  private const val TOKEN_TTL_MS = 10 * 60 * 1000L

  override fun isEnabled(context: Context): Boolean =
    context.dataStore[EnableMusixmatchKey] ?: true

  override suspend fun getLyrics(
    id: String,
    title: String,
    artist: String,
    duration: Int,
    album: String?,
  ): Result<String> = runCatching {
    val cleaned = MetadataCleaner.clean(title, artist)
    val trackQuery = cleaned.cleanTitle.ifBlank { title }.trim()
    val artistQuery = cleaned.primaryArtist.ifBlank { artist }.trim()
    if (trackQuery.isBlank()) throw IllegalStateException("Track title is empty")

    var token = getToken(forceRefresh = false) ?: throw IllegalStateException("No Musixmatch token")
    var responseJson = queryMacroSubtitles(trackQuery, artistQuery, duration, token)

    val statusCode =
      responseJson?.optJSONObject("message")?.optJSONObject("header")?.optInt("status_code") ?: 0
    if (statusCode == 401 || statusCode == 402 || statusCode == 403) {
      token = getToken(forceRefresh = true) ?: throw IllegalStateException("Musixmatch token rejected")
      responseJson = queryMacroSubtitles(trackQuery, artistQuery, duration, token)
    }

    val body =
      responseJson?.optJSONObject("message")?.optJSONObject("body")
        ?: throw IllegalStateException("Empty Musixmatch response")
    val macroCalls = body.optJSONObject("macro_calls")
      ?: throw IllegalStateException("Missing macro_calls")

    val synced =
      macroCalls
        .optJSONObject("track.subtitles.get")
        ?.optJSONObject("message")
        ?.optJSONObject("body")
        ?.optJSONArray("subtitle_list")
        ?.optJSONObject(0)
        ?.optJSONObject("subtitle")
        ?.optString("subtitle_body")
        ?.trim()

    if (!synced.isNullOrBlank()) {
      return@runCatching synced
    }

    val plain =
      macroCalls
        .optJSONObject("track.lyrics.get")
        ?.optJSONObject("message")
        ?.optJSONObject("body")
        ?.optJSONObject("lyrics")
        ?.optString("lyrics_body")
        ?.trim()

    if (!plain.isNullOrBlank()) {
      return@runCatching plain
    }

    throw IllegalStateException("Musixmatch lyrics not found")
  }

  private suspend fun getToken(forceRefresh: Boolean): String? =
    tokenMutex.withLock {
      val now = System.currentTimeMillis()
      val existing = cachedToken
      if (!forceRefresh && !existing.isNullOrBlank() && now - tokenFetchedAtMs < TOKEN_TTL_MS) {
        return existing
      }
      val url = "$BASE_URL/token.get?app_id=$APP_ID"
      val raw = LyricsHttp.get(url, HEADERS) ?: return null
      val json = runCatching { JSONObject(raw) }.getOrNull() ?: return null
      val token =
        json
          .optJSONObject("message")
          ?.optJSONObject("body")
          ?.optString("user_token")
          ?.takeIf { it.isNotBlank() && it != "UpgradeOnlyUpgradeOnlyUpgradeOnlyUpgradeOnly" }
      if (token != null) {
        cachedToken = token
        tokenFetchedAtMs = now
      }
      token
    }

  private suspend fun queryMacroSubtitles(
    title: String,
    artist: String,
    duration: Int,
    token: String,
  ): JSONObject? {
    val encTitle = URLEncoder.encode(title, "UTF-8")
    val encArtist = URLEncoder.encode(artist, "UTF-8")
    val encToken = URLEncoder.encode(token, "UTF-8")
    val durationParam =
      if (duration > 0) "&f_subtitle_length=$duration&f_subtitle_length_max_deviation=10" else ""
    val url =
      "$BASE_URL/macro.subtitles.get?format=json&namespace=lyrics_richsynched&subtitle_format=lrc" +
        "&app_id=$APP_ID&usertoken=$encToken&q_track=$encTitle&q_artist=$encArtist$durationParam"
    val raw = LyricsHttp.get(url, HEADERS) ?: return null
    return runCatching { JSONObject(raw) }.getOrNull()
  }
}
