package com.apps.portfelyx

import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import java.io.File
import java.util.Locale

private class FakeCoinGeckoApi : CoinGeckoApi {
    var marketsCallCount: Int = 0
    var detailCallCount: Int = 0
    var failCurrencyWithCode: Pair<String, Int>? = null
    var pendingCurrencyGate: Pair<String, CompletableDeferred<Unit>>? = null

    override suspend fun getCoins(
        apiKey: String,
        currency: String,
        ids: String?,
        perPage: Int,
        page: Int
    ): List<CoinResponse> {
        marketsCallCount += 1

        val gate = pendingCurrencyGate
        if (gate != null && gate.first == currency) {
            gate.second.await()
        }

        val failure = failCurrencyWithCode
        if (failure != null && failure.first == currency) {
            val errorBody = "rate limit".toResponseBody("text/plain".toMediaType())
            val errorResponse = Response.error<List<CoinResponse>>(failure.second, errorBody)
            throw HttpException(errorResponse)
        }

        val btcPrice = when (currency) {
            "eur" -> 85000.50
            "uah" -> 3800000.25
            else -> 92000.00
        }
        val ethPrice = when (currency) {
            "eur" -> 2900.10
            "uah" -> 130000.00
            else -> 3200.00
        }

        val allCoins = listOf(
            CoinResponse(
                id = "bitcoin",
                symbol = "btc",
                name = "Bitcoin",
                image = "https://example.com/btc.png",
                current_price = btcPrice,
                price_change_percentage_24h = 2.5,
                market_cap = btcPrice * 19_000_000.0,
                total_volume = btcPrice * 500_000.0,
                high_24h = btcPrice * 1.02,
                low_24h = btcPrice * 0.98
            ),
            CoinResponse(
                id = "ethereum",
                symbol = "eth",
                name = "Ethereum",
                image = "https://example.com/eth.png",
                current_price = ethPrice,
                price_change_percentage_24h = -1.25,
                market_cap = ethPrice * 120_000_000.0,
                total_volume = ethPrice * 1_000_000.0,
                high_24h = ethPrice * 1.03,
                low_24h = ethPrice * 0.97
            )
        )

        if (ids == null) {
            return allCoins
        }

        val requestedIds = ids.split(",")
        val filtered = ArrayList<CoinResponse>(requestedIds.size)
        for (coinItem in allCoins) {
            if (requestedIds.contains(coinItem.id)) {
                filtered.add(coinItem)
            }
        }
        return filtered
    }

    override suspend fun searchCoins(apiKey: String, query: String): CoinSearchResponse {
        return CoinSearchResponse(coins = listOf(SearchCoinItem(id = "bitcoin")))
    }

    override suspend fun getCoinDetail(
        apiKey: String,
        coinId: String,
        localization: Boolean,
        tickers: Boolean,
        communityData: Boolean,
        developerData: Boolean
    ): CoinDetailResponse {
        detailCallCount += 1
        return CoinDetailResponse(
            id = coinId,
            genesis_date = "2009-01-03",
            hashing_algorithm = "SHA-256",
            market_data = MarketDataResponse(price_change_percentage_7d = 4.2)
        )
    }
}

class CurrencySwitchingTest {

    @Test
    fun formatPriceAndPercentageAreStableAcrossCurrenciesAndLocales() {
        val originalLocale = Locale.getDefault()
        val testLocales = listOf(
            Locale.US,
            Locale.forLanguageTag("uk-UA"),
            Locale.forLanguageTag("ar-EG")
        )
        try {
            for (locale in testLocales) {
                Locale.setDefault(locale)

                assertEquals("$92000.00", formatPrice(92000.0, "usd"))
                assertEquals("€85000.50", formatPrice(85000.5, "eur"))
                assertEquals("₴3800000.25", formatPrice(3800000.25, "uah"))
                assertEquals("₴0.4567", formatPrice(0.4567, "UAH"))
                assertEquals("$0.0000", formatPrice(-0.0, "usd"))
                assertEquals("€0.00", formatPrice(Double.NaN, "eur"))
                assertEquals("₴0.00", formatPrice(Double.POSITIVE_INFINITY, "uah"))
                assertEquals("$0.00", formatPrice(Double.NEGATIVE_INFINITY, "usd"))

                assertEquals("+2.50%", formatChangePercentage(2.5))
                assertEquals("-1.25%", formatChangePercentage(-1.25))
                assertEquals("+0.00%", formatChangePercentage(-0.0))
                assertEquals("0.00%", formatChangePercentage(Double.NaN))
                assertEquals("0.00%", formatChangePercentage(Double.POSITIVE_INFINITY))
            }
        } finally {
            Locale.setDefault(originalLocale)
        }
    }

    @Test
    fun normalizeCurrencyHandlesValidAndInvalidInputs() {
        assertEquals("usd", normalizeCurrency(null))
        assertEquals("usd", normalizeCurrency(""))
        assertEquals("usd", normalizeCurrency("gbp"))
        assertEquals("usd", normalizeCurrency(" USD "))
        assertEquals("eur", normalizeCurrency("EUR"))
        assertEquals("uah", normalizeCurrency(" uah "))
    }

    @Test
    fun dataStorePersistsCurrencySwitchesFromFreshInstallAndRecoversFromCorruption() = runBlocking {
        val tempDirectory = File.createTempFile("portfelyx_datastore_test", "")
        tempDirectory.delete()
        tempDirectory.mkdirs()
        val storeFile = File(tempDirectory, "settings.preferences_pb")
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

        try {
            val dataStore = PreferenceDataStoreFactory.create(
                corruptionHandler = ReplaceFileCorruptionHandler(
                    produceNewData = { emptyPreferences() }
                ),
                scope = scope,
                produceFile = { storeFile }
            )

            assertEquals("usd", normalizeCurrency(dataStore.data.first()[CURRENCY_KEY]))

            val targetCurrencies = listOf("eur", "uah", "usd", "eur")
            for (targetCurrency in targetCurrencies) {
                dataStore.edit { preferences ->
                    preferences[CURRENCY_KEY] = targetCurrency
                }
                val savedCurrency = normalizeCurrency(dataStore.data.first()[CURRENCY_KEY])
                assertEquals(targetCurrency, savedCurrency)
            }

            assertTrue(storeFile.exists())
        } finally {
            scope.cancel()
            storeFile.delete()
            tempDirectory.delete()
        }

        val corruptDirectory = File.createTempFile("portfelyx_corrupt_test", "")
        corruptDirectory.delete()
        corruptDirectory.mkdirs()
        val corruptFile = File(corruptDirectory, "settings.preferences_pb")
        corruptFile.writeBytes(byteArrayOf(0x0A, 0x7F, 0x01, 0x02))
        val corruptScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

        try {
            val recoveredStore = PreferenceDataStoreFactory.create(
                corruptionHandler = ReplaceFileCorruptionHandler(
                    produceNewData = { emptyPreferences() }
                ),
                scope = corruptScope,
                produceFile = { corruptFile }
            )

            assertEquals("usd", normalizeCurrency(recoveredStore.data.first()[CURRENCY_KEY]))

            recoveredStore.edit { preferences ->
                preferences[CURRENCY_KEY] = "uah"
            }
            assertEquals("uah", normalizeCurrency(recoveredStore.data.first()[CURRENCY_KEY]))
        } finally {
            corruptScope.cancel()
            corruptFile.delete()
            corruptDirectory.delete()
        }
    }

    @Test
    fun catalogSwitchesBetweenUsdEurUahWithoutRefetchingDetails() {
        val fakeApi = FakeCoinGeckoApi()
        val testScope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        val viewModel = CoinListViewModel(api = fakeApi, apiKey = "test-key", workScope = testScope)

        try {
            viewModel.loadCoins("usd", forceReload = false)
            assertEquals("usd", viewModel.uiState.loadedCurrency)
            assertFalse(viewModel.uiState.isLoading)
            assertEquals("", viewModel.uiState.errorMessage)
            assertEquals(92000.0, viewModel.uiState.coins[0].current_price, 0.001)
            assertEquals(1, fakeApi.marketsCallCount)
            assertEquals(2, fakeApi.detailCallCount)

            viewModel.loadCoins("eur", forceReload = false)
            assertEquals("eur", viewModel.uiState.loadedCurrency)
            assertFalse(viewModel.uiState.isLoading)
            assertEquals(85000.5, viewModel.uiState.coins[0].current_price, 0.001)
            assertEquals("SHA-256", viewModel.uiState.coins[0].hashing_algorithm)
            assertEquals(2, fakeApi.marketsCallCount)
            assertEquals(2, fakeApi.detailCallCount)

            viewModel.loadCoins("uah", forceReload = false)
            assertEquals("uah", viewModel.uiState.loadedCurrency)
            assertFalse(viewModel.uiState.isLoading)
            assertEquals(3800000.25, viewModel.uiState.coins[0].current_price, 0.001)
            assertEquals("2009-01-03", viewModel.uiState.coins[0].genesis_date)
            assertEquals(3, fakeApi.marketsCallCount)
            assertEquals(2, fakeApi.detailCallCount)

            viewModel.loadCoins("usd", forceReload = false)
            assertEquals("usd", viewModel.uiState.loadedCurrency)
            assertEquals(92000.0, viewModel.uiState.coins[0].current_price, 0.001)
            assertEquals(3, fakeApi.marketsCallCount)
        } finally {
            testScope.cancel()
        }
    }

    @Test
    fun rapidRevertDuringInFlightCurrencySwitchNeverHangsOnLoading() {
        val fakeApi = FakeCoinGeckoApi()
        val testScope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        val viewModel = CoinListViewModel(api = fakeApi, apiKey = "test-key", workScope = testScope)

        try {
            viewModel.loadCoins("usd", forceReload = false)
            assertEquals("usd", viewModel.uiState.loadedCurrency)

            val eurGate = CompletableDeferred<Unit>()
            fakeApi.pendingCurrencyGate = Pair("eur", eurGate)

            viewModel.loadCoins("eur", forceReload = false)
            assertTrue(viewModel.uiState.isLoading)
            assertEquals("usd", viewModel.uiState.loadedCurrency)

            // Revert back to USD while EUR request is still in-flight
            viewModel.loadCoins("usd", forceReload = false)
            assertFalse(viewModel.uiState.isLoading)
            assertEquals("usd", viewModel.uiState.loadedCurrency)
            assertEquals("", viewModel.uiState.errorMessage)

            // Even after the slow EUR gate releases, cancelled EUR request must not overwrite USD
            eurGate.complete(Unit)
            assertFalse(viewModel.uiState.isLoading)
            assertEquals("usd", viewModel.uiState.loadedCurrency)
            assertEquals(92000.0, viewModel.uiState.coins[0].current_price, 0.001)
        } finally {
            testScope.cancel()
        }
    }

    @Test
    fun http429OnCurrencySwitchShowsClearErrorAndAllowsRetryOrRevert() {
        val fakeApi = FakeCoinGeckoApi()
        val testScope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        val viewModel = CoinListViewModel(api = fakeApi, apiKey = "test-key", workScope = testScope)

        try {
            viewModel.loadCoins("usd", forceReload = false)
            assertEquals("usd", viewModel.uiState.loadedCurrency)

            fakeApi.failCurrencyWithCode = Pair("eur", 429)
            viewModel.loadCoins("eur", forceReload = false)

            assertFalse(viewModel.uiState.isLoading)
            assertFalse(viewModel.uiState.isRefreshing)
            assertTrue(viewModel.uiState.errorMessage.contains("429"))

            // Reverting back to USD restores cached catalog and clears error
            viewModel.loadCoins("usd", forceReload = false)
            assertFalse(viewModel.uiState.isLoading)
            assertEquals("usd", viewModel.uiState.loadedCurrency)
            assertEquals("", viewModel.uiState.errorMessage)

            // Retrying EUR once rate limit clears succeeds cleanly
            fakeApi.failCurrencyWithCode = null
            viewModel.loadCoins("eur", forceReload = true)
            assertFalse(viewModel.uiState.isLoading)
            assertEquals("eur", viewModel.uiState.loadedCurrency)
            assertEquals("", viewModel.uiState.errorMessage)
            assertEquals(85000.5, viewModel.uiState.coins[0].current_price, 0.001)
        } finally {
            testScope.cancel()
        }
    }

    @Test
    fun favoritesReuseLoadedCatalogAndHandleRevertAnd429() {
        val fakeApi = FakeCoinGeckoApi()
        val testScope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        val viewModel = CoinListViewModel(api = fakeApi, apiKey = "test-key", workScope = testScope)

        try {
            val favoriteSet = setOf("bitcoin")
            viewModel.loadCoins("usd", forceReload = false)
            val callsAfterUsdCatalog = fakeApi.marketsCallCount

            viewModel.loadFavoriteCoins(favoriteSet, "usd", forceReload = false)
            assertEquals("usd", viewModel.uiState.loadedFavoritesCurrency)
            assertFalse(viewModel.uiState.isFavoritesLoading)
            assertEquals(1, viewModel.uiState.favoriteCoins.size)
            assertEquals(callsAfterUsdCatalog, fakeApi.marketsCallCount)

            val eurGate = CompletableDeferred<Unit>()
            fakeApi.pendingCurrencyGate = Pair("eur", eurGate)
            viewModel.loadFavoriteCoins(favoriteSet, "eur", forceReload = false)
            assertTrue(viewModel.uiState.isFavoritesLoading)

            // Revert back to USD while EUR favorites request is in-flight
            viewModel.loadFavoriteCoins(favoriteSet, "usd", forceReload = false)
            assertFalse(viewModel.uiState.isFavoritesLoading)
            assertEquals("usd", viewModel.uiState.loadedFavoritesCurrency)
            eurGate.complete(Unit)
            assertEquals("usd", viewModel.uiState.loadedFavoritesCurrency)

            // HTTP 429 on UAH favorites produces clear error and does not hang
            fakeApi.pendingCurrencyGate = null
            fakeApi.failCurrencyWithCode = Pair("uah", 429)
            viewModel.loadFavoriteCoins(favoriteSet, "uah", forceReload = false)
            assertFalse(viewModel.uiState.isFavoritesLoading)
            assertTrue(viewModel.uiState.favoritesErrorMessage.contains("429"))

            // Recovery on retry for UAH
            fakeApi.failCurrencyWithCode = null
            viewModel.loadFavoriteCoins(favoriteSet, "uah", forceReload = true)
            assertFalse(viewModel.uiState.isFavoritesLoading)
            assertEquals("", viewModel.uiState.favoritesErrorMessage)
            assertEquals("uah", viewModel.uiState.loadedFavoritesCurrency)
            assertEquals(3800000.25, viewModel.uiState.favoriteCoins[0].current_price, 0.001)
        } finally {
            testScope.cancel()
        }
    }
}
