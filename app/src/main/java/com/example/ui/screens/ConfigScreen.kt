package com.example.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.AltRoute
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.FileOpen
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.model.TunnelSettings
import com.example.model.TunnelUiState
import io.nekohasekai.libbox.Libbox
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

@Composable
fun ConfigScreen(
  settings: TunnelSettings,
  onSaveSettings: (TunnelSettings) -> Unit,
  onResetSettings: () -> Unit,
  onShowMessage: (String) -> Unit,
  modifier: Modifier = Modifier,
  tunnelState: TunnelUiState = TunnelUiState(),
  splitTunnelSummary: String = "Приложения + обход .ru/.рф напрямую",
  onOpenSplitTunneling: () -> Unit = {},
  customSubscriptionUrls: List<String> = emptyList(),
  manualLinks: List<String> = emptyList(),
  openVpnEnabled: Boolean = false,
  onAddSubscriptionUrl: (String) -> String? = { null },
  onRemoveSubscriptionUrl: (String) -> Unit = {},
  onAddManualLink: (String) -> String? = { null },
  onRemoveManualLink: (String) -> Unit = {},
  onToggleOpenVpn: (Boolean) -> Unit = {},
) {
  val context = LocalContext.current

  var customJson by remember(settings) { mutableStateOf(settings.customConfigJson) }
  var tunStack by remember(settings) { mutableStateOf(settings.tunStack) }
  var splitBypassSelf by remember(settings) { mutableStateOf(settings.splitTunnelBypassSelf) }
  var mtuText by remember(settings) { mutableStateOf(settings.mtu.toString()) }
  var dnsServer by remember(settings) { mutableStateOf(settings.dnsServer) }
  var newSubUrl by remember { mutableStateOf("") }
  var newManualLink by remember { mutableStateOf("") }

  LaunchedEffect(settings) {
    customJson = settings.customConfigJson
    tunStack = settings.tunStack
    splitBypassSelf = settings.splitTunnelBypassSelf
    mtuText = settings.mtu.toString()
    dnsServer = settings.dnsServer
  }

  val jsonPickerLauncher = rememberLauncherForActivityResult(
    contract = ActivityResultContracts.OpenDocument(),
  ) { uri: Uri? ->
    if (uri != null) {
      runCatching {
        context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } ?: ""
      }.onSuccess { content ->
        val valid = runCatching { Json.parseToJsonElement(content).jsonObject }.isSuccess
        if (valid) {
          customJson = content
          onShowMessage("JSON-конфиг sing-box импортирован")
        } else {
          onShowMessage("Выбранный файл не является корректным JSON")
        }
      }.onFailure {
        onShowMessage("Не удалось прочитать файл: ${it.message}")
      }
    }
  }

  val savedMessage = stringResource(R.string.config_saved_toast)
  val quickDnsPresets = remember { listOf("1.1.1.1", "8.8.8.8", "9.9.9.9") }

  Box(
    modifier = modifier.fillMaxSize(),
    contentAlignment = Alignment.TopCenter,
  ) {
    Column(
      modifier = Modifier
        .fillMaxSize()
        .widthIn(max = 680.dp)
        .verticalScroll(rememberScrollState())
        .padding(horizontal = 20.dp, vertical = 16.dp),
      verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
      Column {
        Text(
          text = stringResource(R.string.config_title),
          style = MaterialTheme.typography.headlineMedium,
          color = MaterialTheme.colorScheme.onBackground,
        )
        Text(
          text = stringResource(R.string.config_subtitle),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }

      // Split Tunneling entry card
      Card(
        onClick = onOpenSplitTunneling,
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
        modifier = Modifier
          .fillMaxWidth()
          .testTag("open_split_tunneling_card"),
      ) {
        Row(
          modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 14.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Icon(
            imageVector = Icons.AutoMirrored.Rounded.AltRoute,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
          )
          Spacer(modifier = Modifier.width(12.dp))
          Column(modifier = Modifier.weight(1f)) {
            Text(
              text = "Раздельное туннелирование",
              style = MaterialTheme.typography.titleMedium,
              color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
              text = splitTunnelSummary,
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
          Icon(
            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
          )
        }
      }

      // sing-box TUN, Stack, DNS & MTU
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
            text = "TUN-интерфейс (tun0) и сеть",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
          )

          Text(
            text = "Стек обработки пакетов",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
              selected = tunStack.equals("gvisor", ignoreCase = true),
              onClick = { tunStack = "gvisor" },
              label = { Text("gVisor (рекомендуется)") },
              modifier = Modifier.testTag("stack_chip_gvisor"),
            )
            FilterChip(
              selected = tunStack.equals("system", ignoreCase = true),
              onClick = { tunStack = "system" },
              label = { Text("System") },
              modifier = Modifier.testTag("stack_chip_system"),
            )
          }

          Text(
            text = "Быстрый выбор удалённого DNS (DoH)",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            quickDnsPresets.forEach { preset ->
              FilterChip(
                selected = dnsServer.trim() == preset,
                onClick = { dnsServer = preset },
                label = { Text(preset) },
                modifier = Modifier.testTag("dns_chip_$preset"),
              )
            }
          }

          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
          ) {
            OutlinedTextField(
              value = mtuText,
              onValueChange = { mtuText = it.filter(Char::isDigit).take(4) },
              label = { Text("TUN MTU (1400)") },
              supportingText = { Text("${TunnelSettings.MIN_MTU}–${TunnelSettings.MAX_MTU}") },
              singleLine = true,
              keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
              modifier = Modifier
                .weight(1f)
                .testTag("config_mtu_input"),
            )
            OutlinedTextField(
              value = dnsServer,
              onValueChange = { dnsServer = it },
              label = { Text("DNS-сервер") },
              supportingText = { Text("По умолчанию 1.1.1.1") },
              singleLine = true,
              modifier = Modifier
                .weight(1f)
                .testTag("config_dns_input"),
            )
          }

          ToggleRow(
            title = "Исключить TapTunnel (рекомендуется)",
            subtitle = "Защищает исходящие сокеты ядра sing-box от петли через tun0",
            checked = splitBypassSelf,
            onCheckedChange = { splitBypassSelf = it },
          )

          val socksLabel = if (tunnelState.socksProxyPort > 0) tunnelState.socksProxyPort.toString() else "2080 (авто)"
          val httpLabel = if (tunnelState.httpProxyPort > 0) tunnelState.httpProxyPort.toString() else "2080 (авто)"
          Text(
            text = "Локальный прокси: 127.0.0.1 • SOCKS5: $socksLabel • HTTP: $httpLabel",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }

      // Subscription URLs management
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
            text = "Подписки URL и ручные ключи",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
          )
          Text(
            text = "Встроенные агрегаторы (Igareck White-CIDR & Rus-Mobile, OpenRay Telegram, Zieng2, Barry-Far) загружаются через jsDelivr. Ниже можно добавить свои URL подписок или вставить одиночные ссылки vless:// / hy2://.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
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

          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            OutlinedTextField(
              value = newManualLink,
              onValueChange = { newManualLink = it },
              label = { Text("Одиночный ключ (vless://, hy2://…)") },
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

          ToggleRow(
            title = "Включить список VPN Gate (OpenVPN)",
            subtitle = "Добавляет профили .ovpn для экспорта (ядро sing-box работает с VLESS/VMess/Trojan/SS/Hy2/WG)",
            checked = openVpnEnabled,
            onCheckedChange = onToggleOpenVpn,
          )
        }
      }

      // Custom sing-box JSON editor + import + checkConfig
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
            text = "Пользовательский JSON-конфиг sing-box",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
          )
          Text(
            text = "Если заполнено, будет использован этот JSON-конфиг при запуске без выбора сервера из списка.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            OutlinedButton(
              onClick = { jsonPickerLauncher.launch(arrayOf("application/json", "text/plain", "*/*")) },
              modifier = Modifier
                .weight(1f)
                .testTag("import_config_button"),
              shape = MaterialTheme.shapes.medium,
            ) {
              Icon(imageVector = Icons.Rounded.FileOpen, contentDescription = null)
              Spacer(modifier = Modifier.width(6.dp))
              Text(text = stringResource(R.string.config_import_json), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            OutlinedButton(
              onClick = {
                val trimmed = customJson.trim()
                if (trimmed.isEmpty()) {
                  onShowMessage("Поле JSON пустое")
                } else {
                  val syntaxOk = runCatching { Json.parseToJsonElement(trimmed).jsonObject }.isSuccess
                  if (!syntaxOk) {
                    onShowMessage("Ошибка синтаксиса JSON")
                  } else {
                    runCatching { Libbox.checkConfig(trimmed) }
                      .onSuccess { onShowMessage("Конфиг sing-box корректен!") }
                      .onFailure { err -> onShowMessage("Ошибка libbox: ${err.message}") }
                  }
                }
              },
              shape = MaterialTheme.shapes.medium,
              modifier = Modifier.testTag("validate_config_button"),
            ) {
              Icon(imageVector = Icons.Rounded.CheckCircle, contentDescription = "Проверить JSON")
            }
          }

          OutlinedTextField(
            value = customJson,
            onValueChange = { customJson = it },
            placeholder = {
              Text("{\"inbounds\": [{\"type\": \"tun\", \"interface_name\": \"tun0\", \"address\": [\"172.19.0.1/30\"], \"mtu\": 1400, \"stack\": \"gvisor\"}], \"outbounds\": [...]}")
            },
            minLines = 4,
            maxLines = 8,
            textStyle = MaterialTheme.typography.labelMedium,
            modifier = Modifier
              .fillMaxWidth()
              .testTag("config_custom_json_input"),
          )
        }
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        OutlinedButton(
          onClick = {
            onResetSettings()
            onShowMessage("Настройки по умолчанию восстановлены (MTU 1400, gVisor)")
          },
          modifier = Modifier
            .weight(1f)
            .testTag("reset_config_button"),
          shape = MaterialTheme.shapes.medium,
        ) {
          Icon(imageVector = Icons.Rounded.RestartAlt, contentDescription = null)
          Spacer(modifier = Modifier.width(6.dp))
          Text(text = stringResource(R.string.config_reset))
        }

        Button(
          onClick = {
            if (customJson.isNotBlank()) {
              val validJson = runCatching { Json.parseToJsonElement(customJson).jsonObject }.isSuccess
              if (!validJson) {
                onShowMessage("Пользовательский JSON должен быть корректным объектом")
                return@Button
              }
            }
            val parsedMtu = (mtuText.toIntOrNull() ?: TunnelSettings.DEFAULT_MTU)
              .coerceIn(TunnelSettings.MIN_MTU, TunnelSettings.MAX_MTU)
            onSaveSettings(
              settings.copy(
                customConfigJson = customJson.trim(),
                splitTunnelBypassSelf = splitBypassSelf,
                mtu = parsedMtu,
                dnsServer = dnsServer.trim().ifBlank { TunnelSettings.DEFAULT_DNS_SERVER },
                tunStack = tunStack,
              ),
            )
            onShowMessage(savedMessage)
          },
          modifier = Modifier
            .weight(1f)
            .testTag("save_config_button"),
          shape = MaterialTheme.shapes.medium,
        ) {
          Icon(imageVector = Icons.Rounded.Save, contentDescription = null)
          Spacer(modifier = Modifier.width(6.dp))
          Text(text = stringResource(R.string.config_save))
        }
      }

      Spacer(modifier = Modifier.height(16.dp))
    }
  }
}

@Composable
private fun ToggleRow(
  title: String,
  subtitle: String,
  checked: Boolean,
  onCheckedChange: (Boolean) -> Unit,
) {
  Row(
    modifier = Modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.SpaceBetween,
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
      Text(
        text = title,
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.onSurface,
      )
      Text(
        text = subtitle,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
    Switch(checked = checked, onCheckedChange = onCheckedChange)
  }
}
