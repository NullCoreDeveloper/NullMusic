package echo.music.iad1tya.utils

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStore
import echo.music.iad1tya.extensions.toEnum
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.properties.ReadOnlyProperty
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "settings")

/**
 * Shared in-memory snapshot and single-collector StateFlow over [Context.dataStore].
 * Avoids spawning dozens of independent DataStore collectors during startup and turns repeated
 * synchronous [DataStore.get] calls into O(1) memory reads once warmed.
 */
object PreferencesCache {
  @Volatile
  var latest: Preferences? = null
    private set

  private val stateFlow = MutableStateFlow<Preferences?>(null)
  private val started = AtomicBoolean(false)
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

  fun update(preferences: Preferences) {
    latest = preferences
    stateFlow.value = preferences
  }

  fun flow(context: Context): StateFlow<Preferences?> {
    if (started.compareAndSet(false, true)) {
      val appContext = context.applicationContext
      scope.launch {
        appContext.dataStore.data
          .catch { /* keep previous snapshot if disk read fails */ }
          .collect { prefs -> update(prefs) }
      }
    }
    return stateFlow.asStateFlow()
  }
}

operator fun <T> DataStore<Preferences>.get(key: Preferences.Key<T>): T? {
  PreferencesCache.latest?.let { cached ->
    return try {
      cached[key]
    } catch (_: Exception) {
      null
    }
  }
  return runBlocking(Dispatchers.IO) {
    try {
      data.first().also { PreferencesCache.update(it) }[key]
    } catch (_: Exception) {
      null
    }
  }
}

fun <T> DataStore<Preferences>.get(
  key: Preferences.Key<T>,
  defaultValue: T,
): T {
  PreferencesCache.latest?.let { cached ->
    return (try {
      cached[key]
    } catch (_: Exception) {
      null
    }) ?: defaultValue
  }
  return runBlocking(Dispatchers.IO) {
    (try {
      data.first().also { PreferencesCache.update(it) }[key]
    } catch (_: Exception) {
      null
    }) ?: defaultValue
  }
}

fun <T> preference(
  context: Context,
  key: Preferences.Key<T>,
  defaultValue: T,
) =
  ReadOnlyProperty<Any?, T> { _, _ ->
    (try {
      context.dataStore[key]
    } catch (e: Exception) {
      null
    }) ?: defaultValue
  }

inline fun <reified T : Enum<T>> enumPreference(
  context: Context,
  key: Preferences.Key<String>,
  defaultValue: T,
) =
  ReadOnlyProperty<Any?, T> { _, _ ->
    (try {
        context.dataStore[key]
      } catch (e: Exception) {
        null
      })
      .toEnum(defaultValue)
  }
