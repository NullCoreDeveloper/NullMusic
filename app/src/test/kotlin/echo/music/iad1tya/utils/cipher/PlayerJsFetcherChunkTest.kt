package echo.music.iad1tya.utils.cipher

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlayerJsFetcherChunkTest {
  @Test
  fun downloadTextWithRangeFallbackAssemblesAllChunksWhenSingleGetIsBlocked() {
    val payload =
      (0 until 1500).joinToString(separator = "\n") { "var line_$it = '0123456789abcdef';" }
    val bytes = payload.toByteArray(Charsets.UTF_8)
    val rangeCalls = AtomicInteger(0)

    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/s/player/b6fad11a/player_ias.vflset/en_GB/base.js") { ex ->
      val rangeHeader = ex.requestHeaders.getFirst("Range")
      if (rangeHeader == null) {
        // Simulate ISP throttling/reset on full non-Range GET.
        ex.sendResponseHeaders(504, -1)
        ex.close()
        return@createContext
      }
      rangeCalls.incrementAndGet()
      val match = Regex("""bytes=(\d+)-(\d+)""").find(rangeHeader)!!
      val start = match.groupValues[1].toInt()
      val end = minOf(match.groupValues[2].toInt(), bytes.size - 1)
      val slice = bytes.copyOfRange(start, end + 1)
      ex.responseHeaders.add("Content-Range", "bytes $start-$end/${bytes.size}")
      ex.sendResponseHeaders(206, slice.size.toLong())
      ex.responseBody.use { it.write(slice) }
    }
    server.start()

    try {
      val url =
        "http://127.0.0.1:${server.address.port}/s/player/b6fad11a/player_ias.vflset/en_GB/base.js"
      val downloaded =
        PlayerJsFetcher.downloadTextWithRangeFallback(
          client = OkHttpClient(),
          url = url,
          chunkSizeBytes = 1024,
        )
      assertEquals(payload, downloaded)
      assert(rangeCalls.get() > 5) { "Expected multiple range requests, got ${rangeCalls.get()}" }
    } finally {
      server.stop(0)
    }
  }

  @Test
  fun downloadTextWithRangeFallbackRetriesSingleTransientChunkFailure() {
    val payload = (0 until 400).joinToString(separator = "\n") { "var row_$it = 'abcdefghij';" }
    val bytes = payload.toByteArray(Charsets.UTF_8)
    val failedOnceForThirdChunk = AtomicInteger(0)

    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/s/player/7b29c0e6/player_ias.vflset/en_GB/base.js") { ex ->
      val rangeHeader = ex.requestHeaders.getFirst("Range")
      if (rangeHeader == null) {
        ex.sendResponseHeaders(504, -1)
        ex.close()
        return@createContext
      }
      val match = Regex("""bytes=(\d+)-(\d+)""").find(rangeHeader)!!
      val start = match.groupValues[1].toInt()
      val end = minOf(match.groupValues[2].toInt(), bytes.size - 1)
      if (start == 2048 && failedOnceForThirdChunk.incrementAndGet() == 1) {
        ex.sendResponseHeaders(503, -1)
        ex.close()
        return@createContext
      }
      val slice = bytes.copyOfRange(start, end + 1)
      ex.responseHeaders.add("Content-Range", "bytes $start-$end/${bytes.size}")
      ex.sendResponseHeaders(206, slice.size.toLong())
      ex.responseBody.use { it.write(slice) }
    }
    server.start()

    try {
      val downloaded =
        PlayerJsFetcher.downloadTextWithRangeFallback(
          client = OkHttpClient(),
          url = "http://127.0.0.1:${server.address.port}/s/player/7b29c0e6/player_ias.vflset/en_GB/base.js",
          chunkSizeBytes = 1024,
        )
      assertEquals(payload, downloaded)
      assertEquals(2, failedOnceForThirdChunk.get())
    } finally {
      server.stop(0)
    }
  }

  @Test
  fun downloadTextWithRangeFallbackFallsBackTo200WhenServerIgnoresRange() {
    val payload = "var _yt_player = {}; (function(g){})(this._yt_player);"
    val bytes = payload.toByteArray(Charsets.UTF_8)
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/base.js") { ex ->
      ex.sendResponseHeaders(200, bytes.size.toLong())
      ex.responseBody.use { it.write(bytes) }
    }
    server.start()

    try {
      val downloaded =
        PlayerJsFetcher.downloadTextWithRangeFallback(
          client = OkHttpClient(),
          url = "http://127.0.0.1:${server.address.port}/base.js",
          chunkSizeBytes = 16,
        )
      assertEquals(payload, downloaded)
    } finally {
      server.stop(0)
    }
  }

  @Test
  fun helpersExtractHashAndParseContentRangeSafely() {
    assertEquals(
      "b6fad11a",
      PlayerJsFetcher.extractPlayerHashFromUrl(
        "https://www.youtube.com/s/player/b6fad11a/player_ias.vflset/en_GB/base.js",
      ),
    )
    assertNull(PlayerJsFetcher.extractPlayerHashFromUrl("https://www.youtube.com/iframe_api"))
    assertEquals(3155367, PlayerJsFetcher.parseTotalLengthFromContentRange("bytes 0-196607/3155367"))
    assertNull(PlayerJsFetcher.parseTotalLengthFromContentRange("bytes 0-100/*"))
    assertNull(PlayerJsFetcher.parseTotalLengthFromContentRange(null))
  }
}
