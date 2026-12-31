package com.example.servers.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.servers.data.ServerRepository
import com.example.servers.model.VpnProtocol
import com.example.servers.model.VpnServer
import com.example.ui.theme.CoralAlert

@Composable
fun SubscriptionSourcesDialog(
  customUrls: List<String>,
  openVpnEnabled: Boolean,
  onAddUrl: (String) -> String?,
  onRemoveUrl: (String) -> Unit,
  onToggleOpenVpn: (Boolean) -> Unit,
  onDismiss: () -> Unit,
) {
  var newUrl by remember { mutableStateOf("") }
  var validationError by remember { mutableStateOf<String?>(null) }

  AlertDialog(
    onDismissRequest = onDismiss,
    containerColor = MaterialTheme.colorScheme.surfaceContainer,
    title = {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Icon(
          imageVector = Icons.Rounded.Public,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.primary,
          modifier = Modifier.size(22.dp),
        )
        Text(
          text = "Источники подписок",
          style = MaterialTheme.typography.titleLarge,
        )
      }
    },
    text = {
      Column(
        modifier = Modifier
          .fillMaxWidth()
          .heightIn(max = 420.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        Text(
          text = "Встроенные списки автоматически пробуют зеркала cdn.jsdelivr.net, если GitHub недоступен.",
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
            Text(
              text = "VPN Gate (OpenVPN CSV)",
              style = MaterialTheme.typography.titleMedium,
            )
            Text(
              text = "Официальный фид vpngate.net/api/iphone/",
              style = MaterialTheme.typography.labelSmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
          Switch(
            checked = openVpnEnabled,
            onCheckedChange = onToggleOpenVpn,
            modifier = Modifier.testTag("toggle_vpngate_switch"),
          )
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f))

        OutlinedTextField(
          value = newUrl,
          onValueChange = {
            newUrl = it
            validationError = null
          },
          label = { Text("URL подписки или ключ vless:// / hy2://") },
          placeholder = { Text("https://... или vless://...") },
          singleLine = true,
          isError = validationError != null,
          supportingText = validationError?.let { msg -> { Text(msg, color = CoralAlert) } },
          modifier = Modifier
            .fillMaxWidth()
            .testTag("custom_subscription_input"),
        )

        Button(
          onClick = {
            val err = onAddUrl(newUrl)
            if (err == null) {
              newUrl = ""
              validationError = null
            } else {
              validationError = err
            }
          },
          modifier = Modifier
            .fillMaxWidth()
            .testTag("add_subscription_button"),
          shape = MaterialTheme.shapes.medium,
        ) {
          Icon(
            imageVector = Icons.Rounded.Add,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
          )
          Spacer(modifier = Modifier.width(6.dp))
          Text("Добавить источник")
        }

        LazyColumn(
          modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 180.dp),
          verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          if (customUrls.isNotEmpty()) {
            item {
              Text(
                text = "ПОЛЬЗОВАТЕЛЬСКИЕ (${customUrls.size})",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
              )
            }
            items(customUrls, key = { it }) { url ->
              Surface(
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)),
              ) {
                Row(
                  modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 10.dp),
                  verticalAlignment = Alignment.CenterVertically,
                ) {
                  Text(
                    text = url,
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                  )
                  IconButton(onClick = { onRemoveUrl(url) }) {
                    Icon(
                      imageVector = Icons.Rounded.DeleteOutline,
                      contentDescription = "Удалить источник",
                      tint = CoralAlert,
                      modifier = Modifier.size(18.dp),
                    )
                  }
                }
              }
            }
          }

          item {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
              text = "ВСТРОЕННЫЕ ИСТОЧНИКИ",
              style = MaterialTheme.typography.labelSmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
          items(ServerRepository.defaultFeeds, key = { it.id }) { feed ->
            Surface(
              shape = MaterialTheme.shapes.small,
              color = MaterialTheme.colorScheme.surface,
            ) {
              Column(
                modifier = Modifier
                  .fillMaxWidth()
                  .padding(horizontal = 10.dp, vertical = 6.dp),
              ) {
                Text(
                  text = feed.label,
                  style = MaterialTheme.typography.bodyMedium,
                  color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                  text = "GitHub + зеркало jsDelivr",
                  style = MaterialTheme.typography.labelSmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
              }
            }
          }
        }
      }
    },
    confirmButton = {
      TextButton(onClick = onDismiss) {
        Text("Готово")
      }
    },
  )
}

@Composable
fun ConfigPreviewDialog(
  server: VpnServer,
  configText: String,
  onCopied: (String) -> Unit,
  onDismiss: () -> Unit,
) {
  @Suppress("DEPRECATION")
  val clipboard = LocalClipboardManager.current
  val isOpenVpn = server.protocol == VpnProtocol.OPENVPN

  AlertDialog(
    onDismissRequest = onDismiss,
    containerColor = MaterialTheme.colorScheme.surfaceContainer,
    title = {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          text = if (isOpenVpn) "Профиль OpenVPN (.ovpn)" else "Конфиг sing-box JSON",
          style = MaterialTheme.typography.titleMedium,
          modifier = Modifier.weight(1f),
        )
        IconButton(onClick = onDismiss) {
          Icon(
            imageVector = Icons.Rounded.Close,
            contentDescription = "Закрыть",
            modifier = Modifier.size(20.dp),
          )
        }
      }
    },
    text = {
      Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
          text = "${server.countryFlag} ${server.name} • ${server.protocolBadge}",
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.primary,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
        Surface(
          modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 300.dp),
          shape = MaterialTheme.shapes.small,
          color = MaterialTheme.colorScheme.background,
          border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)),
        ) {
          LazyColumn(modifier = Modifier.padding(10.dp)) {
            item {
              Text(
                text = configText,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurface,
              )
            }
          }
        }
      }
    },
    confirmButton = {
      Button(
        onClick = {
          clipboard.setText(AnnotatedString(configText))
          onCopied(if (isOpenVpn) "Профиль .ovpn скопирован" else "JSON для sing-box скопирован")
          onDismiss()
        },
        modifier = Modifier.testTag("copy_generated_config_button"),
      ) {
        Icon(
          imageVector = Icons.Rounded.ContentCopy,
          contentDescription = null,
          modifier = Modifier.size(16.dp),
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text("Копировать")
      }
    },
    dismissButton = {
      TextButton(onClick = onDismiss) {
        Text("Закрыть")
      }
    },
  )
}
