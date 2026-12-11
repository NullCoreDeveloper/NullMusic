package echo.music.iad1tya.utils.cipher

import com.music.innertube.YouTube
import echo.music.iad1tya.utils.applyYouTubeNetworkConfig
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import timber.log.Timber

/**
 * Fetches and caches YouTube's player.js for cipher operations.
 *
 * The player.js contains the signature deobfuscation and n-transform functions that are required to
 * access stream URLs on web clients.
 */
object PlayerJsFetcher {
  private const val TAG = "Metrolist_CipherFetcher"
  private const val IFRAME_API_URL = "https://www.youtube.com/iframe_api"
  private const val PLAYER_JS_URL_TEMPLATE =
    "https://www.youtube.com/s/player/%s/player_ias.vflset/en_GB/base.js"
  private const val CACHE_TTL_MS = 6 * 60 * 60 * 1000L // 6 hours
  private const val CHUNK_SIZE_BYTES = 128 * 1024
  private const val CHUNK_MAX_ATTEMPTS = 3
  private const val DEFAULT_USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"

  internal val httpClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
      .connectTimeout(8, TimeUnit.SECONDS)
      .readTimeout(8, TimeUnit.SECONDS)
      .applyYouTubeNetworkConfig()
      .build()
  }

  private val chunkExecutor by lazy {
    Executors.newFixedThreadPool(4) { runnable ->
      Thread(runnable, "player-js-chunk").apply { isDaemon = true }
    }
  }

  // Regex to extract player hash from iframe_api response
  private val PLAYER_HASH_REGEX = Regex("""\\?/s\\?/player\\?/([a-zA-Z0-9_-]+)\\?/""")
  private val PLAYER_URL_HASH_REGEX = Regex("""/s/player/([a-zA-Z0-9_-]+)/""")

  // Serializes cache mutations: getPlayerJs has unsynchronized concurrent callers, and an
  // unlocked writeToCache purge racing another writer's writeAtomic tmp window would delete
  // the tmp mid-write and silently degrade to a truncating non-atomic write.
  private val cacheWriteLock = Any()

  private fun getCacheDir(): File = File(CipherDeobfuscator.appContext.filesDir, "cipher_cache")

  private fun getCacheFile(hash: String): File = File(getCacheDir(), "player_$hash.js")

  private fun getHashFile(): File = File(getCacheDir(), "current_hash.txt")

  /**
   * Get player.js content and hash.
   *
   * Uses cached version if available and not expired, otherwise fetches fresh. Returns
   * Pair(playerJs, hash) or null if failed.
   */
  suspend fun getPlayerJs(forceRefresh: Boolean = false): Pair<String, String>? =
    withContext(Dispatchers.IO) {
      Timber.tag(TAG).d("=== GET PLAYER.JS ===")
      Timber.tag(TAG).d("forceRefresh: $forceRefresh")

      try {
        val cacheDir = getCacheDir()
        if (!cacheDir.exists()) {
          Timber.tag(TAG).d("Creating cache directory: ${cacheDir.absolutePath}")
          cacheDir.mkdirs()
        }

        // Check cache first (unless forced refresh)
        if (!forceRefresh) {
          val cached = readFromCache()
          if (cached != null) {
            Timber.tag(TAG).d("=== CACHE HIT ===")
            Timber.tag(TAG)
              .d("Using cached player JS (hash=${cached.second}, length=${cached.first.length})")
            return@withContext cached
          }
          Timber.tag(TAG).d("Cache miss, will fetch fresh")
        }

        // Fetch player hash from iframe_api
        Timber.tag(TAG).d("Fetching player hash from iframe_api...")
        val hash = fetchPlayerHash()
        if (hash == null) {
          Timber.tag(TAG).e("Failed to extract player hash from iframe_api")
          return@withContext null
        }
        Timber.tag(TAG).d("Extracted player hash: $hash")

        // Download player JS
        Timber.tag(TAG).d("Downloading player JS for hash: $hash...")
        val playerJs = downloadPlayerJs(hash)
        if (playerJs == null) {
          Timber.tag(TAG).e("Failed to download player JS for hash=$hash")
          return@withContext null
        }

        Timber.tag(TAG).d("=== PLAYER.JS DOWNLOADED ===")
        Timber.tag(TAG).d("hash: $hash")
        Timber.tag(TAG).d("length: ${playerJs.length} chars")
        Timber.tag(TAG).d("preview: ${playerJs.take(100)}...")

        // Cache the result
        writeToCache(hash, playerJs)

        Pair(playerJs, hash)
      } catch (e: Exception) {
        Timber.tag(TAG).e(e, "getPlayerJs exception: ${e.message}")
        null
      }
    }

  /**
   * Invalidate the player.js cache. Call this when cipher operations fail to force a fresh fetch.
   */
  fun invalidateCache() {
    Timber.tag(TAG).d("Invalidating cache...")
    synchronized(cacheWriteLock) {
      try {
        val cacheDir = getCacheDir()
        if (cacheDir.exists()) {
          // Only the player.js cache (player_*.js + current_hash.txt) belongs to this fetcher.
          // The dir is shared with PlayerConfigStore (configs_remote.json/.meta) — do NOT wipe
          // those, or every decipher retry destroys the config ETag and forces a full
          // non-conditional re-download of the config file.
          val files =
            cacheDir.listFiles()?.filter {
              it.name.startsWith("player_") || it.name == "current_hash.txt"
            }
          Timber.tag(TAG).d("Deleting ${files?.size ?: 0} player-JS cache files")
          files?.forEach {
            Timber.tag(TAG).v("Deleting: ${it.name}")
            it.delete()
          }
        }
        Timber.tag(TAG).d("Cache invalidated successfully")
      } catch (e: Exception) {
        Timber.tag(TAG).e(e, "Failed to invalidate cache: ${e.message}")
      }
    }
  }

  private fun readFromCache(): Pair<String, String>? {
    Timber.tag(TAG).d("Checking cache...")
    try {
      val hashFile = getHashFile()
      if (!hashFile.exists()) {
        Timber.tag(TAG).d("Hash file does not exist")
        return null
      }

      val hashData = hashFile.readText().split("\n")
      if (hashData.size < 2) {
        Timber.tag(TAG).d("Hash file malformed (expected 2 lines, got ${hashData.size})")
        return null
      }

      val hash = hashData[0]
      val timestamp = hashData[1].toLongOrNull()
      if (timestamp == null) {
        Timber.tag(TAG).d("Could not parse timestamp from hash file")
        return null
      }

      val ageMs = System.currentTimeMillis() - timestamp
      val ageHours = ageMs / (1000 * 60 * 60)
      Timber.tag(TAG).d("Cache age: ${ageHours}h (TTL: ${CACHE_TTL_MS / (1000 * 60 * 60)}h)")

      // Check TTL (in-range: a future timestamp from a backward clock step counts as
      // expired, not fresh — see PlayerConfigStore.withinWindow).
      if (!PlayerConfigStore.withinWindow(System.currentTimeMillis(), timestamp, CACHE_TTL_MS)) {
        Timber.tag(TAG).d("Cache expired (hash=$hash, age=${ageHours}h)")
        return null
      }

      val cacheFile = getCacheFile(hash)
      if (!cacheFile.exists()) {
        Timber.tag(TAG).d("Cache file does not exist for hash: $hash")
        return null
      }

      val playerJs = cacheFile.readText()
      if (playerJs.isEmpty()) {
        Timber.tag(TAG).d("Cache file is empty")
        return null
      }

      Timber.tag(TAG).d("Cache valid: hash=$hash, length=${playerJs.length}, age=${ageHours}h")
      return Pair(playerJs, hash)
    } catch (e: Exception) {
      Timber.tag(TAG).e(e, "Error reading cache: ${e.message}")
      return null
    }
  }

  private fun writeToCache(hash: String, playerJs: String) {
    Timber.tag(TAG).d("Writing to cache: hash=$hash, length=${playerJs.length}")
    synchronized(cacheWriteLock) {
      try {
        val cacheDir = getCacheDir()

        // Clean old cache files
        val oldFiles = cacheDir.listFiles()?.filter { it.name.startsWith("player_") }
        Timber.tag(TAG).d("Cleaning ${oldFiles?.size ?: 0} old cache files")
        oldFiles?.forEach { it.delete() }

        // Atomic (temp + rename): a plain writeText truncates first, so process death
        // during a same-hash force-refresh rewrite would leave a truncated player.js
        // that readFromCache happily serves until the TTL expires.
        PlayerConfigStore.writeAtomic(getCacheFile(hash), playerJs)
        PlayerConfigStore.writeAtomic(getHashFile(), "$hash\n${System.currentTimeMillis()}")

        Timber.tag(TAG).d("Cache written successfully")
      } catch (e: Exception) {
        Timber.tag(TAG).e(e, "Error writing cache: ${e.message}")
      }
    }
  }

  private fun fetchPlayerHash(): String? {
    Timber.tag(TAG).d("Fetching iframe_api from: $IFRAME_API_URL")

    val request =
      Request.Builder()
        .url(IFRAME_API_URL)
        .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
        .build()

    // .use{} so the response is closed on the error path too (an unread body would
    // otherwise strand its connection).
    val body =
      httpClient.newCall(request).execute().use { response ->
        Timber.tag(TAG).d("iframe_api response: HTTP ${response.code}")
        if (!response.isSuccessful) {
          Timber.tag(TAG).e("iframe_api HTTP ${response.code}")
          return null
        }
        response.body?.string()
      }
    if (body == null) {
      Timber.tag(TAG).e("iframe_api response body is null")
      return null
    }

    Timber.tag(TAG).d("iframe_api body length: ${body.length}")
    Timber.tag(TAG).v("iframe_api body preview: ${body.take(200)}...")

    val match = PLAYER_HASH_REGEX.find(body)
    if (match == null) {
      Timber.tag(TAG).e("Could not find player hash in iframe_api response")
      Timber.tag(TAG).d("Regex pattern: ${PLAYER_HASH_REGEX.pattern}")
      return null
    }

    val hash = match.groupValues[1]
    Timber.tag(TAG).d("Found player hash: $hash")
    return hash
  }

  private val inflightUrlLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()

  internal fun extractPlayerHashFromUrl(url: String): String? =
    PLAYER_URL_HASH_REGEX.find(url)?.groupValues?.getOrNull(1)

  /**
   * Resolves a player JS [url] using the local cache when the URL matches the currently cached
   * player hash, falling back to a chunked Range download (to avoid ISP throttling on large
   * YouTube player bundles) and persisting the result for [CipherDeobfuscator].
   */
  internal fun fetchPlayerJsForUrl(url: String, userAgent: String = DEFAULT_USER_AGENT): String? {
    val hash = extractPlayerHashFromUrl(url)
    if (hash != null) {
      readCachedForHash(hash)?.let { return it }
    }
    val lock = inflightUrlLocks.computeIfAbsent(hash ?: url) { Any() }
    synchronized(lock) {
      if (hash != null) {
        readCachedForHash(hash)?.let { return it }
      }
      val text = downloadTextWithRangeFallback(httpClient, url, userAgent) ?: return null
      if (hash != null) {
        runCatching {
          val dir = getCacheDir()
          if (!dir.exists()) dir.mkdirs()
          writeToCache(hash, text)
        }
      }
      return text
    }
  }

  private fun readCachedForHash(hash: String): String? =
    runCatching {
      val cached = readFromCache() ?: return@runCatching null
      if (cached.second == hash) cached.first else null
    }.getOrNull()

  private fun downloadPlayerJs(hash: String): String? {
    val url = PLAYER_JS_URL_TEMPLATE.format(hash)
    val lock = inflightUrlLocks.computeIfAbsent(hash) { Any() }
    synchronized(lock) {
      readCachedForHash(hash)?.let { return it }
      Timber.tag(TAG).d("Downloading player.js from: $url")
      return downloadTextWithRangeFallback(httpClient, url, DEFAULT_USER_AGENT)
    }
  }

  internal fun downloadTextWithRangeFallback(
    client: OkHttpClient,
    url: String,
    userAgent: String = DEFAULT_USER_AGENT,
    chunkSizeBytes: Int = CHUNK_SIZE_BYTES,
  ): String? {
    val chunked = downloadTextChunked(client, url, userAgent, chunkSizeBytes)
    if (chunked.text != null) return chunked.text
    if (chunked.rangeSupported) {
      // Server accepted Range (HTTP 206) but a chunk still failed after retries; falling back to
      // an unbounded single GET on the same throttled host will only stall again.
      Timber.tag(TAG).w("Aborting fallback full GET for $url because Range is supported")
      return null
    }

    Timber.tag(TAG).w("Range unavailable for $url; trying full GET")
    val request = Request.Builder().url(url).header("User-Agent", userAgent).build()
    val body =
      runCatching {
        client.newCall(request).execute().use { response ->
          Timber.tag(TAG).d("player.js response: HTTP ${response.code}")
          if (!response.isSuccessful) {
            Timber.tag(TAG).e("player.js download HTTP ${response.code}")
            return@use null
          }
          response.body?.string()
        }
      }
        .getOrNull()
    if (body == null) {
      Timber.tag(TAG).e("player.js response body is null")
      return null
    }
    Timber.tag(TAG).d("player.js downloaded: ${body.length} chars")
    return body
  }

  private data class ChunkedResult(val text: String?, val rangeSupported: Boolean)

  private fun downloadTextChunked(
    client: OkHttpClient,
    url: String,
    userAgent: String,
    chunkSizeBytes: Int,
  ): ChunkedResult {
    val firstRequest =
      Request.Builder()
        .url(url)
        .header("User-Agent", userAgent)
        .header("Range", "bytes=0-${chunkSizeBytes - 1}")
        .header("Accept-Encoding", "identity")
        .build()

    var firstBytes: ByteArray? = null
    var totalLength = 0
    for (attempt in 1..CHUNK_MAX_ATTEMPTS) {
      try {
        client.newCall(firstRequest).execute().use { response ->
          if (response.code == 200) {
            // Server ignored Range and returned the full payload directly.
            val full = response.body?.string()?.takeIf { it.isNotEmpty() }
            return ChunkedResult(full, rangeSupported = false)
          }
          if (response.code != 206) {
            Timber.tag(TAG).w("player.js Range probe HTTP ${response.code} for $url")
            return ChunkedResult(null, rangeSupported = false)
          }
          val contentRange = response.header("Content-Range")
          val parsedTotal =
            parseTotalLengthFromContentRange(contentRange)
              ?: return ChunkedResult(null, rangeSupported = false)
          val bytes = response.body?.bytes() ?: return ChunkedResult(null, rangeSupported = true)
          if (bytes.isEmpty()) return ChunkedResult(null, rangeSupported = true)
          if (bytes.size >= parsedTotal) {
            return ChunkedResult(String(bytes, Charsets.UTF_8), rangeSupported = true)
          }
          firstBytes = bytes
          totalLength = parsedTotal
        }
        break
      } catch (e: Exception) {
        Timber.tag(TAG).w("player.js Range probe attempt $attempt failed: ${e.message}")
        if (attempt == CHUNK_MAX_ATTEMPTS) {
          return ChunkedResult(null, rangeSupported = true)
        }
        Thread.sleep(150L)
      }
    }

    val initialChunk = firstBytes ?: return ChunkedResult(null, rangeSupported = true)
    val ranges = buildList {
      var start = initialChunk.size
      while (start < totalLength) {
        val end = minOf(start + chunkSizeBytes - 1, totalLength - 1)
        add(start to end)
        start = end + 1
      }
    }

    val chunkResults = Array<ByteArray?>(ranges.size) { null }
    val tasks =
      ranges.mapIndexed { idx, (start, end) ->
        Callable {
          var lastError: Exception? = null
          for (attempt in 1..CHUNK_MAX_ATTEMPTS) {
            try {
              val chunkReq =
                Request.Builder()
                  .url(url)
                  .header("User-Agent", userAgent)
                  .header("Range", "bytes=$start-$end")
                  .header("Accept-Encoding", "identity")
                  .build()
              client.newCall(chunkReq).execute().use { resp ->
                if (!resp.isSuccessful) {
                  error("HTTP ${resp.code} for bytes=$start-$end")
                }
                val data = resp.body?.bytes() ?: error("Empty body for bytes=$start-$end")
                val expected = end - start + 1
                if (data.size != expected) {
                  error("Short chunk for bytes=$start-$end: got ${data.size}, expected $expected")
                }
                chunkResults[idx] = data
                return@Callable
              }
            } catch (e: Exception) {
              lastError = e
              if (attempt < CHUNK_MAX_ATTEMPTS) {
                Thread.sleep(150L * attempt)
              }
            }
          }
          throw (lastError ?: IllegalStateException("Chunk $start-$end failed"))
        }
      }

    try {
      val futures = tasks.map { chunkExecutor.submit(it) }
      futures.forEach { it.get() }
    } catch (e: Exception) {
      Timber.tag(TAG).w("player.js chunked fetch failed after retries: ${e.message}")
      return ChunkedResult(null, rangeSupported = true)
    }

    val out = ByteArrayOutputStream(totalLength)
    out.write(initialChunk)
    for (part in chunkResults) {
      val bytes = part ?: return ChunkedResult(null, rangeSupported = true)
      out.write(bytes)
    }
    if (out.size() != totalLength) {
      Timber.tag(TAG).w("player.js assembled size mismatch: ${out.size()} != $totalLength")
      return ChunkedResult(null, rangeSupported = true)
    }
    val text = String(out.toByteArray(), Charsets.UTF_8)
    Timber.tag(TAG).d("player.js chunked download complete: ${text.length} chars ($totalLength bytes)")
    return ChunkedResult(text, rangeSupported = true)
  }

  internal fun parseTotalLengthFromContentRange(header: String?): Int? {
    if (header.isNullOrBlank()) return null
    val slashIdx = header.lastIndexOf('/')
    if (slashIdx < 0 || slashIdx + 1 >= header.length) return null
    val totalStr = header.substring(slashIdx + 1).trim()
    if (totalStr == "*") return null
    return totalStr.toIntOrNull()?.takeIf { it > 0 }
  }

  /** Debug method: Get cache information */
  fun getCacheInfo(): Map<String, Any?> {
    return try {
      val hashFile = getHashFile()
      if (!hashFile.exists()) {
        return mapOf("exists" to false)
      }

      val hashData = hashFile.readText().split("\n")
      val hash = hashData.getOrNull(0)
      val timestamp = hashData.getOrNull(1)?.toLongOrNull()
      val cacheFile = hash?.let { getCacheFile(it) }

      mapOf(
        "exists" to true,
        "hash" to hash,
        "timestamp" to timestamp,
        "ageMs" to (timestamp?.let { System.currentTimeMillis() - it }),
        "fileExists" to (cacheFile?.exists() == true),
        "fileSize" to (cacheFile?.length()),
      )
    } catch (e: Exception) {
      mapOf("error" to e.message)
    }
  }
}
