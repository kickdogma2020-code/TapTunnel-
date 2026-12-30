package com.example.splittunnel

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

private val Context.splitTunnelDataStore: DataStore<Preferences> by preferencesDataStore(
  name = "taptunnel_split_tunnel",
)

class SplitTunnelRepository(private val context: Context) {

  private object Keys {
    val MODE = stringPreferencesKey("mode")
    val SELECTED_PACKAGES = stringSetPreferencesKey("selected_packages")
    val BYPASS_RU_TRAFFIC = booleanPreferencesKey("bypass_ru_traffic")
    val DEFAULTS_INITIALIZED = booleanPreferencesKey("defaults_initialized")
  }

  val settingsFlow: Flow<SplitTunnelSettings> = context.splitTunnelDataStore.data.map { prefs ->
    val modeName = prefs[Keys.MODE]
    val mode = runCatching {
      if (modeName != null) SplitTunnelMode.valueOf(modeName) else SplitTunnelMode.BYPASS_SELECTED
    }.getOrDefault(SplitTunnelMode.BYPASS_SELECTED)

    SplitTunnelSettings(
      mode = mode,
      selectedPackages = prefs[Keys.SELECTED_PACKAGES] ?: emptySet(),
      bypassRuTraffic = prefs[Keys.BYPASS_RU_TRAFFIC] ?: true,
      defaultsInitialized = prefs[Keys.DEFAULTS_INITIALIZED] ?: false,
    )
  }

  suspend fun getCurrentSettings(): SplitTunnelSettings {
    ensureDefaultsSeeded()
    return settingsFlow.first()
  }

  /**
   * On first run, automatically selects any installed popular Russian banking/service
   * apps so they bypass VPN by default.
   */
  suspend fun ensureDefaultsSeeded(): Set<String> = withContext(Dispatchers.IO) {
    val current = settingsFlow.first()
    if (current.defaultsInitialized) return@withContext current.selectedPackages

    val installedDefaults = findInstalledDefaultRuPackages()
    context.splitTunnelDataStore.edit { prefs ->
      if (prefs[Keys.DEFAULTS_INITIALIZED] != true) {
        prefs[Keys.MODE] = SplitTunnelMode.BYPASS_SELECTED.name
        prefs[Keys.SELECTED_PACKAGES] = installedDefaults
        prefs[Keys.BYPASS_RU_TRAFFIC] = true
        prefs[Keys.DEFAULTS_INITIALIZED] = true
      }
    }
    installedDefaults
  }

  suspend fun updateMode(mode: SplitTunnelMode) {
    context.splitTunnelDataStore.edit { prefs ->
      prefs[Keys.MODE] = mode.name
      prefs[Keys.DEFAULTS_INITIALIZED] = true
    }
  }

  suspend fun setBypassRuTraffic(enabled: Boolean) {
    context.splitTunnelDataStore.edit { prefs ->
      prefs[Keys.BYPASS_RU_TRAFFIC] = enabled
      prefs[Keys.DEFAULTS_INITIALIZED] = true
    }
  }

  suspend fun setPackageSelected(packageName: String, selected: Boolean) {
    if (packageName == context.packageName) return
    context.splitTunnelDataStore.edit { prefs ->
      val updated = (prefs[Keys.SELECTED_PACKAGES] ?: emptySet()).toMutableSet()
      if (selected) updated.add(packageName) else updated.remove(packageName)
      prefs[Keys.SELECTED_PACKAGES] = updated
      prefs[Keys.DEFAULTS_INITIALIZED] = true
    }
  }

  suspend fun replaceSelectedPackages(packages: Set<String>) {
    val sanitized = packages.filterNot { it == context.packageName }.toSet()
    context.splitTunnelDataStore.edit { prefs ->
      prefs[Keys.SELECTED_PACKAGES] = sanitized
      prefs[Keys.DEFAULTS_INITIALIZED] = true
    }
  }

  suspend fun selectInstalledRuDefaults(): Set<String> = withContext(Dispatchers.IO) {
    val ruInstalled = findInstalledDefaultRuPackages()
    context.splitTunnelDataStore.edit { prefs ->
      val merged = (prefs[Keys.SELECTED_PACKAGES] ?: emptySet()).toMutableSet()
      merged.addAll(ruInstalled)
      merged.remove(context.packageName)
      prefs[Keys.SELECTED_PACKAGES] = merged
      prefs[Keys.DEFAULTS_INITIALIZED] = true
    }
    ruInstalled
  }

  /**
   * Loads launchable user apps via `<queries>` intent filtering (no `QUERY_ALL_PACKAGES`
   * required on Android 11–16) plus explicit checks for [DefaultRuBypassPackages].
   */
  suspend fun loadInstalledApps(): List<InstalledAppInfo> = withContext(Dispatchers.IO) {
    val pm = context.packageManager
    val selfPackage = context.packageName
    val appsByPackage = linkedMapOf<String, InstalledAppInfo>()

    val launcherIntent = Intent(Intent.ACTION_MAIN).apply {
      addCategory(Intent.CATEGORY_LAUNCHER)
    }
    val resolveInfos = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      pm.queryIntentActivities(launcherIntent, PackageManager.ResolveInfoFlags.of(0))
    } else {
      @Suppress("DEPRECATION")
      pm.queryIntentActivities(launcherIntent, 0)
    }

    for (info in resolveInfos) {
      val pkg = info.activityInfo?.packageName ?: continue
      if (pkg == selfPackage || appsByPackage.containsKey(pkg)) continue
      val appInfo = info.activityInfo.applicationInfo
      val label = runCatching { info.loadLabel(pm).toString() }.getOrDefault(pkg)
      val icon = runCatching { info.loadIcon(pm) }.getOrNull()
      val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0 &&
        (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
      appsByPackage[pkg] = InstalledAppInfo(
        packageName = pkg,
        label = label.ifBlank { pkg },
        isSystemApp = isSystem,
        isRecommendedRuApp = pkg in DefaultRuBypassPackages.packageSet,
        icon = icon,
      )
    }

    // Explicitly check recommended RU packages declared in <queries>
    for (pkg in DefaultRuBypassPackages.packages) {
      if (pkg == selfPackage || appsByPackage.containsKey(pkg)) continue
      val appInfo = getApplicationInfoCompat(pm, pkg) ?: continue
      val label = runCatching { pm.getApplicationLabel(appInfo).toString() }.getOrDefault(pkg)
      val icon = runCatching { pm.getApplicationIcon(appInfo) }.getOrNull()
      appsByPackage[pkg] = InstalledAppInfo(
        packageName = pkg,
        label = label.ifBlank { pkg },
        isSystemApp = false,
        isRecommendedRuApp = true,
        icon = icon,
      )
    }

    appsByPackage.values.sortedWith(
      compareByDescending<InstalledAppInfo> { it.isRecommendedRuApp }
        .thenBy { it.label.lowercase() },
    )
  }

  private fun findInstalledDefaultRuPackages(): Set<String> {
    val pm = context.packageManager
    val found = mutableSetOf<String>()
    for (pkg in DefaultRuBypassPackages.packages) {
      if (getApplicationInfoCompat(pm, pkg) != null) {
        found.add(pkg)
      }
    }
    return found
  }

  private fun getApplicationInfoCompat(pm: PackageManager, pkg: String): ApplicationInfo? =
    runCatching {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0))
      } else {
        @Suppress("DEPRECATION")
        pm.getApplicationInfo(pkg, 0)
      }
    }.getOrNull()
}
