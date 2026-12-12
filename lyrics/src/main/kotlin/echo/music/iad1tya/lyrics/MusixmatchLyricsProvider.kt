package echo.music.iad1tya.lyrics

import android.content.Context
import com.music.echo.metadata.cleaner.MetadataCleaner
import echo.music.iad1tya.constants.EnableMusixmatchKey
import echo.music.iad1tya.constants.MusixmatchUserTokenKey
import echo.music.iad1tya.utils.dataStore
import echo.music.iad1tya.utils.get
import java.net.URLEncoder
import kotlin.math.abs
import org.json.JSONObject

object MusixmatchLyricsProvider : LyricsProvider {
  override val name = "Musixmatch"
  override val handlesMetadataCleaning = true

  private const val WEB_BASE_URL = "https://www.musixmatch.com/ws/1.1"
  private const val DESKTOP_BASE_URL = "https://apic-desktop.musixmatch.com/ws/1.1"
  private const val APP_ID = "web-desktop-app-v1.0"
  private const val RATE_LIMIT_COOLDOWN_MS = 60_000L

  private val BASE_HEADERS =
    mapOf(
      "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36",
      "Accept" to "application/json",
      "Origin" to "https://www.musixmatch.com",
      "Referer" to "https://www.musixmatch.com/",
    )

  @Volatile private var rateLimitedUntilMs: Long = 0L

  fun normalizeUserToken(raw: String): String {
    var value = raw.trim().trim('"', '\'')
    if (value.startsWith("musixmatchUserToken=", ignoreCase = true)) {
      value = value.substringAfter("=")
    }
    value = value.substringBefore(";").trim().trim('"', '\'')
    return value
  }

  fun isValidToken(token: String): Boolean {
    val clean = normalizeUserToken(token)
    if (clean.length < 16) return false
    if (clean == "UpgradeOnlyUpgradeOnlyUpgradeOnlyUpgradeOnly") return false
    if (clean.all { it == '0' }) return false
    return true
  }

  override fun isEnabled(context: Context): Boolean {
    if (!(context.dataStore[EnableMusixmatchKey] ?: true)) return false
    val userToken = context.dataStore[MusixmatchUserTokenKey].orEmpty()
    return isValidToken(userToken)
  }

  override suspend fun getLyrics(
    id: String,
    title: String,
    artist: String,
    duration: Int,
    album: String?,
  ): Result<String> = runCatching {
    throw IllegalStateException("Musixmatch requires context token; use getLyrics(context, ...)")
  }

  override suspend fun getLyrics(
    context: Context,
    id: String,
    title: String,
    artist: String,
    duration: Int,
    album: String?,
  ): Result<String> = getLyricsWithContext(context, title, artist, duration)

  suspend fun getLyricsWithContext(
    context: Context,
    title: String,
    artist: String,
    duration: Int,
  ): Result<String> = runCatching {
    val now = System.currentTimeMillis()
    if (now < rateLimitedUntilMs) {
      throw IllegalStateException("Musixmatch rate limited")
    }

    val token = normalizeUserToken(context.dataStore[MusixmatchUserTokenKey].orEmpty())
    if (!isValidToken(token)) {
      throw IllegalStateException("Musixmatch user token is missing or invalid")
    }

    val cleaned = MetadataCleaner.clean(title, artist)
    val trackQuery = cleaned.cleanTitle.ifBlank { title }.trim()
    val artistQuery = cleaned.primaryArtist.ifBlank { artist }.trim()
    if (trackQuery.isBlank()) throw IllegalStateException("Track title is empty")

    val responseJson =
      queryMacroSubtitles(WEB_BASE_URL, trackQuery, artistQuery, duration, token)
        ?: queryMacroSubtitles(DESKTOP_BASE_URL, trackQuery, artistQuery, duration, token)
        ?: throw IllegalStateException("Empty Musixmatch response")

    val statusCode =
      responseJson.optJSONObject("message")?.optJSONObject("header")?.optInt("status_code") ?: 0
    if (statusCode == 401 || statusCode == 402 || statusCode == 403 || statusCode == 429) {
      rateLimitedUntilMs = System.currentTimeMillis() + RATE_LIMIT_COOLDOWN_MS
      throw IllegalStateException("Musixmatch rejected token with status $statusCode")
    }

    extractValidatedLyrics(responseJson, trackQuery, artistQuery, duration)
      ?: throw IllegalStateException("Musixmatch lyrics not found")
  }

  internal fun extractValidatedLyrics(
    responseJson: JSONObject,
    targetTitle: String,
    targetArtist: String,
    durationSec: Int,
  ): String? {
    val macroCalls =
      responseJson.optJSONObject("message")?.optJSONObject("body")?.optJSONObject("macro_calls")
        ?: return null

    val matchedTrack =
      macroCalls
        .optJSONObject("matcher.track.get")
        ?.optJSONObject("message")
        ?.optJSONObject("body")
        ?.optJSONObject("track")
    if (matchedTrack != null && !isTrackMatch(matchedTrack, targetTitle, targetArtist, durationSec)) {
      return null
    }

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
        ?.takeIf { it.isNotBlank() && !LyricsUtils.isHoneypotLyrics(it) }

    if (synced != null) return synced

    val plain =
      macroCalls
        .optJSONObject("track.lyrics.get")
        ?.optJSONObject("message")
        ?.optJSONObject("body")
        ?.optJSONObject("lyrics")
        ?.optString("lyrics_body")
        ?.trim()
        ?.takeIf { it.isNotBlank() && !LyricsUtils.isHoneypotLyrics(it) }

    return plain
  }

  private fun isTrackMatch(
    track: JSONObject,
    targetTitle: String,
    targetArtist: String,
    durationSec: Int,
  ): Boolean {
    val trackName = track.optString("track_name").lowercase().trim()
    val artistName = track.optString("artist_name").lowercase().trim()
    val titleLower = targetTitle.lowercase().trim()
    val artistLower = targetArtist.lowercase().trim()

    val titleMatches =
      trackName.isNotBlank() &&
        (trackName == titleLower ||
          trackName.contains(titleLower) ||
          titleLower.contains(trackName))
    if (!titleMatches) return false

    if (artistLower.isNotBlank() && artistName.isNotBlank()) {
      val artistMatches =
        artistName == artistLower ||
          artistName.contains(artistLower) ||
          artistLower.contains(artistName)
      if (!artistMatches) return false
    }

    val matchedDur = track.optInt("track_length", 0)
    if (durationSec > 0 && matchedDur > 0 && abs(matchedDur - durationSec) > 15) {
      return false
    }
    return true
  }

  private suspend fun queryMacroSubtitles(
    baseUrl: String,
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
      "$baseUrl/macro.subtitles.get?format=json&namespace=lyrics_richsynched&subtitle_format=lrc" +
        "&app_id=$APP_ID&usertoken=$encToken&q_track=$encTitle&q_artist=$encArtist$durationParam"
    val headers = BASE_HEADERS + ("Cookie" to "musixmatchUserToken=$token")
    val raw = LyricsHttp.get(url, headers) ?: return null
    return runCatching { JSONObject(raw) }.getOrNull()
  }
}
