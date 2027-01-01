package com.example.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.FileOpen
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.clickable
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.servers.data.ServerRepository
import com.example.servers.model.FeedCategory
import com.example.servers.model.RefreshIntervalOption
import com.example.servers.model.SourceAnalyticsEntry
import com.example.ui.theme.CoralAlert
import com.example.ui.theme.ElectricCyan
import com.example.ui.theme.EmeraldSignal
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun SubscriptionsSettingsScreen(
  customSubscriptionUrls: List<String>,
  manualLinks: List<String>,
  availableServersCount: Int,
  isRefreshing: Boolean,
  onBack: () -> Unit,
  onRefreshNow: () -> Unit,
  onAddSubscriptionUrl: (String) -> String?,
  onRemoveSubscriptionUrl: (String) -> Unit,
  onAddManualLink: (String) -> String?,
  onRemoveManualLink: (String) -> Unit,
  onShowMessage: (String) -> Unit,
  modifier: Modifier = Modifier,
  onImportTxtContent: (String) -> String = { "" },
  onClearCache: () -> Unit = {},
  refreshInterval: RefreshIntervalOption = RefreshIntervalOption.SIX_HOURS,
  sourceAnalytics: List<SourceAnalyticsEntry> = emptyList(),
  onSelectRefreshInterval: (RefreshIntervalOption) -> Unit = {},
  enabledOptionalFeedIds: Set<String> = emptySet(),
  onToggleOptionalFeed: (String, Boolean) -> Unit = { _, _ -> },
) {
  val context = LocalContext.current
  var newSubUrl by remember { mutableStateOf("") }
  var newManualLink by remember { mutableStateOf("") }

  val txtFileLauncher = rememberLauncherForActivityResult(
    contract = ActivityResultContracts.GetContent(),
  ) { uri: Uri? ->
    if (uri != null) {
      runCatching {
        context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } ?: ""
      }.onSuccess { content ->
        val resultMsg = onImportTxtContent(content)
        if (resultMsg.isNotBlank()) {
          onShowMessage(resultMsg)
        }
      }.onFailure { err ->
        onShowMessage("Не удалось прочитать файл: ${err.message}")
      }
    }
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
        .widthIn(max = 680.dp)
        .statusBarsPadding()
        .navigationBarsPadding()
        .verticalScroll(rememberScrollState())
        .padding(horizontal = 20.dp, vertical = 12.dp),
      verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        IconButton(
          onClick = onBack,
          modifier = Modifier.testTag("subscriptions_back_button"),
        ) {
          Icon(
            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
            contentDescription = "Назад",
            tint = MaterialTheme.colorScheme.onBackground,
          )
        }
        Spacer(modifier = Modifier.width(4.dp))
        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = "Подписки и ключи",
            style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
            color = MaterialTheme.colorScheme.onBackground,
          )
          Text(
            text = "Автообновление: ${refreshInterval.label} • Доступно узлов: $availableServersCount",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }

      Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)),
      ) {
        Column(
          modifier = Modifier.padding(16.dp),
          verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
          Text(
            text = "Источники серверов",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
          )
          Text(
            text = "Загрузка идёт напрямую с raw.githubusercontent.com с резервным переключением на cdn.jsdelivr.net (и GitLab для Igareck).",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          Text(
            text = "Интервал автообновления",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            RefreshIntervalOption.entries.forEach { option ->
              val selected = option == refreshInterval
              Surface(
                modifier = Modifier
                  .weight(1f)
                  .minimumInteractiveComponentSize()
                  .clip(RoundedCornerShape(12.dp))
                  .clickable { onSelectRefreshInterval(option) }
                  .testTag("refresh_interval_${option.hours}h"),
                shape = RoundedCornerShape(12.dp),
                color = if (selected) {
                  ElectricCyan.copy(alpha = 0.16f)
                } else {
                  MaterialTheme.colorScheme.surfaceContainerHigh
                },
                border = BorderStroke(
                  1.dp,
                  if (selected) ElectricCyan.copy(alpha = 0.7f) else MaterialTheme.colorScheme.outline.copy(alpha = 0.35f),
                ),
              ) {
                Box(
                  modifier = Modifier.padding(horizontal = 6.dp, vertical = 10.dp),
                  contentAlignment = Alignment.Center,
                ) {
                  Text(
                    text = option.label,
                    style = MaterialTheme.typography.labelMedium.copy(
                      fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                    ),
                    color = if (selected) ElectricCyan else MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    softWrap = false,
                  )
                }
              }
            }
          }
          OutlinedButton(
            onClick = onRefreshNow,
            enabled = !isRefreshing,
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier
              .fillMaxWidth()
              .testTag("subscriptions_force_refresh_button"),
          ) {
            if (isRefreshing) {
              CircularProgressIndicator(
                modifier = Modifier.size(16.dp),
                strokeWidth = 2.dp,
              )
              Spacer(modifier = Modifier.width(8.dp))
              Text("Обновление подписок…")
            } else {
              Icon(imageVector = Icons.Rounded.Refresh, contentDescription = null)
              Spacer(modifier = Modifier.width(8.dp))
              Text("Обновить списки сейчас")
            }
          }
          OutlinedButton(
            onClick = { txtFileLauncher.launch("text/*") },
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier
              .fillMaxWidth()
              .testTag("import_txt_file_button"),
          ) {
            Icon(imageVector = Icons.Rounded.FileOpen, contentDescription = null)
            Spacer(modifier = Modifier.width(8.dp))
            Text("Импорт из файла (.txt)")
          }
          OutlinedButton(
            onClick = {
              onClearCache()
              onShowMessage("Кэш подписок очищен (ручные ключи сохранены)")
            },
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier
              .fillMaxWidth()
              .testTag("clear_feed_cache_button"),
          ) {
            Icon(imageVector = Icons.Rounded.DeleteOutline, contentDescription = null)
            Spacer(modifier = Modifier.width(8.dp))
            Text("Очистить кэш подписок")
          }
        }
      }

      val analyticsItems = remember(sourceAnalytics) {
        if (sourceAnalytics.isNotEmpty()) sourceAnalytics
        else ServerRepository.defaultFeeds.map { feed ->
          SourceAnalyticsEntry(
            feedId = feed.id,
            label = feed.label,
            categoryTag = feed.category.tag,
          )
        }
      }
      val deferredXhttpTotal = remember(analyticsItems) {
        analyticsItems.sumOf { it.deferredXhttpCount }
      }
      val timeFormatter = remember { SimpleDateFormat("dd.MM HH:mm", Locale.getDefault()) }
      Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)),
        modifier = Modifier.testTag("source_analytics_card"),
      ) {
        Column(
          modifier = Modifier.padding(16.dp),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Text(
            text = "Аналитика источников (${analyticsItems.size})",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
          )
          Text(
            text = "Зеркало, категория, число ключей, время обновления и статистика проверок узлов (✓ успешных / ✕ сбоев).",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          if (deferredXhttpTotal > 0) {
            Text(
              text = "Отложено до перехода на sing-box-lx: $deferredXhttpTotal шт. (xhttp / splithttp)",
              style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
              color = ElectricCyan,
              modifier = Modifier.testTag("deferred_xhttp_summary"),
            )
          }
          analyticsItems.forEachIndexed { idx, entry ->
            if (idx > 0) {
              HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.22f))
            }
            val mirrorLabel = entry.lastMirror.ifBlank { "—" }
            val mirrorColor = when (mirrorLabel) {
              "raw" -> EmeraldSignal
              "jsDelivr", "githack", "gitlab", "github" -> ElectricCyan
              "ошибка" -> CoralAlert
              else -> MaterialTheme.colorScheme.onSurfaceVariant
            }
            val updatedText = entry.lastSuccessMillis?.let { ts ->
              timeFormatter.format(Date(ts))
            } ?: "не обновлялся"
            val categoryLabel = FeedCategory.entries.firstOrNull { it.tag == entry.categoryTag }?.labelRu
            Row(
              modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.SpaceBetween,
            ) {
              Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                Text(
                  text = entry.label,
                  style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                  color = MaterialTheme.colorScheme.onSurface,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                )
                Text(
                  text = buildString {
                    append("${entry.lastKeyCount} ключей • $updatedText")
                    if (!categoryLabel.isNullOrBlank()) {
                      append(" • $categoryLabel")
                    }
                  },
                  style = MaterialTheme.typography.labelSmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                  maxLines = 2,
                  overflow = TextOverflow.Ellipsis,
                )
                if (entry.deferredXhttpCount > 0) {
                  Text(
                    text = "отложено до перехода на sing-box-lx: ${entry.deferredXhttpCount} шт.",
                    style = MaterialTheme.typography.labelSmall,
                    color = ElectricCyan,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                  )
                }
              }
              Column(horizontalAlignment = Alignment.End) {
                Surface(
                  shape = RoundedCornerShape(999.dp),
                  color = mirrorColor.copy(alpha = 0.14f),
                ) {
                  Text(
                    text = mirrorLabel,
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = mirrorColor,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                  )
                }
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                  text = "✓ ${entry.verifySuccessCount} / ✕ ${entry.verifyFailureCount}",
                  style = MaterialTheme.typography.labelSmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                  maxLines = 1,
                  softWrap = false,
                )
              }
            }
          }
        }
      }

      Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)),
        modifier = Modifier.testTag("optional_feeds_card"),
      ) {
        Column(
          modifier = Modifier.padding(16.dp),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Text(
            text = "Дополнительные списки",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
          )
          Text(
            text = "Крупные зеркала выключены по умолчанию, чтобы не замедлять парсинг. Включите при нехватке узлов и нажмите «Обновить списки».",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          ServerRepository.optionalFeeds.forEachIndexed { idx, feed ->
            if (idx > 0) {
              HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.22f))
            }
            val isEnabled = feed.id in enabledOptionalFeedIds
            Row(
              modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.SpaceBetween,
            ) {
              Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                Text(
                  text = feed.label,
                  style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                  color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                  text = feed.category.labelRu,
                  style = MaterialTheme.typography.labelSmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
              }
              Switch(
                checked = isEnabled,
                onCheckedChange = { onToggleOptionalFeed(feed.id, it) },
                modifier = Modifier.testTag("optional_feed_${feed.id}"),
              )
            }
          }
        }
      }

      Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)),
      ) {
        Column(
          modifier = Modifier.padding(16.dp),
          verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          Text(
            text = "Свои URL подписок",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
          )
          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            OutlinedTextField(
              value = newSubUrl,
              onValueChange = { newSubUrl = it },
              label = { Text("URL подписки (https://…)") },
              singleLine = true,
              modifier = Modifier
                .weight(1f)
                .testTag("config_sub_url_input"),
            )
            OutlinedButton(
              onClick = {
                val err = onAddSubscriptionUrl(newSubUrl)
                if (err != null) {
                  onShowMessage(err)
                } else {
                  newSubUrl = ""
                  onShowMessage("Источник подписки добавлен")
                }
              },
              shape = MaterialTheme.shapes.medium,
              modifier = Modifier.testTag("config_add_sub_button"),
            ) {
              Icon(imageVector = Icons.Rounded.Add, contentDescription = "Добавить подписку")
            }
          }

          customSubscriptionUrls.forEach { url ->
            Row(
              modifier = Modifier.fillMaxWidth(),
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Text(
                text = url,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
              )
              IconButton(onClick = { onRemoveSubscriptionUrl(url) }) {
                Icon(
                  imageVector = Icons.Rounded.DeleteOutline,
                  contentDescription = "Удалить подписку",
                  tint = MaterialTheme.colorScheme.error,
                )
              }
            }
          }
        }
      }

      Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)),
      ) {
        Column(
          modifier = Modifier.padding(16.dp),
          verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          Text(
            text = "Ручные ключи",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
          )
          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            OutlinedTextField(
              value = newManualLink,
              onValueChange = { newManualLink = it },
              label = { Text("Ключ (vless://, hy2://, trojan://…)") },
              singleLine = true,
              modifier = Modifier
                .weight(1f)
                .testTag("config_manual_link_input"),
            )
            OutlinedButton(
              onClick = {
                val err = onAddManualLink(newManualLink)
                if (err != null) {
                  onShowMessage(err)
                } else {
                  newManualLink = ""
                  onShowMessage("Ключ добавлен и выбран для подключения")
                }
              },
              shape = MaterialTheme.shapes.medium,
              modifier = Modifier.testTag("config_add_manual_link_button"),
            ) {
              Icon(imageVector = Icons.Rounded.Add, contentDescription = "Добавить ключ вручную")
            }
          }

          manualLinks.forEach { link ->
            Row(
              modifier = Modifier.fillMaxWidth(),
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Text(
                text = link,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
              )
              IconButton(onClick = { onRemoveManualLink(link) }) {
                Icon(
                  imageVector = Icons.Rounded.DeleteOutline,
                  contentDescription = "Удалить ключ",
                  tint = MaterialTheme.colorScheme.error,
                )
              }
            }
          }
        }
      }

      Spacer(modifier = Modifier.height(12.dp))
    }
  }
}
