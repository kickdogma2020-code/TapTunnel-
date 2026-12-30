package com.example.splittunnel

import android.graphics.drawable.Drawable
import kotlinx.serialization.Serializable

@Serializable
enum class SplitTunnelMode(
  val title: String,
  val shortLabel: String,
  val description: String,
) {
  BYPASS_SELECTED(
    title = "Исключить выбранные",
    shortLabel = "Bypass",
    description = "Все приложения работают через VPN, кроме отмеченных",
  ),
  ONLY_SELECTED(
    title = "Только выбранные",
    shortLabel = "Allow",
    description = "VPN работает исключительно для отмеченных приложений",
  ),
}

@Serializable
data class SplitTunnelSettings(
  val mode: SplitTunnelMode = SplitTunnelMode.BYPASS_SELECTED,
  val selectedPackages: Set<String> = emptySet(),
  val bypassRuTraffic: Boolean = true,
  val defaultsInitialized: Boolean = false,
)

data class InstalledAppInfo(
  val packageName: String,
  val label: String,
  val isSystemApp: Boolean,
  val isRecommendedRuApp: Boolean = false,
  val icon: Drawable? = null,
)

object DefaultRuBypassPackages {
  val packages: List<String> = listOf(
    "ru.sberbankmobile",
    "com.idamob.tinkoff.android",
    "ru.vtb24.mobilebanking.android",
    "ru.alfabank.mobile.android",
    "ru.gosuslugi.mobile",
    "ru.yandex.taxi",
    "ru.ozon.app.android",
    "com.wildberries.ru",
    "ru.kinopoisk",
  )

  val packageSet: Set<String> = packages.toSet()

  val ruDirectDomainSuffixes: List<String> = listOf(
    ".ru",
    ".su",
    ".xn--p1ai",
    ".yandex",
    ".vk.com",
    ".vkvideo.ru",
    ".mail.ru",
    ".ozon.ru",
    ".wildberries.ru",
    ".sberbank.ru",
    ".sber.ru",
    ".tbank.ru",
    ".tinkoff.ru",
    ".vtb.ru",
    ".alfabank.ru",
    ".gosuslugi.ru",
    ".kinopoisk.ru",
    ".avito.ru",
    ".2gis.ru",
    ".dzen.ru",
    ".rambler.ru",
    ".rbc.ru",
    ".mos.ru",
  )
}
