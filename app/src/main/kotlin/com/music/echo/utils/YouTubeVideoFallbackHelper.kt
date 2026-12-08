package echo.music.iad1tya.utils

import android.net.ConnectivityManager
import com.music.innertube.YouTube
import com.music.innertube.models.SongItem
import echo.music.iad1tya.constants.AudioQuality
import echo.music.iad1tya.db.MusicDatabase
import echo.music.iad1tya.db.entities.Song
import echo.music.iad1tya.db.entities.SongArtistMap
import echo.music.iad1tya.models.MediaMetadata
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Resolves YouTube video replacements for unavailable or censored YouTube Music tracks,
 * manages manual audio source switching, and ensures playlist saves store playable video IDs.
 */
object YouTubeVideoFallbackHelper {
  private const val TAG = "YTVideoFallback"
  private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

  private data class RemotePlaylistSwap(
    val browseId: String,
    val oldSongId: String,
    val oldSetVideoId: String?,
  )

  data class VideoCandidate(
    val videoId: String,
    val title: String,
    val channel: String,
    val durationSeconds: Int?,
    val thumbnailUrl: String?,
    val score: Int,
  )

  private val UNWANTED_TAGS =
    listOf(
      "cover",
      "karaoke",
      "nightcore",
      "slowed",
      "sped up",
      "8d",
      "reaction",
      "tutorial",
      "remix",
      "реакция",
      "кавер",
      "караоке",
      "разбор",
    )

  suspend fun findFallbackCandidates(
    songId: String,
    title: String,
    artist: String,
    expectedDurationSec: Int? = null,
    limit: Int = 10,
  ): List<VideoCandidate> {
    if (title.isBlank()) return emptyList()

    val cleanedTitle = stripNoise(title)
    val cleanedArtist = artist.replace(" - Topic", "").trim()
    val primaryQuery =
      listOf(cleanedArtist, cleanedTitle).filter { it.isNotBlank() }.joinToString(" ")

    val searchItems = mutableListOf<SongItem>()
    YouTube.search(primaryQuery, YouTube.SearchFilter.FILTER_VIDEO)
      .getOrNull()
      ?.items
      ?.filterIsInstance<SongItem>()
      ?.let(searchItems::addAll)

    if (searchItems.isEmpty() && cleanedTitle != primaryQuery) {
      YouTube.search(cleanedTitle, YouTube.SearchFilter.FILTER_VIDEO)
        .getOrNull()
        ?.items
        ?.filterIsInstance<SongItem>()
        ?.let(searchItems::addAll)
    }

    return searchItems
      .asSequence()
      .filter { it.id.isNotBlank() && it.id != songId }
      .distinctBy { it.id }
      .map { item ->
        val score =
          scoreCandidate(
            item = item,
            targetTitle = cleanedTitle,
            rawTargetTitle = title,
            targetArtist = cleanedArtist,
            expectedDurationSec = expectedDurationSec,
          )
        VideoCandidate(
          videoId = item.id,
          title = item.title,
          channel = item.artists.joinToString(", ") { it.name }.ifBlank { "YouTube" },
          durationSeconds = item.duration,
          thumbnailUrl = item.thumbnail,
          score = score,
        )
      }
      .sortedByDescending { it.score }
      .take(limit)
      .toList()
  }

  suspend fun resolvePlaybackData(
    mediaId: String,
    database: MusicDatabase,
    connectivityManager: ConnectivityManager,
    audioQuality: AudioQuality,
    fallbackEnabled: Boolean,
    titleHint: String? = null,
    artistHint: String? = null,
    durationSecHint: Int? = null,
    mediaMetadataHint: MediaMetadata? = null,
  ): Result<YTPlayerUtils.PlaybackData> {
    if (mediaId.startsWith("addon_")) {
      return Result.failure(IllegalArgumentException("Addon track does not use YouTube playback"))
    }

    val dbSong = database.song(mediaId).firstOrNull()
    val overrideId = dbSong?.song?.overrideVideoId?.takeIf { it.isNotBlank() }

    if (overrideId != null) {
      val overrideResult =
        YTPlayerUtils.playerResponseForPlayback(
          videoId = overrideId,
          audioQuality = audioQuality,
          connectivityManager = connectivityManager,
        )
      if (overrideResult.isSuccess) {
        return overrideResult
      }
      Timber.tag(TAG).w("Override video $overrideId failed for $mediaId, trying original")
    }

    val originalResult =
      YTPlayerUtils.playerResponseForPlayback(
        videoId = mediaId,
        audioQuality = audioQuality,
        connectivityManager = connectivityManager,
      )
    if (originalResult.isSuccess || !fallbackEnabled) {
      return originalResult
    }

    val fallbackTitle =
      dbSong?.song?.title?.takeIf { it.isNotBlank() }
        ?: titleHint?.takeIf { it.isNotBlank() }
        ?: mediaMetadataHint?.title?.takeIf { it.isNotBlank() }
        ?: YTPlayerUtils.playerResponseForMetadata(mediaId, null)
          .getOrNull()
          ?.videoDetails
          ?.title
          .orEmpty()

    if (fallbackTitle.isBlank()) {
      return originalResult
    }

    val fallbackArtist =
      dbSong
        ?.artists
        ?.joinToString(", ") { it.name }
        ?.takeIf { it.isNotBlank() }
        ?: artistHint?.takeIf { it.isNotBlank() }
        ?: mediaMetadataHint?.artists?.joinToString(", ") { it.name }.orEmpty()

    val expectedDuration =
      dbSong?.song?.duration?.takeIf { it > 0 }
        ?: durationSecHint?.takeIf { it > 0 }
        ?: mediaMetadataHint?.duration?.takeIf { it > 0 }

    val candidates =
      findFallbackCandidates(
        songId = mediaId,
        title = fallbackTitle,
        artist = fallbackArtist,
        expectedDurationSec = expectedDuration,
        limit = 5,
      )

    for (candidate in candidates.take(3)) {
      val candidateResult =
        YTPlayerUtils.playerResponseForPlayback(
          videoId = candidate.videoId,
          audioQuality = audioQuality,
          connectivityManager = connectivityManager,
        )
      if (candidateResult.isSuccess) {
        Timber.tag(TAG)
          .i("Fallback matched video ${candidate.videoId} (${candidate.title}) for $mediaId")
        persistManualSource(
          database = database,
          songId = mediaId,
          videoId = candidate.videoId,
          durationSeconds = candidate.durationSeconds,
          mediaMetadataHint = mediaMetadataHint,
        )
        return candidateResult
      }
    }

    return originalResult
  }

  suspend fun persistManualSource(
    database: MusicDatabase,
    songId: String,
    videoId: String?,
    durationSeconds: Int?,
    mediaMetadataHint: MediaMetadata? = null,
  ) {
    val cleanVideoId = videoId?.takeIf { it.isNotBlank() && it != songId }
    val existing = database.song(songId).firstOrNull()
    val previousEffectiveId = existing?.song?.overrideVideoId?.takeIf { it.isNotBlank() } ?: songId
    val nextEffectiveId = cleanVideoId ?: songId

    database.withTransaction {
      if (existing != null) {
        val nextDuration =
          if ((durationSeconds ?: -1) > 0) durationSeconds!! else existing.song.duration
        update(
          existing.song.copy(
            overrideVideoId = cleanVideoId,
            duration = nextDuration,
          ),
        )
      } else if (mediaMetadataHint != null && cleanVideoId != null) {
        insert(mediaMetadataHint) { entity ->
          entity.copy(
            overrideVideoId = cleanVideoId,
            duration = durationSeconds?.takeIf { it > 0 } ?: entity.duration,
          )
        }
      }
    }

    if (previousEffectiveId != nextEffectiveId) {
      propagateSourceChangeToPlaylistsAndLikes(
        database = database,
        baseSongId = songId,
        previousEffectiveId = previousEffectiveId,
        nextEffectiveId = nextEffectiveId,
        isSwitchingToVideo = cleanVideoId != null,
      )
    }
  }

  private suspend fun ensureVideoSongEntity(
    database: MusicDatabase,
    sourceSong: Song,
    targetVideoId: String,
  ) {
    database.withTransaction {
      val existingVideo = database.song(targetVideoId).firstOrNull()
      if (existingVideo == null) {
        insert(
          sourceSong.song.copy(
            id = targetVideoId,
            isVideo = true,
            isDownloaded = false,
            overrideVideoId = null,
            libraryAddToken = null,
            libraryRemoveToken = null,
          ),
        )
        sourceSong.artists.forEachIndexed { index, artist ->
          insert(
            SongArtistMap(
              songId = targetVideoId,
              artistId = artist.id,
              position = index,
            ),
          )
        }
      } else if (!existingVideo.song.isVideo) {
        update(existingVideo.song.copy(isVideo = true))
      }
    }
  }

  private suspend fun propagateSourceChangeToPlaylistsAndLikes(
    database: MusicDatabase,
    baseSongId: String,
    previousEffectiveId: String,
    nextEffectiveId: String,
    isSwitchingToVideo: Boolean,
  ) {
    val baseSong = database.song(baseSongId).firstOrNull()
    val prevSong =
      if (previousEffectiveId != baseSongId) database.song(previousEffectiveId).firstOrNull()
      else null
    val metadataSource = baseSong ?: prevSong

    if (isSwitchingToVideo && metadataSource != null) {
      ensureVideoSongEntity(database, metadataSource, nextEffectiveId)
    }

    val lookupIds = listOf(baseSongId, previousEffectiveId).distinct()
    val candidateMaps =
      lookupIds.flatMap { id -> database.playlistSongMaps(id) }.distinctBy { it.id }

    val remoteSwaps = mutableListOf<RemotePlaylistSwap>()
    for (map in candidateMaps) {
      if (map.songId == nextEffectiveId) continue
      val playlist = database.playlist(map.playlistId).firstOrNull()?.playlist ?: continue
      if (!playlist.isEditable) continue

      val alreadyHasTarget = database.playlistDuplicates(playlist.id, listOf(nextEffectiveId)).isNotEmpty()
      val oldSetVideoId = map.setVideoId ?: database.getSetVideoId(map.songId)?.setVideoId

      database.withTransaction {
        if (alreadyHasTarget) {
          move(map.playlistId, map.position, Int.MAX_VALUE)
          delete(map.copy(position = Int.MAX_VALUE))
        } else {
          update(map.copy(songId = nextEffectiveId, setVideoId = null))
        }
      }

      playlist.browseId?.takeIf { it.isNotBlank() }?.let { browseId ->
        remoteSwaps.add(
          RemotePlaylistSwap(
            browseId = browseId,
            oldSongId = map.songId,
            oldSetVideoId = oldSetVideoId,
          ),
        )
      }
    }

    val isLiked = baseSong?.song?.liked == true || prevSong?.song?.liked == true

    if (remoteSwaps.isEmpty() && !isLiked) return

    syncScope.launch {
      if (YouTube.cookie.isNullOrBlank()) return@launch

      for (swap in remoteSwaps) {
        val addRes = YouTube.addToPlaylist(swap.browseId, nextEffectiveId)
        if (addRes.isSuccess && !swap.oldSetVideoId.isNullOrBlank()) {
          YouTube.removeFromPlaylist(swap.browseId, swap.oldSongId, swap.oldSetVideoId)
            .onFailure { Timber.tag(TAG).w(it, "Failed to remove old track ${swap.oldSongId}") }
        } else {
          addRes.onFailure { Timber.tag(TAG).w(it, "Failed to add replacement $nextEffectiveId") }
        }
      }

      if (isLiked) {
        val likeNew = YouTube.likeVideo(nextEffectiveId, true)
        if (likeNew.isSuccess && previousEffectiveId != nextEffectiveId) {
          YouTube.likeVideo(previousEffectiveId, false)
            .onFailure { Timber.tag(TAG).w(it, "Failed to unlike old track $previousEffectiveId") }
        }
      }
    }
  }

  /**
   * Resolves song IDs for playlist saving: if a track uses a YouTube video override/fallback,
   * returns the playable YouTube video ID and ensures a corresponding `isVideo = true` song entry
   * exists in the local database with the original cover art & metadata preserved.
   */
  suspend fun resolveEffectivePlaylistSongIds(
    database: MusicDatabase,
    songIds: List<String>,
  ): List<String> {
    if (songIds.isEmpty()) return songIds
    val resolved = ArrayList<String>(songIds.size)
    for (id in songIds) {
      val dbSong = database.song(id).firstOrNull()
      val overrideId = dbSong?.song?.overrideVideoId?.takeIf { it.isNotBlank() }
      if (overrideId == null) {
        resolved.add(id)
        continue
      }

      ensureVideoSongEntity(database, dbSong, overrideId)
      resolved.add(overrideId)
    }
    return resolved
  }

  private fun scoreCandidate(
    item: SongItem,
    targetTitle: String,
    rawTargetTitle: String,
    targetArtist: String,
    expectedDurationSec: Int?,
  ): Int {
    var score = 0
    val itemTitleNorm = normalize(item.title)
    val targetTitleNorm = normalize(targetTitle)
    val itemArtistsText = item.artists.joinToString(" ") { normalize(it.name) }
    val targetArtistNorm = normalize(targetArtist)

    if (targetTitleNorm.isNotBlank()) {
      if (itemTitleNorm == targetTitleNorm) {
        score += 50
      } else if (itemTitleNorm.contains(targetTitleNorm)) {
        score += 40
      } else {
        val titleTokens = targetTitleNorm.split(" ").filter { it.length >= 2 }
        if (titleTokens.isNotEmpty()) {
          val matches = titleTokens.count { itemTitleNorm.contains(it) }
          score += (matches * 35) / titleTokens.size
        }
      }
    }

    if (targetArtistNorm.isNotBlank()) {
      val artistTokens = targetArtistNorm.split(" ").filter { it.length >= 2 }
      if (itemArtistsText.contains(targetArtistNorm) || itemTitleNorm.contains(targetArtistNorm)) {
        score += 30
      } else if (artistTokens.isNotEmpty()) {
        val matched =
          artistTokens.count { token ->
            itemArtistsText.contains(token) || itemTitleNorm.contains(token)
          }
        score += (matched * 25) / artistTokens.size
      }
    }

    val itemDur = item.duration
    if (expectedDurationSec != null && expectedDurationSec > 0 && itemDur != null && itemDur > 0) {
      val diff = abs(itemDur - expectedDurationSec)
      score +=
        when {
          diff <= 5 -> 40
          diff <= 15 -> 25
          diff <= 30 -> 10
          diff <= 60 -> -5
          else -> -25
        }
    }

    val rawLower = rawTargetTitle.lowercase()
    val itemLower = item.title.lowercase()
    for (tag in UNWANTED_TAGS) {
      if (itemLower.contains(tag) && !rawLower.contains(tag)) {
        score -= 35
      }
    }
    if ((itemLower.contains("live") || itemLower.contains("концерт")) &&
      !rawLower.contains("live") &&
      !rawLower.contains("концерт")
    ) {
      score -= 20
    }

    if (
      itemLower.contains("official audio") ||
        itemLower.contains("official video") ||
        itemLower.contains("официальное") ||
        itemArtistsText.contains("topic") ||
        itemArtistsText.contains("vevo")
    ) {
      score += 10
    }

    return score
  }

  private fun stripNoise(text: String): String =
    text
      .replace(Regex("""\s*[\(\[].*?[\)\]]"""), " ")
      .replace(Regex("""\s+"""), " ")
      .trim()

  private fun normalize(text: String): String =
    text
      .lowercase()
      .replace(Regex("""[^\p{L}\p{N}\s]"""), " ")
      .replace(Regex("""\s+"""), " ")
      .trim()
}
