package com.music.lrclib

import com.music.lrclib.models.Track
import com.music.lrclib.models.bestMatchingFor
import com.music.lrclib.models.bestMatchingForRelaxed
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.serialization.kotlinx.json.json
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import okhttp3.Dns

object LrcLib {
  private val ipv4FirstDns = Dns { hostname ->
    InetAddress.getAllByName(hostname).sortedBy { if (it is Inet4Address) 0 else 1 }
  }

  private val client by lazy {
    HttpClient(OkHttp) {
      engine {
        config {
          dns(ipv4FirstDns)
          connectTimeout(4, TimeUnit.SECONDS)
          readTimeout(6, TimeUnit.SECONDS)
          writeTimeout(5, TimeUnit.SECONDS)
        }
      }

      install(ContentNegotiation) {
        json(
          Json {
            isLenient = true
            ignoreUnknownKeys = true
          },
        )
      }

      defaultRequest { url("https://lrclib.net") }

      expectSuccess = true
    }
  }

  private fun cleanTitle(title: String, artist: String = ""): String {
    return com.music.echo.metadata.cleaner.MetadataCleaner.clean(title, artist)
      .toSearchQuery()
      .first
  }

  private fun cleanArtist(artist: String, title: String = ""): String {
    return com.music.echo.metadata.cleaner.MetadataCleaner.clean(title, artist)
      .toSearchQuery()
      .second
  }

  private suspend fun queryLyricsWithParams(
    trackName: String? = null,
    artistName: String? = null,
    albumName: String? = null,
    query: String? = null,
  ): List<Track> = runCatching {
    client
      .get("/api/search") {
        if (query != null) parameter("q", query)
        if (trackName != null) parameter("track_name", trackName)
        if (artistName != null) parameter("artist_name", artistName)
        if (albumName != null) parameter("album_name", albumName)
      }
      .body<List<Track>>()
  }
    .getOrDefault(emptyList())

  private suspend fun queryLyrics(
    artist: String,
    title: String,
    album: String? = null,
  ): List<Track> {
    val cleaned = com.music.echo.metadata.cleaner.MetadataCleaner.clean(title, artist)
    val (cleanedTitle, cleanedArtist) = cleaned.toSearchQuery()
    val primaryArtist = cleaned.primaryArtist

    // Strategy 1: Search with cleaned title and primary artist
    var results =
      queryLyricsWithParams(trackName = cleanedTitle, artistName = primaryArtist, albumName = album)
        .filter { it.syncedLyrics != null || it.plainLyrics != null }

    if (results.isNotEmpty()) return results

    // Strategy 1b: Fallback to full cleaned artist if different from primary artist
    if (primaryArtist != cleanedArtist) {
      results =
        queryLyricsWithParams(
            trackName = cleanedTitle,
            artistName = cleanedArtist,
            albumName = album,
          )
          .filter { it.syncedLyrics != null || it.plainLyrics != null }

      if (results.isNotEmpty()) return results
    }

    // Strategy 2: Combined keyword search before title-only search so artist differences still rank
    val combinedQuery = listOf(primaryArtist, cleanedTitle).filter { it.isNotBlank() }.joinToString(" ")
    if (combinedQuery.isNotBlank()) {
      results =
        queryLyricsWithParams(query = combinedQuery).filter {
          it.syncedLyrics != null || it.plainLyrics != null
        }

      if (results.isNotEmpty()) return results
    }

    // Strategy 3: Search with cleaned title only (artist might be formatted differently)
    results =
      queryLyricsWithParams(trackName = cleanedTitle).filter {
        it.syncedLyrics != null || it.plainLyrics != null
      }

    if (results.isNotEmpty()) return results

    // Strategy 4: Use q parameter with just title
    results =
      queryLyricsWithParams(query = cleanedTitle).filter {
        it.syncedLyrics != null || it.plainLyrics != null
      }

    if (results.isNotEmpty()) return results

    // Strategy 5: Try original title if different from cleaned
    if (cleanedTitle != title.trim()) {
      results =
        queryLyricsWithParams(trackName = title.trim(), artistName = artist.trim()).filter {
          it.syncedLyrics != null || it.plainLyrics != null
        }
    }

    return results
  }

  private val LRC_TIMESTAMP_REGEX = Regex("""\[\d{1,2}:\d{2}(?:\.\d{1,3})?\]\s*""")

  internal fun selectBestLyrics(
    tracks: List<Track>,
    duration: Int,
    cleanedTitle: String,
    cleanedArtist: String,
  ): String? {
    if (tracks.isEmpty()) return null
    if (duration == -1) {
      return tracks
        .bestMatchingFor(-1, cleanedTitle, cleanedArtist)
        ?.let { track -> track.syncedLyrics ?: track.plainLyrics }
    }

    val strictMatch =
      tracks
        .bestMatchingForRelaxed(duration)
        ?.let { track -> track.syncedLyrics ?: track.plainLyrics }
    if (strictMatch != null) return strictMatch

    // Fallback для Slowed / Speed Up / Reverb и версий с другим интро:
    // при большом расхождении длительности отдаём текст без таймкодов, чтобы не было рассинхрона.
    val metadataMatch = tracks.bestMatchingFor(-1, cleanedTitle, cleanedArtist) ?: return null
    val durationDiff = abs(metadataMatch.duration.toInt() - duration)
    if (durationDiff <= 10) {
      return metadataMatch.syncedLyrics ?: metadataMatch.plainLyrics
    }
    return metadataMatch.plainLyrics?.takeIf { it.isNotBlank() }
      ?: metadataMatch.syncedLyrics
        ?.lines()
        ?.joinToString("\n") { line -> line.replace(LRC_TIMESTAMP_REGEX, "").trimEnd() }
        ?.takeIf { it.isNotBlank() }
  }

  suspend fun getLyrics(
    title: String,
    artist: String,
    duration: Int,
    album: String? = null,
  ) = runCatching {
    val (cleanedTitle, cleanedArtist) =
      com.music.echo.metadata.cleaner.MetadataCleaner.clean(title, artist).toSearchQuery()
    val tracks = queryLyrics(artist, title, album)

    val text = selectBestLyrics(tracks, duration, cleanedTitle, cleanedArtist)
    if (text != null) {
      return@runCatching LrcLib.Lyrics(text).text
    } else {
      throw IllegalStateException("Lyrics unavailable")
    }
  }

  suspend fun getAllLyrics(
    title: String,
    artist: String,
    duration: Int,
    album: String? = null,
    callback: (String) -> Unit,
  ) {
    val (cleanedTitle, cleanedArtist) =
      com.music.echo.metadata.cleaner.MetadataCleaner.clean(title, artist).toSearchQuery()
    val tracks = queryLyrics(artist, title, album)
    var count = 0
    var plain = 0

    val sortedTracks =
      when {
        duration == -1 -> {
          tracks.sortedByDescending { track ->
            var score = 0.0

            if (track.syncedLyrics != null) score += 1.0

            val titleSimilarity = calculateStringSimilarity(cleanedTitle, track.trackName)
            val artistSimilarity = calculateStringSimilarity(cleanedArtist, track.artistName)
            score += (titleSimilarity + artistSimilarity) / 2.0

            score
          }
        }
        else -> {
          tracks.sortedBy { abs(it.duration.toInt() - duration) }
        }
      }

    sortedTracks.forEach { track ->
      currentCoroutineContext().ensureActive()
      if (count <= 4) {
        if (track.syncedLyrics != null && duration == -1) {
          count++
          track.syncedLyrics.let(callback)
        } else {
          // Relaxed duration matching (±5 seconds)
          if (track.syncedLyrics != null && abs(track.duration.toInt() - duration) <= 5) {
            count++
            track.syncedLyrics.let(callback)
          }
          if (
            track.plainLyrics != null && abs(track.duration.toInt() - duration) <= 5 && plain == 0
          ) {
            count++
            plain++
            track.plainLyrics.let(callback)
          }
        }
      }
    }
  }

  private fun calculateStringSimilarity(str1: String, str2: String): Double {
    val s1 = str1.trim().lowercase()
    val s2 = str2.trim().lowercase()

    if (s1 == s2) return 1.0
    if (s1.isEmpty() || s2.isEmpty()) return 0.0

    return when {
      s1.contains(s2) || s2.contains(s1) -> 0.8
      else -> {
        val maxLength = maxOf(s1.length, s2.length)
        val distance = levenshteinDistance(s1, s2)
        1.0 - (distance.toDouble() / maxLength)
      }
    }
  }

  private fun levenshteinDistance(str1: String, str2: String): Int {
    val len1 = str1.length
    val len2 = str2.length
    val matrix = Array(len1 + 1) { IntArray(len2 + 1) }

    for (i in 0..len1) matrix[i][0] = i
    for (j in 0..len2) matrix[0][j] = j

    for (i in 1..len1) {
      for (j in 1..len2) {
        val cost = if (str1[i - 1] == str2[j - 1]) 0 else 1
        matrix[i][j] =
          minOf(
            matrix[i - 1][j] + 1, // deletion
            matrix[i][j - 1] + 1, // insertion
            matrix[i - 1][j - 1] + cost, // substitution
          )
      }
    }

    return matrix[len1][len2]
  }

  suspend fun lyrics(
    artist: String,
    title: String,
  ) = runCatching { queryLyrics(artist = artist, title = title, album = null) }

  @JvmInline
  value class Lyrics(
    val text: String,
  ) {
    val sentences
      get() = runCatching {
        buildMap {
          put(0L, "")
          text
            .trim()
            .lines()
            .filter { it.length >= 10 }
            .forEach {
              put(
                it[8].digitToInt() * 10L +
                  it[7].digitToInt() * 100 +
                  it[5].digitToInt() * 1000 +
                  it[4].digitToInt() * 10000 +
                  it[2].digitToInt() * 60 * 1000 +
                  it[1].digitToInt() * 600 * 1000,
                it.substring(10),
              )
            }
        }
      }
        .getOrNull()
  }
}
