package echo.music.iad1tya.utils

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import echo.music.iad1tya.extensions.toEnum
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

@Suppress("UNCHECKED_CAST")
@PublishedApi
internal fun <T> extractPreference(
  prefs: Preferences?,
  key: Preferences.Key<T>,
  defaultValue: T,
): T {
  if (prefs == null) return defaultValue
  val value =
    try {
      prefs[key]
    } catch (_: Exception) {
      null
    }
  return if (
    value != null &&
      defaultValue != null &&
      (defaultValue !is Set<*>) &&
      value::class != defaultValue::class
  ) {
    defaultValue
  } else {
    (value ?: defaultValue) as T
  }
}

@PublishedApi
internal inline fun <reified T : Enum<T>> extractEnumPreference(
  prefs: Preferences?,
  key: Preferences.Key<String>,
  defaultValue: T,
): T {
  if (prefs == null) return defaultValue
  val value =
    try {
      prefs[key]
    } catch (_: Exception) {
      null
    }
  return (if (value != null && value !is String) null else value as String?).toEnum(
    defaultValue = defaultValue,
  )
}

@Composable
fun <T> rememberPreference(
  key: Preferences.Key<T>,
  defaultValue: T,
): MutableState<T> {
  val context = LocalContext.current
  val coroutineScope = rememberCoroutineScope()
  val initial = remember(key) { extractPreference(PreferencesCache.latest, key, defaultValue) }

  val state =
    remember(key) {
        PreferencesCache.flow(context)
          .filterNotNull()
          .map { prefs -> extractPreference(prefs, key, defaultValue) }
          .distinctUntilChanged()
      }
      .collectAsState(initial = initial)

  return remember(key) {
    object : MutableState<T> {
      override var value: T
        get() = state.value
        set(value) {
          coroutineScope.launch { context.dataStore.edit { it[key] = value } }
        }

      override fun component1() = value

      override fun component2(): (T) -> Unit = { value = it }
    }
  }
}

@Composable
inline fun <reified T : Enum<T>> rememberEnumPreference(
  key: Preferences.Key<String>,
  defaultValue: T,
): MutableState<T> {
  val context = LocalContext.current
  val coroutineScope = rememberCoroutineScope()
  val initial =
    remember(key) { extractEnumPreference(PreferencesCache.latest, key, defaultValue) }

  val state =
    remember(key) {
        PreferencesCache.flow(context)
          .filterNotNull()
          .map { prefs -> extractEnumPreference(prefs, key, defaultValue) }
          .distinctUntilChanged()
      }
      .collectAsState(initial = initial)

  return remember(key) {
    object : MutableState<T> {
      override var value: T
        get() = state.value
        set(value) {
          coroutineScope.launch { context.dataStore.edit { it[key] = value.name } }
        }

      override fun component1() = value

      override fun component2(): (T) -> Unit = { value = it }
    }
  }
}
