package com.music.lrclib

import com.music.lrclib.models.Track
import org.junit.Assert.assertEquals
import org.junit.Test

class LrcLibSelectionTest {
  @Test
  fun fallsBackToPlainLyricsWhenDurationDiffersForSlowedTrack() {
    val tracks =
      listOf(
        Track(
          id = 42164519,
          trackName = "Repeat",
          artistName = "_DJ ZUP RAIii_",
          duration = 92.0,
          plainLyrics = "На репит\nЯ поставлю песню на repeat",
          syncedLyrics = "[00:05.00]На репит\n[00:08.00]Я поставлю песню на repeat",
        ),
      )

    val selected =
      LrcLib.selectBestLyrics(
        tracks = tracks,
        duration = 115,
        cleanedTitle = "repeat",
        cleanedArtist = "DJ ZUP RAIii",
      )

    assertEquals("На репит\nЯ поставлю песню на repeat", selected)
  }

  @Test
  fun keepsSyncedLyricsWhenDurationWithinTolerance() {
    val tracks =
      listOf(
        Track(
          id = 42164519,
          trackName = "Repeat",
          artistName = "_DJ ZUP RAIii_",
          duration = 92.0,
          plainLyrics = "На репит",
          syncedLyrics = "[00:05.00]На репит",
        ),
      )

    val selected =
      LrcLib.selectBestLyrics(
        tracks = tracks,
        duration = 94,
        cleanedTitle = "repeat",
        cleanedArtist = "DJ ZUP RAIii",
      )

    assertEquals("[00:05.00]На репит", selected)
  }
}
