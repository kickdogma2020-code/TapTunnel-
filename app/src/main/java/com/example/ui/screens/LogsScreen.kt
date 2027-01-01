package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.model.DiagnosticLogEntry
import com.example.model.LogLevel
import com.example.model.LogSource
import com.example.ui.components.Formatters
import com.example.ui.theme.AmberPulse
import com.example.ui.theme.CoralAlert
import com.example.ui.theme.ElectricCyan
import com.example.ui.theme.EmeraldSignal

private enum class LogFilter { ALL, ERRORS, SING_BOX }

@Composable
fun LogsScreen(
  logs: List<DiagnosticLogEntry>,
  onClearLogs: () -> Unit,
  onShowMessage: (String) -> Unit,
  modifier: Modifier = Modifier,
  onBack: (() -> Unit)? = null,
) {
  var selectedFilter by remember { mutableStateOf(LogFilter.ALL) }
  @Suppress("DEPRECATION")
  val clipboardManager = LocalClipboardManager.current

  val visibleLogs = remember(logs, selectedFilter) {
    val base = when (selectedFilter) {
      LogFilter.ALL -> logs
      LogFilter.ERRORS -> logs.filter { it.level != LogLevel.INFO }
      LogFilter.SING_BOX -> logs.filter { it.source == LogSource.SING_BOX }
    }
    base.asReversed()
  }

  Box(
    modifier = modifier
      .fillMaxSize()
      .background(MaterialTheme.colorScheme.background),
    contentAlignment = Alignment.TopCenter,
  ) {
    Column(
      modifier = Modifier
        .fillMaxSize()
        .widthIn(max = 760.dp)
        .statusBarsPadding()
        .navigationBarsPadding()
        .padding(horizontal = 20.dp),
    ) {
      Spacer(modifier = Modifier.height(12.dp))
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        if (onBack != null) {
          IconButton(
            onClick = onBack,
            modifier = Modifier.testTag("logs_back_button"),
          ) {
            Icon(
              imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
              contentDescription = "Назад",
              tint = MaterialTheme.colorScheme.onBackground,
            )
          }
          Spacer(modifier = Modifier.width(4.dp))
        }
        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = stringResource(R.string.logs_title),
            style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
          Text(
            text = stringResource(R.string.logs_subtitle),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
        Row {
          IconButton(
            onClick = {
              val text = logs.joinToString("\n") {
                val src = if (it.source == LogSource.SING_BOX) " [SING_BOX]" else ""
                val att = it.attemptId?.let { id -> " [#$id]" }.orEmpty()
                val cat = it.category?.let { c -> " [$c]" }.orEmpty()
                "[${Formatters.formatLogTime(it.timestampMillis)}] [${it.level.name}]$src$att$cat ${it.message}"
              }
              clipboardManager.setText(AnnotatedString(text))
              onShowMessage("Журнал скопирован (${logs.size})")
            },
            enabled = logs.isNotEmpty(),
            modifier = Modifier.testTag("copy_logs_button"),
          ) {
            Icon(
              imageVector = Icons.Rounded.ContentCopy,
              contentDescription = stringResource(R.string.logs_copy),
            )
          }
          IconButton(
            onClick = onClearLogs,
            enabled = logs.isNotEmpty(),
            modifier = Modifier.testTag("clear_logs_button"),
          ) {
            Icon(
              imageVector = Icons.Rounded.DeleteOutline,
              contentDescription = stringResource(R.string.logs_clear),
            )
          }
        }
      }

      Spacer(modifier = Modifier.height(10.dp))
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        FilterChip(
          selected = selectedFilter == LogFilter.ALL,
          onClick = { selectedFilter = LogFilter.ALL },
          label = {
            Text(
              text = stringResource(R.string.logs_filter_all),
              maxLines = 1,
              softWrap = false,
            )
          },
          modifier = Modifier.testTag("logs_filter_all"),
        )
        FilterChip(
          selected = selectedFilter == LogFilter.ERRORS,
          onClick = { selectedFilter = LogFilter.ERRORS },
          label = {
            Text(
              text = stringResource(R.string.logs_filter_issues),
              maxLines = 1,
              softWrap = false,
            )
          },
          modifier = Modifier.testTag("logs_filter_issues"),
        )
        FilterChip(
          selected = selectedFilter == LogFilter.SING_BOX,
          onClick = { selectedFilter = LogFilter.SING_BOX },
          label = {
            Text(
              text = stringResource(R.string.logs_filter_singbox),
              maxLines = 1,
              softWrap = false,
            )
          },
          modifier = Modifier.testTag("logs_filter_singbox"),
        )
      }

      Spacer(modifier = Modifier.height(10.dp))

      if (visibleLogs.isEmpty()) {
        Box(
          modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
          contentAlignment = Alignment.Center,
        ) {
          Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
          ) {
            Icon(
              imageVector = Icons.Rounded.Terminal,
              contentDescription = null,
              tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f),
              modifier = Modifier.size(48.dp),
            )
            Text(
              text = stringResource(R.string.logs_empty),
              style = MaterialTheme.typography.bodyLarge,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              textAlign = TextAlign.Center,
            )
          }
        }
      } else {
        LazyColumn(
          contentPadding = PaddingValues(bottom = 24.dp),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          items(visibleLogs, key = { it.id }) { entry ->
            LogEntryRow(entry = entry)
          }
        }
      }
    }
  }
}

@Composable
private fun LogEntryRow(entry: DiagnosticLogEntry) {
  val badgeColor = when (entry.level) {
    LogLevel.INFO -> ElectricCyan
    LogLevel.WARN -> AmberPulse
    LogLevel.ERROR -> CoralAlert
  }

  Surface(
    modifier = Modifier.fillMaxWidth(),
    shape = MaterialTheme.shapes.small,
    color = MaterialTheme.colorScheme.surfaceContainer,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)),
  ) {
    Column(
      modifier = Modifier.padding(10.dp),
      verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        Text(
          text = Formatters.formatLogTime(entry.timestampMillis),
          style = MaterialTheme.typography.labelSmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val levelLabel = when (entry.level) {
          LogLevel.INFO -> "ИНФО"
          LogLevel.WARN -> "ВНИМ"
          LogLevel.ERROR -> "ОШИБКА"
        }
        Surface(
          shape = MaterialTheme.shapes.small,
          color = badgeColor.copy(alpha = 0.16f),
        ) {
          Text(
            text = levelLabel,
            style = MaterialTheme.typography.labelSmall,
            color = badgeColor,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
          )
        }
        if (entry.source == LogSource.SING_BOX) {
          Surface(
            shape = MaterialTheme.shapes.small,
            color = EmeraldSignal.copy(alpha = 0.16f),
          ) {
            Text(
              text = "SING_BOX",
              style = MaterialTheme.typography.labelSmall,
              color = EmeraldSignal,
              modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
            )
          }
        }
        entry.attemptId?.takeIf { it > 0L }?.let { id ->
          Text(
            text = "#$id",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }
      entry.category?.takeIf { it.isNotBlank() }?.let { cat ->
        Surface(
          shape = MaterialTheme.shapes.small,
          color = AmberPulse.copy(alpha = 0.14f),
        ) {
          Text(
            text = cat,
            style = MaterialTheme.typography.labelSmall,
            color = AmberPulse,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
          )
        }
      }
      Text(
        text = entry.message,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurface,
      )
    }
  }
}
