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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CheckCircle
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
import androidx.compose.ui.text.font.FontWeight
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
fun ConnectionSettingsScreen(
  settings: TunnelSettings,
  tunnelState: TunnelUiState,
  onBack: () -> Unit,
  onSaveSettings: (TunnelSettings) -> Unit,
  onResetSettings: () -> Unit,
  onShowMessage: (String) -> Unit,
  modifier: Modifier = Modifier,
) {
  val context = LocalContext.current

  var customJson by remember(settings) { mutableStateOf(settings.customConfigJson) }
  var tunStack by remember(settings) { mutableStateOf(settings.tunStack) }
  var splitBypassSelf by remember(settings) { mutableStateOf(settings.splitTunnelBypassSelf) }
  var debugLogging by remember(settings) { mutableStateOf(settings.debugLoggingEnabled) }
  var keepLegacyRealityFp by remember(settings) { mutableStateOf(settings.keepLegacyRealityFingerprint) }
  var realityRecordFragment by remember(settings) { mutableStateOf(settings.realityRecordFragment) }
  var mtuText by remember(settings) { mutableStateOf(settings.mtu.toString()) }
  var dnsServer by remember(settings) { mutableStateOf(settings.dnsServer) }

  LaunchedEffect(settings) {
    customJson = settings.customConfigJson
    tunStack = settings.tunStack
    splitBypassSelf = settings.splitTunnelBypassSelf
    debugLogging = settings.debugLoggingEnabled
    keepLegacyRealityFp = settings.keepLegacyRealityFingerprint
    realityRecordFragment = settings.realityRecordFragment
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
          modifier = Modifier.testTag("connection_settings_back_button"),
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
            text = "Параметры соединения",
            style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
            color = MaterialTheme.colorScheme.onBackground,
          )
          Text(
            text = "DNS, MTU 1400, стек gVisor/System и JSON sing-box",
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
              selected = tunStack.equals("mixed", ignoreCase = true),
              onClick = { tunStack = "mixed" },
              label = { Text("Mixed (рекомендуется)") },
              modifier = Modifier.testTag("stack_chip_mixed"),
            )
            FilterChip(
              selected = tunStack.equals("system", ignoreCase = true),
              onClick = { tunStack = "system" },
              label = { Text("System") },
              modifier = Modifier.testTag("stack_chip_system"),
            )
            FilterChip(
              selected = tunStack.equals("gvisor", ignoreCase = true),
              onClick = { tunStack = "gvisor" },
              label = { Text("gVisor") },
              modifier = Modifier.testTag("stack_chip_gvisor"),
            )
          }

          Text(
            text = "Быстрый выбор удалённого DNS",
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

          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
              Text(
                text = "Исключить TapTunnel (рекомендуется)",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
              )
              Text(
                text = "Защищает исходящие сокеты ядра sing-box от петли через tun0",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
            Switch(checked = splitBypassSelf, onCheckedChange = { splitBypassSelf = it })
          }

          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
              Text(
                text = "Подробные логи sing-box (info)",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
              )
              Text(
                text = "По умолчанию включён уровень warn; info полезен для отладки DNS и REALITY",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
            Switch(
              checked = debugLogging,
              onCheckedChange = { debugLogging = it },
              modifier = Modifier.testTag("debug_logging_switch"),
            )
          }

          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
              Text(
                text = "Фрагментация REALITY (record_fragment)",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
              )
              Text(
                text = "Разбивает TLS ClientHello на фрагменты для обхода DPI при X25519MLKEM768",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
            Switch(
              checked = realityRecordFragment,
              onCheckedChange = { realityRecordFragment = it },
              modifier = Modifier.testTag("reality_record_fragment_switch"),
            )
          }

          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
              Text(
                text = "Старые отпечатки uTLS для REALITY",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
              )
              Text(
                text = "По умолчанию edge/ios/android/360/qq меняются на chrome (MLKEM768); включите только для старых серверов",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
            Switch(
              checked = keepLegacyRealityFp,
              onCheckedChange = { keepLegacyRealityFp = it },
              modifier = Modifier.testTag("legacy_reality_fp_switch"),
            )
          }

          val socksLabel = if (tunnelState.socksProxyPort > 0) tunnelState.socksProxyPort.toString() else "2080 (авто)"
          val httpLabel = if (tunnelState.httpProxyPort > 0) tunnelState.httpProxyPort.toString() else "2080 (авто)"
          Text(
            text = "Локальный прокси: 127.0.0.1 • SOCKS5: $socksLabel • HTTP: $httpLabel",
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
            onShowMessage("Настройки по умолчанию восстановлены (MTU 1400, Mixed)")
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
                debugLoggingEnabled = debugLogging,
                keepLegacyRealityFingerprint = keepLegacyRealityFp,
                realityRecordFragment = realityRecordFragment,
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

      Spacer(modifier = Modifier.height(12.dp))
    }
  }
}
