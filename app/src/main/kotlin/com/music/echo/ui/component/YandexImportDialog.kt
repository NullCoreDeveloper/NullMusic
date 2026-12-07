package echo.music.iad1tya.ui.component

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import echo.music.iad1tya.R
import echo.music.iad1tya.viewmodels.BackupRestoreViewModel
import kotlinx.coroutines.launch

@Composable
fun YandexImportDialog(
  onDismiss: () -> Unit,
  backupRestoreViewModel: BackupRestoreViewModel = hiltViewModel(),
) {
  val context = LocalContext.current
  val coroutineScope = rememberCoroutineScope()
  var isImporting by rememberSaveable { mutableStateOf(false) }
  var yandexUrl by rememberSaveable { mutableStateOf("") }
  var yandexProgress by rememberSaveable { mutableStateOf("") }

  AlertDialog(
    onDismissRequest = { if (!isImporting) onDismiss() },
    title = { Text("Импорт из Яндекс Музыки") },
    text = {
      Column {
        if (isImporting) {
          Text("Импортируем... $yandexProgress")
        } else {
          Text("Вставьте ссылку на публичный плейлист Яндекс Музыки.")
          Spacer(modifier = Modifier.padding(8.dp))
          OutlinedTextField(
            value = yandexUrl,
            onValueChange = { yandexUrl = it },
            label = { Text("Ссылка на плейлист") },
            singleLine = true,
          )
        }
      }
    },
    confirmButton = {
      if (!isImporting) {
        TextButton(
          onClick = {
            if (yandexUrl.isNotBlank()) {
              isImporting = true
              yandexProgress = ""
              coroutineScope.launch {
                backupRestoreViewModel.importFromYandexUrl(context, yandexUrl.trim()) { current, total ->
                  yandexProgress = "$current / $total"
                }
                isImporting = false
                yandexUrl = ""
                onDismiss()
              }
            }
          },
        ) {
          Text("Импорт")
        }
      }
    },
    dismissButton = {
      if (!isImporting) {
        TextButton(onClick = onDismiss) {
          Text(stringResource(android.R.string.cancel))
        }
      }
    },
  )
}
