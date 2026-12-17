package com.apps.portfelyx

import java.util.Locale

data class Coin(
    val id: String,
    val symbol: String,
    val name: String,
    val image: String,
    val current_price: Double,
    val price_change_percentage_24h: Double,
    val market_cap: Double,
    val total_volume: Double,
    val high_24h: Double,
    val low_24h: Double,
    val price_change_percentage_7d: Double? = null,
    val genesis_date: String = "",
    val hashing_algorithm: String = ""
)

fun coinIcon(coinId: String): Int {
    return when (coinId) {
        "ethereum" -> R.drawable.coin_ethereum
        "solana" -> R.drawable.coin_solana
        "cardano" -> R.drawable.coin_cardano
        "dogecoin" -> R.drawable.coin_dogecoin
        "tether" -> R.drawable.coin_tether
        else -> R.drawable.coin_bitcoin
    }
}

val currencySymbols = mapOf("usd" to "$", "eur" to "€", "uah" to "₴")

fun formatPrice(price: Double, currency: String): String {
    val normalizedCurrency = currency.trim().lowercase(Locale.US)
    val symbol = currencySymbols[normalizedCurrency] ?: "$"
    if (!price.isFinite()) {
        return "${symbol}0.00"
    }
    val safePrice = if (price == 0.0) {
        0.0
    } else {
        price
    }
    val rounded = if (safePrice >= 100.0 || safePrice <= -100.0) {
        String.format(Locale.US, "%.2f", safePrice)
    } else {
        String.format(Locale.US, "%.4f", safePrice)
    }
    return "$symbol$rounded"
}
