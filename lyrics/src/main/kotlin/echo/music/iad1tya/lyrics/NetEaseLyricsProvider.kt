package echo.music.iad1tya.lyrics

import android.content.Context
import com.music.echo.metadata.cleaner.MetadataCleaner
import echo.music.iad1tya.constants.EnableNetEaseKey
import echo.music.iad1tya.utils.dataStore
import echo.music.iad1tya.utils.get
import kotlin.math.abs
import okhttp3.FormBody
import org.json.JSONObject

object NetEaseLyricsProvider : LyricsProvider {
  override val name = "NetEase"
  override val handlesMetadataCleaning = true

  private val HEADERS =
    mapOf(
      "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36",
      "Referer" to "https://music.163.com/",
      "Origin" to "https://music.163.com",
    )

  override fun isEnabled(context: Context): Boolean = context.dataStore[EnableNetEaseKey] ?: true

  override suspend fun getLyrics(
    id: String,
    title: String,
    artist: String,
    duration: Int,
    album: String?,
  ): Result<String> = runCatching {
    val cleaned = MetadataCleaner.clean(title, artist)
    val trackTitle = cleaned.cleanTitle.ifBlank { title }.trim()
    val trackArtist = cleaned.primaryArtist.ifBlank { artist }.trim()
    val query = listOf(trackArtist, trackTitle).filter { it.isNotBlank() }.joinToString(" ")
    if (query.isBlank()) throw IllegalStateException("Empty search query")

    val songs = searchSongs(query).ifEmpty {
      if (trackTitle.isNotBlank() && trackTitle != query) searchSongs(trackTitle) else emptyList()
    }
    if (songs.isEmpty()) throw IllegalStateException("No matching NetEase song")

    val bestSong =
      songs
        .map { song -> song to scoreCandidate(song, trackTitle, trackArtist, duration) }
        .filter { it.second >= 35 }
        .maxByOrNull { it.second }
        ?.first ?: throw IllegalStateException("No confident NetEase song match")
    val bestSongId = bestSong.optLong("id", -1L)
    if (bestSongId <= 0L) throw IllegalStateException("Invalid NetEase song id")

    val lyricRaw =
      LyricsHttp.get("https://music.163.com/api/song/lyric?id=$bestSongId&lv=1&tv=-1", HEADERS)
        ?: throw IllegalStateException("NetEase lyric request failed")
    val lyricText =
      runCatching {
        JSONObject(lyricRaw).optJSONObject("lrc")?.optString("lyric")?.trim()
      }
        .getOrNull()

    if (lyricText.isNullOrBlank() || lyricText.contains("纯音乐，请欣赏")) {
      throw IllegalStateException("NetEase lyrics unavailable")
    }
    lyricText
  }

  private suspend fun searchSongs(query: String): List<JSONObject> {
    val body =
      FormBody.Builder()
        .add("s", query)
        .add("type", "1")
        .add("limit", "6")
        .add("offset", "0")
        .build()
    val raw = LyricsHttp.post("https://music.163.com/api/search/get", body, HEADERS) ?: return emptyList()
    val json = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyList()
    val arr = json.optJSONObject("result")?.optJSONArray("songs") ?: return emptyList()
    return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
  }

  private fun scoreCandidate(
    song: JSONObject,
    targetTitle: String,
    targetArtist: String,
    durationSec: Int,
  ): Int {
    var score = 0
    val songName = song.optString("name").lowercase()
    val targetLower = targetTitle.lowercase()
    if (songName == targetLower) score += 45 else if (songName.contains(targetLower)) score += 30

    val artistsArr = song.optJSONArray("artists")
    val artistNames =
      if (artistsArr != null) {
        (0 until artistsArr.length()).mapNotNull { artistsArr.optJSONObject(it)?.optString("name")?.lowercase() }
      } else emptyList()
    val artistLower = targetArtist.lowercase()
    if (artistLower.isNotBlank() && artistNames.any { it == artistLower || it.contains(artistLower) || artistLower.contains(it) }) {
      score += 35
    }

    val songDurSec = (song.optLong("duration", 0L) / 1000L).toInt()
    if (durationSec > 0 && songDurSec > 0) {
      val diff = abs(songDurSec - durationSec)
      score +=
        when {
          diff <= 4 -> 30
          diff <= 10 -> 15
          diff <= 20 -> 0
          else -> -25
        }
    }
    return score
  }
}
