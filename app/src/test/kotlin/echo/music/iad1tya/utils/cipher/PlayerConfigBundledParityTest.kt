package echo.music.iad1tya.utils.cipher

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerConfigBundledParityTest {
  private fun findBundledConfigFile(): File {
    val candidates =
      listOf(
        File("src/main/assets/player_configs.json"),
        File("app/src/main/assets/player_configs.json"),
      )
    return candidates.firstOrNull { it.exists() }
      ?: error("Could not locate bundled player_configs.json from ${File(".").absolutePath}")
  }

  @Test
  fun bundledConfigParsesAndResolvesLivePlayerHash() {
    val rawJson = findBundledConfigFile().readText()

    val appParsed = PlayerConfigParser.parse(rawJson)
    assertTrue(
      "App PlayerConfigParser failed: $appParsed",
      appParsed is PlayerConfigParser.ParseResult.Success,
    )
    val appConfigs = (appParsed as PlayerConfigParser.ParseResult.Success).configs
    assertTrue(
      "Expected empty skippedEntries, got ${appParsed.skippedEntries}",
      appParsed.skippedEntries.isEmpty(),
    )

    val appLive = appConfigs["b6fad11a"]
    assertNotNull("Expected b6fad11a alias in bundled player_configs.json", appLive)
    assertEquals(20795, appLive?.signatureTimestamp)
    assertEquals("_expr_sig", appLive?.sigFuncName)
    assertEquals("Ae(17,8744,INPUT)", appLive?.sigJsExpression)
    assertEquals("_expr_n", appLive?.nFuncName)
    assertEquals(PlayerConfigParser.buildNJsExpression("op"), appLive?.nJsExpression)
    assertNotNull("Expected canonical 856e133e entry too", appConfigs["856e133e"])
  }
}
