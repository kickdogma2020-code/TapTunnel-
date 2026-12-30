package com.example.splittunnel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class SplitTunnelingUiState(
  val settings: SplitTunnelSettings = SplitTunnelSettings(),
  val installedApps: List<InstalledAppInfo> = emptyList(),
  val searchQuery: String = "",
  val isLoadingApps: Boolean = true,
  val showSystemApps: Boolean = false,
) {
  val filteredApps: List<InstalledAppInfo>
    get() {
      val query = searchQuery.trim().lowercase()
      return installedApps
        .asSequence()
        .filter { showSystemApps || !it.isSystemApp || it.packageName in settings.selectedPackages || it.isRecommendedRuApp }
        .filter { app ->
          if (query.isEmpty()) true
          else app.label.lowercase().contains(query) || app.packageName.lowercase().contains(query)
        }
        .sortedWith(
          compareByDescending<InstalledAppInfo> { it.packageName in settings.selectedPackages }
            .thenByDescending { it.isRecommendedRuApp }
            .thenBy { it.label.lowercase() },
        )
        .toList()
    }
}

class SplitTunnelingViewModel(application: Application) : AndroidViewModel(application) {

  private val repository = SplitTunnelRepository(application)

  private val _uiState = MutableStateFlow(SplitTunnelingUiState())
  val uiState: StateFlow<SplitTunnelingUiState> = _uiState.asStateFlow()

  init {
    viewModelScope.launch {
      repository.ensureDefaultsSeeded()
      repository.settingsFlow.collect { settings ->
        _uiState.update { it.copy(settings = settings) }
      }
    }
    reloadInstalledApps()
  }

  fun reloadInstalledApps() {
    viewModelScope.launch {
      _uiState.update { it.copy(isLoadingApps = true) }
      val apps = repository.loadInstalledApps()
      _uiState.update { it.copy(installedApps = apps, isLoadingApps = false) }
    }
  }

  fun setMode(mode: SplitTunnelMode) {
    viewModelScope.launch {
      repository.updateMode(mode)
    }
  }

  fun setBypassRuTraffic(enabled: Boolean) {
    viewModelScope.launch {
      repository.setBypassRuTraffic(enabled)
    }
  }

  fun togglePackage(packageName: String, enabled: Boolean) {
    viewModelScope.launch {
      repository.setPackageSelected(packageName, enabled)
    }
  }

  fun updateSearchQuery(query: String) {
    _uiState.update { it.copy(searchQuery = query) }
  }

  fun setShowSystemApps(show: Boolean) {
    _uiState.update { it.copy(showSystemApps = show) }
  }

  fun selectRecommendedRuApps() {
    viewModelScope.launch {
      repository.selectInstalledRuDefaults()
    }
  }

  fun clearSelectedApps() {
    viewModelScope.launch {
      repository.replaceSelectedPackages(emptySet())
    }
  }
}
