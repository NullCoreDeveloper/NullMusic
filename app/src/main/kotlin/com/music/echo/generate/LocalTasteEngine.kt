package echo.music.iad1tya.generate

import com.music.innertube.YouTube
import com.music.innertube.models.SongItem
import com.music.innertube.models.WatchEndpoint
import echo.music.iad1tya.db.MusicDatabase
import echo.music.iad1tya.db.daos.RecommendationExclusionDao
import echo.music.iad1tya.db.daos.SongPlayStatsDao
import echo.music.iad1tya.db.entities.PlaylistEntity
import echo.music.iad1tya.db.entities.PlaylistSongMap
import echo.music.iad1tya.db.entities.SongPlayStatsEntity
import echo.music.iad1tya.models.toMediaMetadata
import echo.music.iad1tya.musicflow.toMusicFlowSongItem
import java.time.LocalTime
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

internal const val TASTE_DAILY_PLAYLIST_ID = "local_taste_daily_mix"
internal const val MAX_SUGGESTIONS = 25
internal const val MAX_PER_ARTIST = 2
internal const val PLAY_WEIGHT = 2.0f
internal const val SKIP_PENALTY = 3.0f
internal const val LIKED_BONUS = 5.0f
internal const val RECENCY_BONUS = 1.5f
internal const val TIME_OF_DAY_BONUS = 1.3f
internal const val RECENT_MIX_PENALTY = 4.0f

private val VERSION_TAG_PARENS_REGEX =
  Regex(
    """\s*[\(\[](?:[^)\]]*(?:official|lyric|lyrics|audio|video|music video|visualizer|live|acoustic|instrumental|remix|remaster|remastered|slowed|sped\s*up|reverb|clean|explicit|radio\s*edit|version|feat\.?|ft\.?)[^)\]]*)[\)\]]""",
    RegexOption.IGNORE_CASE,
  )
private val VERSION_TAG_DASH_REGEX =
  Regex(
    """\s*-\s*(?:official(?:\s+(?:audio|video|music\s+video|lyric\s+video))?|live(?:\s+at.*)?|acoustic|instrumental|remaster(?:ed)?(?:\s+\d{4})?|slowed.*|sped\s*up.*)$""",
    RegexOption.IGNORE_CASE,
  )
private val FEAT_SUFFIX_REGEX =
  Regex("""\s+(?:feat\.?|ft\.?|featuring)\s+.*$""", RegexOption.IGNORE_CASE)

/**
 * Produces a version-normalized key (`title|primaryArtist`) to collapse duplicate uploads such as
 * `(Official Audio)`, `(Live)`, `(Slowed)` or `(feat. ...)` variants of the same song.
 */
internal fun normalizedVersionTrackKey(title: String, artist: String): String {
  val strippedTitle =
    title
      .replace(VERSION_TAG_PARENS_REGEX, "")
      .replace(VERSION_TAG_DASH_REGEX, "")
      .replace(FEAT_SUFFIX_REGEX, "")
      .replace(Regex("""\s+"""), " ")
      .trim()
      .ifBlank { title.trim() }
  val primaryArtist =
    artist
      .split(",", "&", " x ", " X ", " feat.", " ft.", ignoreCase = true)
      .firstOrNull()
      ?.trim()
      .orEmpty()
      .ifBlank { artist.trim() }
  return trackKeyOf(strippedTitle, primaryArtist)
}

/**
 * Selects up to [count] unique seeds from [pool] using probability proportional to their taste
 * score so repeated runs vary while still favoring strong personal favorites.
 */
internal fun sampleWeightedSeeds(
  pool: List<SongPlayStatsEntity>,
  likedKeys: Set<String>,
  timeOfDay: String,
  count: Int,
  random: Random = Random.Default,
): List<SongPlayStatsEntity> {
  if (pool.size <= count || count <= 0) return pool.take(count.coerceAtLeast(0))
  val remaining = pool.toMutableList()
  val weights = remaining.map { scoreStats(it, likedKeys, timeOfDay).coerceAtLeast(0.5f) }.toMutableList()
  val picked = mutableListOf<SongPlayStatsEntity>()

  repeat(count) {
    val totalWeight = weights.sum()
    if (totalWeight <= 0f) {
      picked.add(remaining.removeAt(0))
      weights.removeAt(0)
    } else {
      var threshold = random.nextFloat() * totalWeight
      var chosenIdx = remaining.lastIndex
      for (i in weights.indices) {
        threshold -= weights[i]
        if (threshold <= 0f) {
          chosenIdx = i
          break
        }
      }
      picked.add(remaining.removeAt(chosenIdx))
      weights.removeAt(chosenIdx)
    }
  }
  return picked
}

/**
 * Picks up to [count] songs from a score-ordered list while capping tracks per primary artist to
 * keep playlists diverse, filling any shortfall from leftover candidates if needed.
 */
internal fun selectDiverseSongs(
  songs: List<SongItem>,
  count: Int,
  maxPerArtist: Int = MAX_PER_ARTIST,
): List<SongItem> {
  if (count <= 0 || songs.isEmpty()) return emptyList()
  val selected = mutableListOf<SongItem>()
  val selectedIds = HashSet<String>()
  val artistCounts = HashMap<String, Int>()
  val overflow = mutableListOf<SongItem>()

  for (song in songs) {
    if (selected.size >= count) break
    if (!selectedIds.add(song.id)) continue
    val primaryArtist =
      song.artists.firstOrNull()?.name?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
    if (primaryArtist == null) {
      selected.add(song)
      continue
    }
    val used = artistCounts[primaryArtist] ?: 0
    if (used < maxPerArtist) {
      artistCounts[primaryArtist] = used + 1
      selected.add(song)
    } else {
      overflow.add(song)
    }
  }

  if (selected.size < count) {
    for (song in overflow) {
      if (selected.size >= count) break
      selected.add(song)
    }
  }
  return selected
}

internal fun SongItem.passesContentFilters(
  hideExplicit: Boolean,
  hideVideoSongs: Boolean,
): Boolean = (!hideExplicit || !explicit) && (!hideVideoSongs || !isVideoSong)

private val MORNING = 6..11
private val AFTERNOON = 12..17
private val EVENING = 18..21

internal fun currentTimeOfDay(hour: Int = LocalTime.now().hour): String =
  when (hour) {
    in MORNING -> "morning"
    in AFTERNOON -> "afternoon"
    in EVENING -> "evening"
    else -> "night"
  }

internal fun scoreStats(
  stats: SongPlayStatsEntity,
  likedKeys: Set<String>,
  timeOfDay: String,
): Float {
  val isLiked = stats.trackKey in likedKeys
  val isRecent = System.currentTimeMillis() - stats.lastPlayedAtMillis < 7L * 86_400_000L

  val playMinutes = (stats.totalPlayTimeMs.coerceAtLeast(0L) / 60_000.0)
  val normalizedPlayTime = kotlin.math.ln(1.0 + playMinutes).toFloat()
  var score = normalizedPlayTime * PLAY_WEIGHT
  score -= stats.skipCount.toFloat() * SKIP_PENALTY
  if (isLiked) score += LIKED_BONUS
  if (isRecent) score += RECENCY_BONUS

  val hourBonus =
    when (timeOfDay) {
      "morning" -> if (isRecent) TIME_OF_DAY_BONUS else 1.0f
      "night" -> if (isLiked) TIME_OF_DAY_BONUS else 1.0f
      else -> 1.0f
    }
  score *= hourBonus
  return score.coerceAtLeast(0f)
}

internal fun applyCandidateFilter(stats: SongPlayStatsEntity): Boolean =
  stats.skipCount < 2 || stats.totalPlayTimeMs > 45_000L

@Singleton
open class LocalTasteEngine
@Inject
constructor(
  private val songPlayStatsDao: SongPlayStatsDao,
  private val recommendationExclusionDao: RecommendationExclusionDao,
  private val database: MusicDatabase? = null,
) {
  open suspend fun generate(count: Int = MAX_SUGGESTIONS): Result<String> =
    withContext(Dispatchers.IO) {
      try {
        val exclusions = recommendationExclusionDao.getAll().map { it.trackKey }.toSet()
        val timeOfDay = currentTimeOfDay()

        val now = System.currentTimeMillis()
        val thirtyDaysAgo = now - 30L * 86_400_000L

        val recentStats =
          songPlayStatsDao.mostPlayedSince(thirtyDaysAgo, limit = 100).ifEmpty {
            songPlayStatsDao.recentlyPlayed(limit = 20)
          }

        if (recentStats.isEmpty()) {
          return@withContext Result.failure(
            IllegalStateException("No listening history available yet"),
          )
        }

        val likedSongs = database?.likedSongsByRowIdAsc()?.firstOrNull().orEmpty()
        val likedKeys =
          likedSongs
            .map { song ->
              trackKeyOf(song.song.title, song.artists.joinToString(", ") { it.name })
            }
            .toSet()

        val eligibleSeeds =
          recentStats
            .filter { it.trackKey !in exclusions && applyCandidateFilter(it) }
            .sortedByDescending { scoreStats(it, likedKeys, timeOfDay) }

        if (eligibleSeeds.isEmpty()) {
          return@withContext Result.failure(
            IllegalStateException("All candidate tracks have been excluded"),
          )
        }

        val seedVideoIds =
          sampleWeightedSeeds(
              pool = eligibleSeeds.filter { it.videoId != null }.take(20),
              likedKeys = likedKeys,
              timeOfDay = timeOfDay,
              count = 5,
            )
            .mapNotNull { it.videoId }
            .distinct()

        val recentMixKeys = loadRecentTasteMixKeys()
        val expandedSongs = mutableListOf<SongItem>()
        val seenKeys = mutableSetOf<String>()
        seenKeys.addAll(exclusions)

        for (songItem in expandYouTubeSeeds(seedVideoIds)) {
          val artistStr = songItem.artists.joinToString(", ") { it.name }
          val key = trackKeyOf(songItem.title, artistStr)
          val normKey = normalizedVersionTrackKey(songItem.title, artistStr)
          if (key !in seenKeys && normKey !in seenKeys) {
            seenKeys.add(key)
            seenKeys.add(normKey)
            expandedSongs.add(songItem)
          }
        }

        val finalSongs =
          if (expandedSongs.size >= 5) {
            selectDiverseSongs(expandedSongs, count)
          } else {
            val offlineFallback =
              collectOfflineFallbackSongs(
                eligibleSeeds = eligibleSeeds,
                exclusions = exclusions,
                likedKeys = likedKeys,
                timeOfDay = timeOfDay,
                recentMixKeys = recentMixKeys,
                hideExplicit = false,
                hideVideoSongs = false,
                count = count,
              )
            selectDiverseSongs((expandedSongs + offlineFallback).distinctBy { it.id }, count)
          }

        if (finalSongs.isEmpty()) {
          return@withContext Result.failure(
            IllegalStateException("Could not generate playlist from seeds"),
          )
        }

        val playlistId = TASTE_DAILY_PLAYLIST_ID
        val playlistName = "My Taste Mix"

        persistPlaylist(playlistId, playlistName, finalSongs)

        Result.success(playlistId)
      } catch (e: Exception) {
        Timber.e(e, "LocalTasteEngine generation failed")
        Result.failure(e)
      }
    }

  protected suspend fun expandYouTubeSeeds(
    seedVideoIds: List<String>,
    timeoutMs: Long = 3_500L,
  ): List<SongItem> {
    if (seedVideoIds.isEmpty()) return emptyList()
    return withTimeoutOrNull(timeoutMs) {
      coroutineScope {
        seedVideoIds
          .map { videoId ->
            async {
              val found = mutableListOf<SongItem>()
              val nextResult =
                runCatching { YouTube.next(WatchEndpoint(videoId = videoId)).getOrNull() }
                  .getOrNull()
              nextResult?.items?.filterIsInstance<SongItem>()?.let { found.addAll(it) }
              nextResult?.relatedEndpoint?.let { endpoint ->
                runCatching { YouTube.related(endpoint).getOrNull()?.songs }
                  .getOrNull()
                  ?.let { found.addAll(it) }
              }
              found
            }
          }
          .awaitAll()
          .flatten()
      }
    }
      .orEmpty()
  }

  protected suspend fun loadRecentTasteMixKeys(): Set<String> {
    val db = database ?: return emptySet()
    val tastePlaylist =
      runCatching {
        db.playlistsByNameAsc()
          .firstOrNull()
          ?.filter { it.playlist.id == TASTE_DAILY_PLAYLIST_ID || it.playlist.id.startsWith("local_taste_") }
          ?.maxByOrNull { it.playlist.id }
      }
        .getOrNull() ?: return emptySet()
    val songs =
      runCatching { db.playlistSongs(tastePlaylist.playlist.id).firstOrNull().orEmpty() }
        .getOrDefault(emptyList())
    return songs
      .map { ps ->
        val artists = ps.song.artists.joinToString(", ") { it.name }
        normalizedVersionTrackKey(ps.song.title, artists)
      }
      .toSet()
  }

  protected suspend fun collectOfflineFallbackSongs(
    eligibleSeeds: List<SongPlayStatsEntity>,
    exclusions: Set<String>,
    likedKeys: Set<String>,
    timeOfDay: String,
    recentMixKeys: Set<String>,
    hideExplicit: Boolean,
    hideVideoSongs: Boolean,
    count: Int,
  ): List<SongItem> {
    val db = database
    val offlineCandidates =
      if (db != null) {
        val downloaded = runCatching { db.downloadedSongsByPlayTimeAsc().firstOrNull().orEmpty() }.getOrDefault(emptyList())
        val local = runCatching { db.localSongs().firstOrNull().orEmpty() }.getOrDefault(emptyList())
        val localSongs = (downloaded + local).distinctBy { it.id }
        val keys =
          localSongs.map { song ->
            trackKeyOf(song.title, song.artists.joinToString(", ") { it.name })
          }
        val statsMap =
          if (keys.isNotEmpty()) {
            runCatching { songPlayStatsDao.findByKeys(keys).associateBy { it.trackKey } }
              .getOrDefault(emptyMap())
          } else {
            emptyMap()
          }
        localSongs
          .asSequence()
          .map { it to it.toMusicFlowSongItem() }
          .filter { (song, item) ->
            val artistStr = song.artists.joinToString(", ") { it.name }
            val key = trackKeyOf(song.title, artistStr)
            val normKey = normalizedVersionTrackKey(song.title, artistStr)
            key !in exclusions &&
              normKey !in exclusions &&
              item.passesContentFilters(hideExplicit, hideVideoSongs)
          }
          .sortedByDescending { (song, _) ->
            val artistStr = song.artists.joinToString(", ") { it.name }
            val key = trackKeyOf(song.title, artistStr)
            val normKey = normalizedVersionTrackKey(song.title, artistStr)
            val base =
              statsMap[key]?.let { scoreStats(it, likedKeys, timeOfDay) }
                ?: if (song.song.liked) LIKED_BONUS else 3.0f
            val recentPenalty = if (normKey in recentMixKeys) RECENT_MIX_PENALTY else 0f
            base - recentPenalty + Random.nextFloat() * 1.5f
          }
          .map { it.second }
          .toList()
      } else {
        emptyList()
      }

    val seedFallback =
      eligibleSeeds
        .filter { it.videoId != null }
        .mapNotNull { stats ->
          val dbSong = db?.let { runCatching { it.song(stats.videoId!!).firstOrNull() }.getOrNull() }
          val item =
            dbSong?.toMusicFlowSongItem()
              ?: SongItem(
                id = stats.videoId!!,
                title = stats.title,
                artists = listOf(com.music.innertube.models.Artist(name = stats.artist, id = null)),
                album = null,
                duration = null,
                thumbnail = stats.artworkUrl.orEmpty(),
              )
          if (item.passesContentFilters(hideExplicit, hideVideoSongs)) item else null
        }

    return selectDiverseSongs((offlineCandidates + seedFallback).distinctBy { it.id }, count)
  }

  protected suspend fun persistPlaylist(
    playlistId: String,
    playlistName: String,
    songs: List<SongItem>,
  ) {
    database?.withTransaction {
      clearPlaylist(playlistId)
      insert(
        PlaylistEntity(
          id = playlistId,
          name = playlistName,
          browseId = null,
          bookmarkedAt = java.time.LocalDateTime.now(),
          isLocal = true,
          isEditable = true,
        ),
      )

      songs.forEachIndexed { index, songItem ->
        insert(songItem.toMediaMetadata())
        insert(
          PlaylistSongMap(
            playlistId = playlistId,
            songId = songItem.id,
            position = index,
          ),
        )
      }
    }
  }
}
