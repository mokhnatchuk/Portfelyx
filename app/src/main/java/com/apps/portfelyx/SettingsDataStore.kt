package com.apps.portfelyx

import android.content.Context
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.util.Locale

val Context.settingsDataStore by preferencesDataStore(
    name = "settings",
    corruptionHandler = ReplaceFileCorruptionHandler(
        produceNewData = { emptyPreferences() }
    )
)
val CURRENCY_KEY = stringPreferencesKey("currency")
val FAVORITE_COINS_KEY = stringSetPreferencesKey("favorite_coins")

const val DEFAULT_CURRENCY = "usd"

fun normalizeCurrency(rawCurrency: String?): String {
    if (rawCurrency == null) {
        return DEFAULT_CURRENCY
    }
    val normalized = rawCurrency.trim().lowercase(Locale.US)
    return when (normalized) {
        "usd", "eur", "uah" -> normalized
        else -> DEFAULT_CURRENCY
    }
}