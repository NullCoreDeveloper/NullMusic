package echo.music.iad1tya.lyrics

import android.content.Context
import androidx.core.text.HtmlCompat
import com.music.echo.metadata.cleaner.MetadataCleaner
import echo.music.iad1tya.constants.EnableGeniusKey
import echo.music.iad1tya.utils.dataStore
import echo.music.iad1tya.utils.get
import java.net.URLEncoder
import org.json.JSONObject

object GeniusLyricsProvider : LyricsProvider {
  override val name = "Genius"
  override val handlesMetadataCleaning = true

  private val HEADERS =
    mapOf(
      "User-Agent" to
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
      "Accept-Language" to "ru-RU,ru;q=0.9,en-US;q=0.8,en;q=0.7",
    )

  override fun isEnabled(context: Context): Boolean = context.dataStore[EnableGeniusKey] ?: true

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

    val encoded = URLEncoder.encode(query, "UTF-8")
    val searchRaw =
      LyricsHttp.get("https://genius.com/api/search/multi?per_page=5&q=$encoded", HEADERS)
        ?: throw IllegalStateException("Genius search failed")

    val songUrl =
      findBestSongUrl(searchRaw, trackTitle, trackArtist)
        ?: throw IllegalStateException("Genius song not found")

    val html = LyricsHttp.get(songUrl, HEADERS) ?: throw IllegalStateException("Genius page load failed")
    val lyrics = extractLyricsFromHtml(html)
    if (lyrics.isBlank() || lyrics.lines().count { it.isNotBlank() } < 2) {
      throw IllegalStateException("Genius lyrics empty")
    }
    lyrics
  }

  private fun findBestSongUrl(
    searchJson: String,
    targetTitle: String,
    targetArtist: String,
  ): String? {
    val root = runCatching { JSONObject(searchJson) }.getOrNull() ?: return null
    val sections = root.optJSONObject("response")?.optJSONArray("sections") ?: return null
    val titleLower = targetTitle.lowercase()
    val artistLower = targetArtist.lowercase()

    val candidates = mutableListOf<Pair<Int, String>>()
    for (i in 0 until sections.length()) {
      val section = sections.optJSONObject(i) ?: continue
      val hits = section.optJSONArray("hits") ?: continue
      for (j in 0 until hits.length()) {
        val hit = hits.optJSONObject(j) ?: continue
        if (hit.optString("type") != "song") continue
        val result = hit.optJSONObject("result") ?: continue
        val path = result.optString("path").takeIf { it.isNotBlank() } ?: continue
        val songUrl = if (path.startsWith("http")) path else "https://genius.com$path"
        val songTitle = result.optString("title").lowercase()
        val songArtist = result.optJSONObject("primary_artist")?.optString("name")?.lowercase().orEmpty()

        var score = 0
        if (songTitle == titleLower) score += 50
        else if (songTitle.contains(titleLower) || titleLower.contains(songTitle)) score += 30
        if (artistLower.isNotBlank()) {
          if (songArtist == artistLower || songArtist.contains(artistLower) || artistLower.contains(songArtist)) {
            score += 40
          }
        }
        if (score >= 30) {
          candidates.add(score to songUrl)
        }
      }
    }

    return candidates.maxByOrNull { it.first }?.second
  }

  private fun extractLyricsFromHtml(html: String): String {
    val containerMarker = Regex("""<div[^>]*data-lyrics-container="true"[^>]*>""", RegexOption.IGNORE_CASE)
    val openDivRegex = Regex("""<div\b[^>]*>""", RegexOption.IGNORE_CASE)
    val closeDivRegex = Regex("""</div>""", RegexOption.IGNORE_CASE)

    val blocks = mutableListOf<String>()
    var searchStart = 0
    while (true) {
      val match = containerMarker.find(html, searchStart) ?: break
      var depth = 1
      var cursor = match.range.last + 1
      val contentStart = cursor

      while (depth > 0 && cursor < html.length) {
        val nextOpen = openDivRegex.find(html, cursor)
        val nextClose = closeDivRegex.find(html, cursor) ?: break
        if (nextOpen != null && nextOpen.range.first < nextClose.range.first) {
          depth++
          cursor = nextOpen.range.last + 1
        } else {
          depth--
          if (depth == 0) {
            val innerHtml = html.substring(contentStart, nextClose.range.first)
            val cleanedBlock = cleanContainerHtml(innerHtml)
            if (cleanedBlock.isNotBlank()) {
              blocks.add(cleanedBlock)
            }
            searchStart = nextClose.range.last + 1
          } else {
            cursor = nextClose.range.last + 1
          }
        }
      }
      if (depth != 0) break
    }

    return blocks.joinToString("\n\n").trim()
  }

  private fun cleanContainerHtml(innerHtml: String): String {
    val withoutExcluded =
      innerHtml
        .replace(
          Regex("""<div[^>]*data-exclude-from-selection="true"[^>]*>[\s\S]*?</div>""", RegexOption.IGNORE_CASE),
          "",
        )
        .replace(Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE), "\n")
    val plain =
      HtmlCompat.fromHtml(withoutExcluded, HtmlCompat.FROM_HTML_MODE_LEGACY)
        .toString()
        .replace('\u00A0', ' ')
    return plain
      .lines()
      .map { it.trim() }
      .joinToString("\n")
      .replace(Regex("""\n{3,}"""), "\n\n")
      .trim()
  }
}
