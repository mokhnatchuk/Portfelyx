package com.apps.portfelyx

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException
import retrofit2.HttpException
import java.io.IOException

data class CoinListUiState(
    val selectedFilter: String = "Всі",
    val searchQuery: String = "",
    val coins: List<Coin> = emptyList(),
    val isLoading: Boolean = false,
    val isRefreshing: Boolean = false,
    val errorMessage: String = "",
    val loadedCurrency: String = "",
    val loadedQuery: String = "",
    val favoriteCoins: List<Coin> = emptyList(),
    val loadedFavoritesCurrency: String = "",
    val isFavoritesLoading: Boolean = false,
    val favoritesErrorMessage: String = ""
)

class CoinListViewModel(
    private val api: CoinGeckoApi = coinGeckoApi,
    private val apiKey: String = BuildConfig.COINGECKO_API_KEY,
    private val workScope: CoroutineScope? = null
) : ViewModel() {
    constructor() : this(coinGeckoApi, BuildConfig.COINGECKO_API_KEY, null)

    private fun activeScope(): CoroutineScope {
        return workScope ?: viewModelScope
    }

    var uiState by mutableStateOf(CoinListUiState())
        private set

    private var searchJob: Job? = null
    private var catalogJob: Job? = null
    private var favoritesJob: Job? = null
    private var catalogRequestId: Int = 0
    private var favoritesRequestId: Int = 0
    private val savedCatalogByCurrency = HashMap<String, List<Coin>>()
    private val coinDetailsCache = HashMap<String, CoinDetailResponse>()
    private var loadedFavoriteIds: Set<String> = emptySet()

    private fun formatHttpErrorMessage(statusCode: Int): String {
        if (statusCode == 429) {
            return "Перевищено ліміт запитів CoinGecko (код 429). Зачекайте трохи і спробуйте ще раз."
        }
        return "Сервер повернув помилку (код $statusCode). Спробуйте пізніше."
    }

    private fun applyCachedDetails(coins: MutableList<Coin>) {
        for (coinIndex in 0 until coins.size) {
            val currentCoin = coins[coinIndex]
            val cachedDetail = coinDetailsCache[currentCoin.id]
            if (cachedDetail != null) {
                coins[coinIndex] = currentCoin.copy(
                    price_change_percentage_7d = cachedDetail.market_data?.price_change_percentage_7d,
                    genesis_date = cachedDetail.genesis_date ?: "",
                    hashing_algorithm = cachedDetail.hashing_algorithm ?: ""
                )
            }
        }
    }

    private fun findAllFavoritesInCatalog(favoriteIds: Set<String>, currency: String): List<Coin>? {
        val sourceCoins = savedCatalogByCurrency[currency]
            ?: if (uiState.loadedCurrency == currency && uiState.coins.isNotEmpty()) {
                uiState.coins
            } else {
                null
            }
        if (sourceCoins == null || sourceCoins.isEmpty()) {
            return null
        }

        val matchedCoins = ArrayList<Coin>(favoriteIds.size)
        val matchedIds = HashSet<String>(favoriteIds.size)
        for (coinItem in sourceCoins) {
            if (favoriteIds.contains(coinItem.id) && matchedIds.add(coinItem.id)) {
                matchedCoins.add(coinItem)
            }
        }

        for (requiredId in favoriteIds) {
            if (requiredId.isNotEmpty() && !matchedIds.contains(requiredId)) {
                return null
            }
        }
        return matchedCoins
    }

    fun hasCachedCatalog(currency: String): Boolean {
        val normalizedCurrency = normalizeCurrency(currency)
        val trimmedQuery = uiState.searchQuery.trim()
        if (uiState.loadedCurrency == normalizedCurrency &&
            uiState.loadedQuery == trimmedQuery &&
            uiState.errorMessage.isEmpty()
        ) {
            return true
        }
        if (trimmedQuery.isEmpty()) {
            val cachedCatalog = savedCatalogByCurrency[normalizedCurrency]
            return cachedCatalog != null && cachedCatalog.isNotEmpty()
        }
        return false
    }

    fun beginCurrencySwitch() {
        searchJob?.cancel()
        catalogJob?.cancel()
        catalogRequestId += 1
        uiState = uiState.copy(
            isLoading = true,
            isRefreshing = false,
            errorMessage = ""
        )
    }

    fun selectFilter(newFilter: String) {
        uiState = uiState.copy(selectedFilter = newFilter)
    }

    fun updateSearchQuery(newQuery: String, currency: String) {
        val normalizedCurrency = normalizeCurrency(currency)
        uiState = uiState.copy(searchQuery = newQuery)
        searchJob?.cancel()

        val trimmedQuery = newQuery.trim()
        if (trimmedQuery.isEmpty()) {
            val cachedCatalog = savedCatalogByCurrency[normalizedCurrency]
            if (cachedCatalog != null && cachedCatalog.isNotEmpty()) {
                catalogJob?.cancel()
                catalogRequestId += 1
                uiState = uiState.copy(
                    coins = cachedCatalog,
                    isLoading = false,
                    isRefreshing = false,
                    errorMessage = "",
                    loadedCurrency = normalizedCurrency,
                    loadedQuery = ""
                )
            } else {
                loadCoins(currency = normalizedCurrency, forceReload = true)
            }
            return
        }

        searchJob = activeScope().launch {
            delay(500)
            loadCoins(currency = normalizedCurrency, forceReload = true, cancelPendingSearch = false)
        }
    }

    fun clearSearch(currency: String) {
        updateSearchQuery("", currency)
    }

    fun refreshCoins(currency: String) {
        loadCoins(currency = currency, forceReload = true, isPullRefresh = true)
    }

    fun loadFavoriteCoins(
        favoriteIds: Set<String>,
        currency: String,
        forceReload: Boolean = false
    ) {
        val normalizedCurrency = normalizeCurrency(currency)

        if (favoriteIds.isEmpty()) {
            favoritesJob?.cancel()
            favoritesRequestId += 1
            loadedFavoriteIds = emptySet()
            uiState = uiState.copy(
                favoriteCoins = emptyList(),
                loadedFavoritesCurrency = normalizedCurrency,
                isFavoritesLoading = false,
                favoritesErrorMessage = ""
            )
            return
        }

        if (!forceReload &&
            uiState.loadedFavoritesCurrency == normalizedCurrency &&
            uiState.favoritesErrorMessage.isEmpty() &&
            uiState.favoriteCoins.isNotEmpty()
        ) {
            if (loadedFavoriteIds == favoriteIds) {
                favoritesJob?.cancel()
                favoritesRequestId += 1
                if (uiState.isFavoritesLoading) {
                    uiState = uiState.copy(isFavoritesLoading = false)
                }
                return
            }
            if (loadedFavoriteIds.containsAll(favoriteIds)) {
                favoritesJob?.cancel()
                favoritesRequestId += 1
                val remainingCoins = ArrayList<Coin>(favoriteIds.size)
                for (coinItem in uiState.favoriteCoins) {
                    if (favoriteIds.contains(coinItem.id)) {
                        remainingCoins.add(coinItem)
                    }
                }
                loadedFavoriteIds = HashSet<String>(favoriteIds)
                uiState = uiState.copy(
                    favoriteCoins = remainingCoins,
                    isFavoritesLoading = false,
                    favoritesErrorMessage = ""
                )
                return
            }
        }

        if (!forceReload) {
            val catalogMatches = findAllFavoritesInCatalog(favoriteIds, normalizedCurrency)
            if (catalogMatches != null) {
                favoritesJob?.cancel()
                favoritesRequestId += 1
                loadedFavoriteIds = HashSet<String>(favoriteIds)
                uiState = uiState.copy(
                    favoriteCoins = catalogMatches,
                    loadedFavoritesCurrency = normalizedCurrency,
                    isFavoritesLoading = false,
                    favoritesErrorMessage = ""
                )
                return
            }
        }

        favoritesJob?.cancel()
        favoritesRequestId += 1
        val activeRequestId = favoritesRequestId
        uiState = uiState.copy(isFavoritesLoading = true, favoritesErrorMessage = "")

        favoritesJob = activeScope().launch {
            try {
                val idsBuilder = StringBuilder()
                for (coinId in favoriteIds) {
                    if (coinId.isNotEmpty()) {
                        if (idsBuilder.isNotEmpty()) {
                            idsBuilder.append(",")
                        }
                        idsBuilder.append(coinId)
                    }
                }

                val idsString = idsBuilder.toString()
                val loadedFavorites = ArrayList<Coin>()

                if (idsString.isNotEmpty()) {
                    val responseList = api.getCoins(
                        apiKey = apiKey,
                        currency = normalizedCurrency,
                        ids = idsString
                    )
                    val seenCoinIds = HashSet<String>(responseList.size)
                    for (coinResponse in responseList) {
                        if (coinResponse.id.isNotEmpty() && seenCoinIds.add(coinResponse.id)) {
                            loadedFavorites.add(coinResponse.toCoin())
                        }
                    }
                    applyCachedDetails(loadedFavorites)
                }

                if (activeRequestId == favoritesRequestId) {
                    loadedFavoriteIds = HashSet<String>(favoriteIds)
                    uiState = uiState.copy(
                        favoriteCoins = loadedFavorites,
                        loadedFavoritesCurrency = normalizedCurrency,
                        isFavoritesLoading = false,
                        favoritesErrorMessage = ""
                    )
                }
            } catch (cancelledError: CancellationException) {
                throw cancelledError
            } catch (serializationError: SerializationException) {
                if (activeRequestId == favoritesRequestId) {
                    uiState = uiState.copy(
                        isFavoritesLoading = false,
                        favoritesErrorMessage = "Помилка читання даних: відповідь сервера має неправильний формат."
                    )
                }
            } catch (httpError: HttpException) {
                if (activeRequestId == favoritesRequestId) {
                    uiState = uiState.copy(
                        isFavoritesLoading = false,
                        favoritesErrorMessage = formatHttpErrorMessage(httpError.code())
                    )
                }
            } catch (networkError: IOException) {
                if (activeRequestId == favoritesRequestId) {
                    uiState = uiState.copy(
                        isFavoritesLoading = false,
                        favoritesErrorMessage = "Немає підключення до інтернету. Перевірте мережу."
                    )
                }
            } catch (unknownError: Exception) {
                if (activeRequestId == favoritesRequestId) {
                    uiState = uiState.copy(
                        isFavoritesLoading = false,
                        favoritesErrorMessage = "Сталася невідома помилка під час завантаження добірки."
                    )
                }
            }
        }
    }

    fun loadCoins(
        currency: String,
        forceReload: Boolean = false,
        isPullRefresh: Boolean = false,
        cancelPendingSearch: Boolean = true
    ) {
        val normalizedCurrency = normalizeCurrency(currency)
        val trimmedQuery = uiState.searchQuery.trim()

        if (!forceReload &&
            uiState.loadedCurrency == normalizedCurrency &&
            uiState.loadedQuery == trimmedQuery &&
            uiState.errorMessage.isEmpty()
        ) {
            if (cancelPendingSearch) {
                searchJob?.cancel()
            }
            catalogJob?.cancel()
            catalogRequestId += 1
            if (uiState.isLoading || uiState.isRefreshing) {
                uiState = uiState.copy(isLoading = false, isRefreshing = false)
            }
            return
        }

        if (!forceReload && trimmedQuery.isEmpty()) {
            val cachedCatalog = savedCatalogByCurrency[normalizedCurrency]
            if (cachedCatalog != null && cachedCatalog.isNotEmpty()) {
                if (cancelPendingSearch) {
                    searchJob?.cancel()
                }
                catalogJob?.cancel()
                catalogRequestId += 1
                uiState = uiState.copy(
                    coins = cachedCatalog,
                    isLoading = false,
                    isRefreshing = false,
                    errorMessage = "",
                    loadedCurrency = normalizedCurrency,
                    loadedQuery = ""
                )
                return
            }
        }

        if (cancelPendingSearch) {
            searchJob?.cancel()
        }
        catalogJob?.cancel()
        catalogRequestId += 1
        val activeRequestId = catalogRequestId

        if (isPullRefresh) {
            uiState = uiState.copy(isLoading = false, isRefreshing = true, errorMessage = "")
        } else {
            uiState = uiState.copy(isLoading = true, isRefreshing = false, errorMessage = "")
        }

        catalogJob = activeScope().launch {
            try {
                val loadedCoins = ArrayList<Coin>()

                if (trimmedQuery.isEmpty()) {
                    val responseList = api.getCoins(
                        apiKey = apiKey,
                        currency = normalizedCurrency
                    )
                    val seenCoinIds = HashSet<String>(responseList.size)

                    for (coinResponse in responseList) {
                        if (coinResponse.id.isNotEmpty() && seenCoinIds.add(coinResponse.id)) {
                            loadedCoins.add(coinResponse.toCoin())
                        }
                    }

                    applyCachedDetails(loadedCoins)

                    val maxDetailRequests = 4
                    var checkCount = loadedCoins.size
                    if (checkCount > maxDetailRequests) {
                        checkCount = maxDetailRequests
                    }

                    val missingDetailIndices = ArrayList<Int>(checkCount)
                    for (coinIndex in 0 until checkCount) {
                        val coinId = loadedCoins[coinIndex].id
                        if (!coinDetailsCache.containsKey(coinId)) {
                            missingDetailIndices.add(coinIndex)
                        }
                    }

                    if (missingDetailIndices.isNotEmpty()) {
                        coroutineScope {
                            val deferredDetails = ArrayList<Deferred<CoinDetailResponse?>>(missingDetailIndices.size)
                            for (listIndex in 0 until missingDetailIndices.size) {
                                val coinIndex = missingDetailIndices[listIndex]
                                val coinId = loadedCoins[coinIndex].id
                                val deferred = async {
                                    try {
                                        api.getCoinDetail(apiKey, coinId)
                                    } catch (cancelledError: CancellationException) {
                                        throw cancelledError
                                    } catch (detailError: Exception) {
                                        null
                                    }
                                }
                                deferredDetails.add(deferred)
                            }

                            for (listIndex in 0 until missingDetailIndices.size) {
                                val detail = deferredDetails[listIndex].await()
                                if (detail != null) {
                                    val coinIndex = missingDetailIndices[listIndex]
                                    val currentCoin = loadedCoins[coinIndex]
                                    coinDetailsCache[currentCoin.id] = detail
                                    loadedCoins[coinIndex] = currentCoin.copy(
                                        price_change_percentage_7d = detail.market_data?.price_change_percentage_7d,
                                        genesis_date = detail.genesis_date ?: "",
                                        hashing_algorithm = detail.hashing_algorithm ?: ""
                                    )
                                }
                            }
                        }
                    }

                    if (activeRequestId == catalogRequestId) {
                        savedCatalogByCurrency[normalizedCurrency] = loadedCoins
                    }
                } else {
                    val searchResponse = api.searchCoins(
                        apiKey = apiKey,
                        query = trimmedQuery
                    )
                    val searchItems = searchResponse.coins
                    var maxSearchCount = searchItems.size
                    if (maxSearchCount > 20) {
                        maxSearchCount = 20
                    }

                    if (maxSearchCount > 0) {
                        val idsBuilder = StringBuilder()
                        for (searchIndex in 0 until maxSearchCount) {
                            val coinId = searchItems[searchIndex].id
                            if (coinId.isNotEmpty()) {
                                if (idsBuilder.isNotEmpty()) {
                                    idsBuilder.append(",")
                                }
                                idsBuilder.append(coinId)
                            }
                        }

                        val idsString = idsBuilder.toString()
                        if (idsString.isNotEmpty()) {
                            val responseList = api.getCoins(
                                apiKey = apiKey,
                                currency = normalizedCurrency,
                                ids = idsString
                            )
                            val seenCoinIds = HashSet<String>(responseList.size)
                            for (coinResponse in responseList) {
                                if (coinResponse.id.isNotEmpty() && seenCoinIds.add(coinResponse.id)) {
                                    loadedCoins.add(coinResponse.toCoin())
                                }
                            }
                            applyCachedDetails(loadedCoins)
                        }
                    }
                }

                if (activeRequestId == catalogRequestId) {
                    uiState = uiState.copy(
                        coins = loadedCoins,
                        isLoading = false,
                        isRefreshing = false,
                        errorMessage = "",
                        loadedCurrency = normalizedCurrency,
                        loadedQuery = trimmedQuery
                    )
                }
            } catch (cancelledError: CancellationException) {
                throw cancelledError
            } catch (serializationError: SerializationException) {
                if (activeRequestId == catalogRequestId) {
                    uiState = uiState.copy(
                        isLoading = false,
                        isRefreshing = false,
                        errorMessage = "Помилка читання даних: відповідь сервера має неправильний формат."
                    )
                }
            } catch (httpError: HttpException) {
                if (activeRequestId == catalogRequestId) {
                    uiState = uiState.copy(
                        isLoading = false,
                        isRefreshing = false,
                        errorMessage = formatHttpErrorMessage(httpError.code())
                    )
                }
            } catch (networkError: IOException) {
                if (activeRequestId == catalogRequestId) {
                    uiState = uiState.copy(
                        isLoading = false,
                        isRefreshing = false,
                        errorMessage = "Немає підключення до інтернету. Перевірте мережу."
                    )
                }
            } catch (unknownError: Exception) {
                if (activeRequestId == catalogRequestId) {
                    uiState = uiState.copy(
                        isLoading = false,
                        isRefreshing = false,
                        errorMessage = "Сталася невідома помилка під час завантаження."
                    )
                }
            }
        }
    }
}
