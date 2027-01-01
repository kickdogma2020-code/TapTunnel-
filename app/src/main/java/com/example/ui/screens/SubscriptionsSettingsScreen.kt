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
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
fun SubscriptionsSettingsScreen(
  customSubscriptionUrls: List<String>,
  manualLinks: List<String>,
  openVpnEnabled: Boolean,
  availableServersCount: Int,
  isRefreshing: Boolean,
  onBack: () -> Unit,
  onRefreshNow: () -> Unit,
  onAddSubscriptionUrl: (String) -> String?,
  onRemoveSubscriptionUrl: (String) -> Unit,
  onAddManualLink: (String) -> String?,
  onRemoveManualLink: (String) -> Unit,
  onToggleOpenVpn: (Boolean) -> Unit,
  onShowMessage: (String) -> Unit,
  modifier: Modifier = Modifier,
  onImportTxtContent: (String) -> String = { "" },
  onClearCache: () -> Unit = {},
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
            text = "Автообновление каждые 6 часов • Доступно узлов: $availableServersCount",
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
            text = "Источники vpn-keys (AviaMastersGH, Luxxuria, Flaafix AetrisVPN, Subzio, Igareck) и автопоиск через GitHub API обновляются автоматически через CDN-зеркала.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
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

          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
              Text(
                text = "Список VPN Gate (OpenVPN)",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
              )
              Text(
                text = "Загружает профили .ovpn (ядро sing-box работает с VLESS/VMess/Trojan/SS/Hy2/WG)",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
            Switch(checked = openVpnEnabled, onCheckedChange = onToggleOpenVpn)
          }
        }
      }

      Spacer(modifier = Modifier.height(12.dp))
    }
  }
}
