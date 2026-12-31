package com.nuvio.tv.data.repository

import android.content.Context
import android.util.Log
import com.nuvio.tv.R
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.network.safeApiCall
import com.nuvio.tv.core.poster.withCustomPosterUrls
import com.nuvio.tv.data.mapper.toDomainOrNull
import com.nuvio.tv.data.mediaserver.ServerCatalog
import com.nuvio.tv.data.mediaserver.messageRes
import com.nuvio.tv.data.mediaserver.serverFailure
import com.nuvio.tv.data.local.LayoutPreferenceDataStore
import com.nuvio.tv.data.remote.api.AddonApi
import com.nuvio.tv.domain.model.CatalogRow
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.SportsAddon
import com.nuvio.tv.domain.model.SportsBridge
import com.nuvio.tv.domain.repository.CatalogRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import java.net.URLEncoder
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class CatalogRepositoryImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val api: AddonApi,
    private val layoutPreferenceDataStore: LayoutPreferenceDataStore,
    private val serverCatalog: ServerCatalog
) : CatalogRepository {
    companion object {
        private const val TAG = "CatalogRepository"
    }

    override fun getCatalog(
        addonBaseUrl: String,
        addonId: String,
        addonName: String,
        catalogId: String,
        catalogName: String,
        type: String,
        skip: Int,
        skipStep: Int,
        extraArgs: Map<String, String>,
        supportsSkip: Boolean,
        posterScreen: com.nuvio.tv.core.poster.CustomPosterScreen
    ): Flow<NetworkResult<CatalogRow>> = flow {
        emit(NetworkResult.Loading)

        if (ServerCatalog.isServerAddon(addonBaseUrl)) {
            val row = try {
                serverCatalog.catalog(addonBaseUrl, addonId, addonName, catalogId, catalogName, type, skip, extraArgs)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                emit(NetworkResult.Error(context.getString(error.serverFailure().messageRes())))
                return@flow
            }
            emit(NetworkResult.Success(row))
            return@flow
        }

        if (isMergedSportsCatalog(addonBaseUrl, catalogId, extraArgs)) {
            val result = sportsCatalog(addonBaseUrl, type, catalogId, skip, extraArgs)
            if (result == null) {
                emit(NetworkResult.Error(context.getString(R.string.sports_error_unavailable)))
                return@flow
            }
            val (items, step) = result
            emit(
                NetworkResult.Success(
                    CatalogRow(
                        addonId = addonId,
                        addonName = addonName,
                        addonBaseUrl = addonBaseUrl,
                        catalogId = catalogId,
                        catalogName = catalogName,
                        type = ContentType.fromString(type),
                        rawType = type,
                        items = items,
                        isLoading = false,
                        hasMore = supportsSkip && step > 0,
                        currentPage = if (skipStep > 0) skip / skipStep else 0,
                        supportsSkip = supportsSkip,
                        skipStep = skipStep,
                        nextSkip = if (supportsSkip) skip + step else skip,
                        extraArgs = extraArgs
                    )
                )
            )
            return@flow
        }

        val url = buildCatalogUrl(addonBaseUrl, type, catalogId, skip, extraArgs)
        Log.d(
            TAG,
            "Fetching catalog addonId=$addonId addonName=$addonName type=$type catalogId=$catalogId skip=$skip skipStep=$skipStep supportsSkip=$supportsSkip url=$url"
        )

        when (val result = safeApiCall(context) { api.getCatalog(url) }) {
            is NetworkResult.Success -> {
                val rawItemCount = result.data.metas.size
                val posterPattern = layoutPreferenceDataStore.customPosterUrlPattern
                    .let { flow -> flow.first() }
                val enabledScreens = layoutPreferenceDataStore.customPosterEnabledScreens.first()

                val items = result.data.metas
                    .mapNotNull { it?.toDomainOrNull(type, addonBaseUrl) }
                    .distinctBy { it.id }
                    .withCustomPosterUrls(
                        com.nuvio.tv.core.poster.patternForScreen(posterPattern, posterScreen, enabledScreens)
                    )
                Log.d(
                    TAG,
                    "Catalog fetch success addonId=$addonId type=$type catalogId=$catalogId items=${items.size}"
                )

                val catalogRow = CatalogRow(
                    addonId = addonId,
                    addonName = addonName,
                    addonBaseUrl = addonBaseUrl,
                    catalogId = catalogId,
                    catalogName = catalogName,
                    type = ContentType.fromString(type),
                    rawType = type,
                    items = items,
                    isLoading = false,
                    hasMore = supportsSkip && rawItemCount > 0,
                    currentPage = if (skipStep > 0) skip / skipStep else 0,
                    supportsSkip = supportsSkip,
                    skipStep = skipStep,
                    nextSkip = if (supportsSkip && rawItemCount > 0) skip + rawItemCount else skip,
                    extraArgs = extraArgs
                )
                emit(NetworkResult.Success(catalogRow))
            }
            is NetworkResult.Error -> {
                Log.w(
                    TAG,
                    "Catalog fetch failed addonId=$addonId type=$type catalogId=$catalogId code=${result.code} message=${result.message} url=$url"
                )
                emit(result)
            }
            NetworkResult.Loading -> { /* Already emitted */ }
        }
    }

    /** The main sports add-on's rows that the bridge add-on also contributes to. */
    private fun isMergedSportsCatalog(baseUrl: String, catalogId: String, extraArgs: Map<String, String>): Boolean =
        SportsAddon.BRIDGE_BASE_URL != null && "genre" !in extraArgs &&
            SportsAddon.isSportsAddonUrl(baseUrl) && !SportsAddon.isBridgeUrl(baseUrl) &&
            SportsBridge.sourcesFor(catalogId).isNotEmpty()

    /** Both add-ons' items and how far to advance `skip`; null only when nothing answered. */
    private suspend fun sportsCatalog(
        baseUrl: String,
        type: String,
        catalogId: String,
        skip: Int,
        extraArgs: Map<String, String>
    ): Pair<List<MetaPreview>, Int>? = coroutineScope {
        val bridgeBase = SportsAddon.BRIDGE_BASE_URL ?: return@coroutineScope null
        val isChannels = catalogId == SportsAddon.CATALOG_NETWORKS
        val search = extraArgs["search"]

        val main = async { fetchPreviews(buildCatalogUrl(baseUrl, type, catalogId, skip, extraArgs), type, baseUrl) }
        // Only channels are paged; events and highlights all belong to the first page.
        val bridge = if (skip == 0 || isChannels) {
            SportsBridge.sourcesFor(catalogId).map { source ->
                async {
                    val args = if (search == null) emptyMap() else mapOf("search" to search)
                    val url = buildCatalogUrl(bridgeBase, SportsBridge.CATALOG_TYPE, source, 0, args)
                    val maxAge = if (isChannels) SportsBridge.CHANNEL_CACHE_MS else SportsBridge.EVENT_CACHE_MS
                    cachedPreviews(url, SportsBridge.CATALOG_TYPE, bridgeBase, maxAge)
                }
            }
        } else {
            emptyList()
        }

        val mainItems = main.await()
        val bridgeResults = bridge.awaitAll()
        if (mainItems == null && bridgeResults.all { it == null }) return@coroutineScope null

        val all = SportsBridge.arrange(catalogId, bridgeResults.flatMap { it.orEmpty() })
        val bridgeItems = if (isChannels) {
            all.drop(skip).take(if (search == null) SportsBridge.CHANNEL_PAGE_SIZE else SportsBridge.CHANNEL_PAGE_SIZE * 2)
        } else {
            all
        }
        val items = SportsBridge.interleave(mainItems.orEmpty(), bridgeItems).distinctBy { it.id }
        items to maxOf(mainItems?.size ?: 0, bridgeItems.size)
    }

    private suspend fun fetchPreviews(url: String, type: String, baseUrl: String): List<MetaPreview>? =
        when (val result = safeApiCall(context) { api.getCatalog(url) }) {
            is NetworkResult.Success -> result.data.metas.mapNotNull { it?.toDomainOrNull(type, baseUrl) }
            else -> null
        }

    private val bridgeCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<MetaPreview>>>()

    private suspend fun cachedPreviews(url: String, type: String, baseUrl: String, maxAgeMs: Long): List<MetaPreview>? {
        val cached = bridgeCache[url]
        if (cached != null && System.currentTimeMillis() - cached.first < maxAgeMs) return cached.second
        val fresh = fetchPreviews(url, type, baseUrl) ?: return cached?.second
        bridgeCache[url] = System.currentTimeMillis() to fresh
        return fresh
    }

    private fun buildCatalogUrl(
        baseUrl: String,
        type: String,
        catalogId: String,
        skip: Int,
        extraArgs: Map<String, String>
    ): String {
        val trimmedBase = baseUrl.trimEnd('/')
        val queryStart = trimmedBase.indexOf('?')
        val basePath = if (queryStart >= 0) trimmedBase.substring(0, queryStart).trimEnd('/') else trimmedBase
        val baseQuery = if (queryStart >= 0) trimmedBase.substring(queryStart) else ""

        val catalogPath = if (extraArgs.isEmpty()) {
            if (skip > 0) {
                "$basePath/catalog/$type/$catalogId/skip=$skip.json"
            } else {
                "$basePath/catalog/$type/$catalogId.json"
            }
        } else {
            val allArgs = LinkedHashMap<String, String>()
            allArgs.putAll(extraArgs)

            if (!allArgs.containsKey("skip") && skip > 0) {
                allArgs["skip"] = skip.toString()
            }

            val encodedArgs = allArgs.entries.joinToString("&") { (key, value) ->
                "${encodeArg(key)}=${encodeArg(value)}"
            }

            "$basePath/catalog/$type/$catalogId/$encodedArgs.json"
        }

        return catalogPath + baseQuery
    }

    private fun encodeArg(value: String): String {
        return URLEncoder.encode(value, "UTF-8").replace("+", "%20")
    }
}
