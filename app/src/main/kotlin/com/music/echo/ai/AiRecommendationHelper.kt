package echo.music.iad1tya.ai

import android.content.Context
import com.music.innertube.YouTube
import com.music.innertube.models.SongItem
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import echo.music.iad1tya.api.OpenRouterService
import echo.music.iad1tya.constants.AiProviderKey
import echo.music.iad1tya.constants.HideExplicitKey
import echo.music.iad1tya.constants.HideVideoSongsKey
import echo.music.iad1tya.db.MusicDatabase
import echo.music.iad1tya.db.entities.PlaylistEntity
import echo.music.iad1tya.db.entities.PlaylistSongMap
import echo.music.iad1tya.db.entities.Song
import echo.music.iad1tya.generate.currentTimeOfDay
import echo.music.iad1tya.generate.normalizedVersionTrackKey
import echo.music.iad1tya.generate.passesContentFilters
import echo.music.iad1tya.models.toMediaMetadata
import echo.music.iad1tya.utils.dataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface AiRecommendationEntryPoint {
  fun database(): MusicDatabase
}

object AiRecommendationHelper {

  private const val PLAYLIST_NAME = "From your taste by Echo Music"

  suspend fun generateRecommendations(
    context: Context,
    database: MusicDatabase? = null,
    onLog: (suspend (String) -> Unit)? = null,
  ): Result<Int> =
    withContext(Dispatchers.IO) {
      val db =
        database
          ?: EntryPointAccessors.fromApplication(
              context.applicationContext,
              AiRecommendationEntryPoint::class.java,
            )
            .database()

      onLog?.invoke("Analyzing your listening history...")
      val prefs = context.dataStore.data.firstOrNull()
      val hideExplicit = prefs?.get(HideExplicitKey) ?: false
      val hideVideoSongs = prefs?.get(HideVideoSongsKey) ?: false

      // 1. Gather User Taste + negative signals (skipped/excluded)
      val topSongs: List<Song> = db.topSongs(20).firstOrNull() ?: emptyList()
      val likedSongs: List<Song> =
        db.likedSongsByPlayTimeAsc().firstOrNull()?.take(20) ?: emptyList()

      if (topSongs.isEmpty() && likedSongs.isEmpty()) {
        val msg = "Not enough listening history found."
        onLog?.invoke(msg)
        return@withContext Result.failure(IllegalStateException(msg))
      }

      val favoriteSongs = (topSongs + likedSongs).distinctBy { it.song.id }.take(25)
      val existingNormKeys =
        favoriteSongs
          .map { song ->
            normalizedVersionTrackKey(
              song.song.title,
              song.artists.joinToString { it.name },
            )
          }
          .toMutableSet()

      val tasteList =
        favoriteSongs.map { songObj ->
          "${songObj.song.title} by ${songObj.artists.joinToString { artist -> artist.name }}"
        }

      val excludedEntries = runCatching { db.recommendationExclusionDao.getAll() }.getOrDefault(emptyList())
      val skippedEntries =
        runCatching { db.songPlayStatsDao.recentlyPlayed(limit = 50) }
          .getOrDefault(emptyList())
          .filter { it.skipCount >= 2 && it.totalPlayTimeMs <= 45_000L }

      val avoidList =
        (excludedEntries.map { "${it.trackName} by ${it.artistName}" } +
            skippedEntries.map { "${it.title} by ${it.artist}" })
          .distinct()
          .take(10)

      excludedEntries.forEach {
        existingNormKeys.add(normalizedVersionTrackKey(it.trackName, it.artistName))
      }

      val avoidSection =
        if (avoidList.isNotEmpty()) {
          "\nAvoid recommending songs like these (skipped or excluded by user):\n${avoidList.joinToString("\n")}\n"
        } else {
          ""
        }

      val prompt =
        """
            Based on the following list of songs the user likes (time of day: ${currentTimeOfDay()}):
            ${tasteList.joinToString("\n")}
            $avoidSection
            Please recommend 20 similar but different songs NOT already in the list above.
            CRITICAL RULES:
            1. You MUST output ONLY a valid JSON array of objects.
            2. Do NOT include any markdown formatting (like ```json).
            3. Do NOT include any conversational text or explanations. Just the raw JSON array.

            Example format:
            [
              {"title": "Song Name", "artist": "Artist Name"}
            ]
        """
          .trimIndent()

      // 2. Query AI Provider
      onLog?.invoke("Connecting to AI Provider...")
      val aiProvider = prefs?.get(AiProviderKey) ?: "OpenRouter"
      var lastProviderError: String? = null
      val jsonOutput =
        if (aiProvider == "Puter") {
          "[]"
        } else {
          val messages =
            JSONArray().apply {
              put(
                JSONObject().apply {
                  put("role", "user")
                  put("content", prompt)
                },
              )
            }
          AiChatHelper.requestChatCompletion(
            context = context,
            messages = messages,
            fallbackContent = "[]",
            onLog = { msg ->
              lastProviderError = msg
              onLog?.invoke(msg)
            },
          )
            ?: return@withContext Result.failure(
              IllegalStateException(lastProviderError ?: "AI request failed"),
            )
        }

      val stripped =
        OpenRouterService.stripThinkingBlocks(jsonOutput)
          .replace("```json", "")
          .replace("```", "")
          .trim()
      val arrayStart = stripped.indexOf('[')
      val arrayEnd = stripped.lastIndexOf(']')
      val cleanJsonStr =
        if (arrayStart != -1 && arrayEnd > arrayStart) {
          stripped.substring(arrayStart, arrayEnd + 1)
        } else {
          stripped
        }

      val jsonArray =
        try {
          onLog?.invoke("Parsing AI response...")
          JSONArray(cleanJsonStr)
        } catch (e: Exception) {
          val msg = "Failed to parse AI output: ${e.message}"
          onLog?.invoke(msg)
          return@withContext Result.failure(IllegalStateException(msg, e))
        }

      // 3. Resolve with InnerTube and Save
      val resolvedSongs = mutableListOf<SongItem>()
      val totalSongs = jsonArray.length()
      onLog?.invoke("Found $totalSongs songs. Searching InnerTube...")

      for (i in 0 until totalSongs) {
        val item = jsonArray.optJSONObject(i) ?: continue
        val title = item.optString("title")
        val artist = item.optString("artist")
        if (title.isNotEmpty()) {
          val candKey = normalizedVersionTrackKey(title, artist)
          if (!existingNormKeys.add(candKey)) continue

          onLog?.invoke("Searching [${i + 1}/$totalSongs]: $title - $artist")
          val searchQuery = "$title $artist"
          val result = YouTube.search(searchQuery, YouTube.SearchFilter.FILTER_SONG).getOrNull()
          val topResult =
            result?.items
              ?.filterIsInstance<SongItem>()
              ?.firstOrNull { it.passesContentFilters(hideExplicit, hideVideoSongs) }
          if (topResult != null) {
            resolvedSongs.add(topResult)
          }
        }
      }

      if (resolvedSongs.isEmpty()) {
        val msg = "Failed to find any of the suggested songs."
        onLog?.invoke(msg)
        return@withContext Result.failure(IllegalStateException(msg))
      }

      // 4. Update Playlist
      onLog?.invoke("Updating playlist...")
      db.withTransaction {
        var playlist =
          db
            .searchPlaylists(PLAYLIST_NAME)
            .firstOrNull()
            ?.find { it.playlist.name == PLAYLIST_NAME }
            ?.playlist
        if (playlist == null) {
          playlist =
            PlaylistEntity(
              name = PLAYLIST_NAME,
              bookmarkedAt = java.time.LocalDateTime.now(),
              isLocal = true,
              isEditable = true,
            )
          insert(playlist)
        } else {
          clearPlaylist(playlist.id)
        }

        resolvedSongs.forEachIndexed { index, songItem ->
          insert(songItem.toMediaMetadata())
          insert(
            PlaylistSongMap(playlistId = playlist.id, songId = songItem.id, position = index),
          )
        }
      }

      AiLogger.log(
        context,
        "Playlist Generation",
        "Generated daily AI recommendations playlist with ${resolvedSongs.size} songs.",
      )
      onLog?.invoke("Done!")
      Result.success(resolvedSongs.size)
    }
}
