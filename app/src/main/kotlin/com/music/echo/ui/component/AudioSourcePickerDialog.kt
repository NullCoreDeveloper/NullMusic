package echo.music.iad1tya.ui.component

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import echo.music.iad1tya.LocalDatabase
import echo.music.iad1tya.LocalPlayerConnection
import echo.music.iad1tya.R
import echo.music.iad1tya.models.MediaMetadata
import echo.music.iad1tya.utils.YouTubeVideoFallbackHelper
import echo.music.iad1tya.utils.makeTimeString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun AudioSourcePickerDialog(
  songId: String,
  title: String,
  artist: String,
  currentDurationSec: Int?,
  currentOverrideVideoId: String?,
  mediaMetadataHint: MediaMetadata? = null,
  onDismiss: () -> Unit,
) {
  val context = LocalContext.current
  val database = LocalDatabase.current
  val playerConnection = LocalPlayerConnection.current
  val scope = rememberCoroutineScope()

  val initialQuery = remember(title, artist) {
    listOf(artist.replace(" - Topic", "").trim(), title.trim())
      .filter { it.isNotBlank() }
      .joinToString(" ")
  }
  var searchQuery by rememberSaveable(songId) { mutableStateOf(initialQuery) }
  var activeQuery by rememberSaveable(songId) { mutableStateOf("") }
  var candidates by remember { mutableStateOf<List<YouTubeVideoFallbackHelper.VideoCandidate>>(emptyList()) }
  var isLoading by remember { mutableStateOf(true) }

  LaunchedEffect(songId, activeQuery) {
    isLoading = true
    val queryTitle = activeQuery.ifBlank { title }
    val queryArtist = if (activeQuery.isBlank()) artist else ""
    candidates =
      withContext(Dispatchers.IO) {
        YouTubeVideoFallbackHelper.findFallbackCandidates(
          songId = songId,
          title = queryTitle,
          artist = queryArtist,
          expectedDurationSec = currentDurationSec,
          limit = 12,
        )
      }
    isLoading = false
  }

  ListDialog(
    onDismiss = onDismiss,
    title = {
      Column(modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp)) {
        Text(
          text = "Источник аудио",
          style = MaterialTheme.typography.titleLarge,
          fontWeight = FontWeight.SemiBold,
        )
        Spacer(modifier = Modifier.height(8.dp))
        OutlinedTextField(
          value = searchQuery,
          onValueChange = { searchQuery = it },
          singleLine = true,
          shape = RoundedCornerShape(16.dp),
          placeholder = { Text(stringResource(R.string.search)) },
          keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
          keyboardActions = KeyboardActions(onSearch = { activeQuery = searchQuery.trim() }),
          trailingIcon = {
            IconButton(onClick = { activeQuery = searchQuery.trim() }) {
              Icon(painter = painterResource(R.drawable.search), contentDescription = null)
            }
          },
          modifier = Modifier.fillMaxWidth(),
        )
      }
    },
  ) {
    item {
      val isOriginal = currentOverrideVideoId.isNullOrBlank()
      ListItem(
        headlineContent = {
          Text(
            text = "Оригинал (YouTube Music)",
            fontWeight = if (isOriginal) FontWeight.Bold else FontWeight.Normal,
          )
        },
        supportingContent = { Text("ID: $songId") },
        leadingContent = {
          Icon(
            painter = painterResource(if (isOriginal) R.drawable.check else R.drawable.music_note),
            contentDescription = null,
            tint =
              if (isOriginal) MaterialTheme.colorScheme.primary
              else MaterialTheme.colorScheme.onSurfaceVariant,
          )
        },
        modifier =
          Modifier.clickable {
            scope.launch(Dispatchers.IO) {
              YouTubeVideoFallbackHelper.persistManualSource(
                database = database,
                songId = songId,
                videoId = null,
                durationSeconds = currentDurationSec,
                mediaMetadataHint = mediaMetadataHint,
              )
              playerConnection?.service?.reloadSongAudioSource(songId)
              withContext(Dispatchers.Main) {
                Toast.makeText(context, "Источник: оригинал YT Music", Toast.LENGTH_SHORT).show()
                onDismiss()
              }
            }
          },
      )
    }

    if (isLoading) {
      item {
        Box(
          contentAlignment = Alignment.Center,
          modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
        ) {
          CircularProgressIndicator(modifier = Modifier.size(28.dp))
        }
      }
    } else if (candidates.isEmpty()) {
      item {
        Text(
          text = "Видео-варианты на YouTube не найдены",
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.fillMaxWidth().padding(24.dp),
        )
      }
    } else {
      items(candidates, key = { it.videoId }) { candidate ->
        val isSelected = currentOverrideVideoId == candidate.videoId
        val durationText =
          candidate.durationSeconds?.takeIf { it > 0 }?.let { makeTimeString(it * 1000L) } ?: "--:--"
        ListItem(
          headlineContent = {
            Text(
              text = candidate.title,
              maxLines = 2,
              overflow = TextOverflow.Ellipsis,
              fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
            )
          },
          supportingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
              Text(
                text = candidate.channel,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
              )
              Spacer(modifier = Modifier.width(8.dp))
              Text(text = durationText)
            }
          },
          leadingContent = {
            Icon(
              painter =
                painterResource(
                  if (isSelected) R.drawable.check else R.drawable.play,
                ),
              contentDescription = null,
              tint =
                if (isSelected) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant,
            )
          },
          modifier =
            Modifier.clickable {
              scope.launch(Dispatchers.IO) {
                YouTubeVideoFallbackHelper.persistManualSource(
                  database = database,
                  songId = songId,
                  videoId = candidate.videoId,
                  durationSeconds = candidate.durationSeconds,
                  mediaMetadataHint = mediaMetadataHint,
                )
                playerConnection?.service?.reloadSongAudioSource(songId)
                withContext(Dispatchers.Main) {
                  Toast.makeText(
                      context,
                      "Источник: YouTube видео ($durationText)",
                      Toast.LENGTH_SHORT,
                    )
                    .show()
                  onDismiss()
                }
              }
            },
        )
      }
    }
  }
}
