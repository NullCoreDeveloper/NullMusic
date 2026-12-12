package echo.music.iad1tya.lyrics

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MusixmatchLyricsProviderTest {
  @Test
  fun rejectsZeroAndUpgradeOnlyTokens() {
    assertFalse(MusixmatchLyricsProvider.isValidToken(""))
    assertFalse(
      MusixmatchLyricsProvider.isValidToken("00000000000000000000000000000000000000000000000000000000"),
    )
    assertFalse(
      MusixmatchLyricsProvider.isValidToken("UpgradeOnlyUpgradeOnlyUpgradeOnlyUpgradeOnly"),
    )
    assertTrue(MusixmatchLyricsProvider.isValidToken("250610c849f8a123456789abcdef12345678"))
  }

  @Test
  fun normalizesCookiePrefixAndSemicolonSuffix() {
    val normalized =
      MusixmatchLyricsProvider.normalizeUserToken(
        "  musixmatchUserToken=abc123token4567890; Path=/; HttpOnly ",
      )
    assertEquals("abc123token4567890", normalized)
  }

  @Test
  fun rejectsMismatchedTrackAndHoneypotLyrics() {
    val fakeJson =
      buildMacroJson(
        trackName = "NOKIA",
        artistName = "Drake",
        trackLength = 240,
        subtitleBody = "[00:12.00]Wob gopini den\n[00:16.00]Tefe woxica fero",
      )
    assertNull(
      MusixmatchLyricsProvider.extractValidatedLyrics(
        responseJson = fakeJson,
        targetTitle = "Repeat",
        targetArtist = "DJ ZUP RAIii",
        durationSec = 110,
      ),
    )

    val sameNameHoneypot =
      buildMacroJson(
        trackName = "Repeat",
        artistName = "DJ ZUP RAIii",
        trackLength = 110,
        subtitleBody = "[00:12.00]Wob gopini den\n[00:16.00]Tefe woxica fero",
      )
    assertNull(
      MusixmatchLyricsProvider.extractValidatedLyrics(
        responseJson = sameNameHoneypot,
        targetTitle = "Repeat",
        targetArtist = "DJ ZUP RAIii",
        durationSec = 110,
      ),
    )
  }

  @Test
  fun acceptsMatchingTrackWithRealLyrics() {
    val validJson =
      buildMacroJson(
        trackName = "Repeat",
        artistName = "DJ ZUP RAIii",
        trackLength = 92,
        subtitleBody = "[00:05.00]На репит\n[00:08.00]Я поставлю песню на repeat",
      )
    val extracted =
      MusixmatchLyricsProvider.extractValidatedLyrics(
        responseJson = validJson,
        targetTitle = "Repeat",
        targetArtist = "DJ ZUP RAIii",
        durationSec = 92,
      )
    assertEquals("[00:05.00]На репит\n[00:08.00]Я поставлю песню на repeat", extracted)
  }

  private fun buildMacroJson(
    trackName: String,
    artistName: String,
    trackLength: Int,
    subtitleBody: String,
  ): JSONObject {
    val track =
      JSONObject()
        .put("track_name", trackName)
        .put("artist_name", artistName)
        .put("track_length", trackLength)
    val matcherTrack =
      JSONObject().put("message", JSONObject().put("body", JSONObject().put("track", track)))
    val subtitleList =
      JSONArray().put(JSONObject().put("subtitle", JSONObject().put("subtitle_body", subtitleBody)))
    val trackSubtitles =
      JSONObject()
        .put("message", JSONObject().put("body", JSONObject().put("subtitle_list", subtitleList)))
    val macroCalls =
      JSONObject()
        .put("matcher.track.get", matcherTrack)
        .put("track.subtitles.get", trackSubtitles)
    return JSONObject()
      .put("message", JSONObject().put("body", JSONObject().put("macro_calls", macroCalls)))
  }
}
