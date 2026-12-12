package echo.music.iad1tya.lyrics

import android.content.Context

interface LyricsProvider {
  val name: String
  val handlesMetadataCleaning: Boolean
    get() = false

  fun isEnabled(context: Context): Boolean

  suspend fun getLyrics(
    id: String,
    title: String,
    artist: String,
    duration: Int,
    album: String? = null,
  ): Result<String>

  suspend fun getLyrics(
    context: Context,
    id: String,
    title: String,
    artist: String,
    duration: Int,
    album: String? = null,
  ): Result<String> = getLyrics(id, title, artist, duration, album)

  suspend fun getAllLyrics(
    id: String,
    title: String,
    artist: String,
    duration: Int,
    album: String? = null,
    callback: (String) -> Unit,
  ) {
    getLyrics(id, title, artist, duration, album).onSuccess(callback)
  }
}
