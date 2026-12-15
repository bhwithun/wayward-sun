package com.brian.solwidget.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.brian.solwidget.data.AppStorage
import com.brian.solwidget.data.ForecastRepository
import com.brian.solwidget.data.WeatherRepository
import com.brian.solwidget.widget.WidgetUpdater
import com.brian.solwidget.work.RefreshScheduler
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class SettingsUiState(
    val cacheUrl: String = AppStorage.DEFAULT_CACHE_URL,
    val resourceId: String = AppStorage.DEFAULT_RESOURCE_ID,
    val saved: Boolean = false,
    val isSaving: Boolean = false,
    val errorMessage: String? = null,
    val gasDollars: String = "0.60"
)

class SettingsViewModel(application: Application) : AndroidViewModel(application) {
    private val repo = ForecastRepository.get(application)
    private val weatherRepo = WeatherRepository.get(application)
    private val storage = AppStorage(application)

    private val _uiState = MutableStateFlow(SettingsUiState())
    val uiState: StateFlow<SettingsUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    cacheUrl = storage.cacheUrlOnce(),
                    resourceId = storage.resourceIdOnce(),
                    gasDollars = String.format("%.2f", storage.gasAuxDollarsOnce())
                )
            }
        }
    }

    fun onCacheUrlChange(value: String) {
        _uiState.update { it.copy(cacheUrl = value, saved = false, errorMessage = null) }
    }

    fun onResourceIdChange(value: String) {
        _uiState.update { it.copy(resourceId = value, saved = false, errorMessage = null) }
    }

    fun onGasDollarsChange(value: String) {
        _uiState.update { it.copy(gasDollars = value, saved = false, errorMessage = null) }
    }

    fun save() {
        viewModelScope.launch {
            _uiState.update { it.copy(isSaving = true, errorMessage = null) }
            try {
                val gas = _uiState.value.gasDollars.toDoubleOrNull()
                if (gas == null || gas < 0.0) {
                    _uiState.update { it.copy(isSaving = false, errorMessage = "Aux heat rate must be a number of dollars per hour.") }
                    return@launch
                }
                storage.setGasAuxDollars(gas)
                repo.saveSettings(_uiState.value.cacheUrl, _uiState.value.resourceId)
                // Weather location is fixed to home (48154), so saving only refreshes it.
                weatherRepo.refresh(force = true)
                RefreshScheduler.ensure(getApplication())
                repo.refresh(force = true)
                WidgetUpdater.updateAll(getApplication())
                _uiState.update { it.copy(isSaving = false, saved = true) }
            } catch (error: Exception) {
                _uiState.update {
                    it.copy(
                        isSaving = false,
                        saved = false,
                        errorMessage = error.message ?: "Could not save settings."
                    )
                }
            }
        }
    }
}
