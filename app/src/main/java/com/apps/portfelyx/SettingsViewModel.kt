package com.apps.portfelyx

import android.app.Application
import androidx.datastore.preferences.core.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

class SettingsViewModel(application: Application) : AndroidViewModel(application) {

    private val dataStore = application.applicationContext.settingsDataStore

    private val currencyState = MutableStateFlow<String?>(null)
    val currency: StateFlow<String?> = currencyState

    private val favoriteIdsState = MutableStateFlow<Set<String>>(emptySet())
    val favoriteIds: StateFlow<Set<String>> = favoriteIdsState

    private var pendingCurrencyWrite: String? = null
    private var currencyWriteJob: Job? = null
    private var pendingFavoriteIdsWrite: Set<String>? = null
    private var favoriteWriteJob: Job? = null

    init {
        viewModelScope.launch {
            try {
                dataStore.data.collect { preferences ->
                    if (pendingCurrencyWrite == null) {
                        currencyState.value = normalizeCurrency(preferences[CURRENCY_KEY])
                    }
                    if (pendingFavoriteIdsWrite == null) {
                        favoriteIdsState.value = preferences[FAVORITE_COINS_KEY] ?: emptySet()
                    }
                }
            } catch (cancelledError: CancellationException) {
                throw cancelledError
            } catch (storageError: Exception) {
                if (currencyState.value == null) {
                    currencyState.value = DEFAULT_CURRENCY
                }
            }
        }
    }

    fun setCurrency(newCurrency: String) {
        val targetCurrency = normalizeCurrency(newCurrency)
        if (currencyState.value == targetCurrency && pendingCurrencyWrite == null) {
            return
        }

        currencyState.value = targetCurrency
        pendingCurrencyWrite = targetCurrency

        if (currencyWriteJob?.isActive == true) {
            return
        }

        currencyWriteJob = viewModelScope.launch {
            while (true) {
                val currencyToSave = pendingCurrencyWrite ?: break
                try {
                    dataStore.edit { preferences ->
                        preferences[CURRENCY_KEY] = currencyToSave
                    }
                } catch (cancelledError: CancellationException) {
                    throw cancelledError
                } catch (storageError: Exception) {
                    if (pendingCurrencyWrite == currencyToSave) {
                        pendingCurrencyWrite = null
                    }
                    break
                }

                if (pendingCurrencyWrite == currencyToSave) {
                    pendingCurrencyWrite = null
                    break
                }
            }
        }
    }

    fun toggleFavorite(coinId: String) {
        if (coinId.isEmpty()) {
            return
        }

        val updatedSet = HashSet<String>(favoriteIdsState.value)
        if (updatedSet.contains(coinId)) {
            updatedSet.remove(coinId)
        } else {
            updatedSet.add(coinId)
        }

        val nextFavorites: Set<String> = updatedSet
        favoriteIdsState.value = nextFavorites
        pendingFavoriteIdsWrite = nextFavorites

        if (favoriteWriteJob?.isActive == true) {
            return
        }

        favoriteWriteJob = viewModelScope.launch {
            while (true) {
                val favoritesToSave = pendingFavoriteIdsWrite ?: break
                try {
                    dataStore.edit { preferences ->
                        preferences[FAVORITE_COINS_KEY] = favoritesToSave
                    }
                } catch (cancelledError: CancellationException) {
                    throw cancelledError
                } catch (storageError: Exception) {
                    if (pendingFavoriteIdsWrite == favoritesToSave) {
                        pendingFavoriteIdsWrite = null
                    }
                    break
                }

                if (pendingFavoriteIdsWrite == favoritesToSave) {
                    pendingFavoriteIdsWrite = null
                    break
                }
            }
        }
    }
}
