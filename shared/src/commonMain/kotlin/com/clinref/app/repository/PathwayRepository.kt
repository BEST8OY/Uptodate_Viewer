package com.clinref.app.repository

import com.clinref.app.data.pathways.PathwayDao
import com.clinref.app.domain.pathways.PathwayDocument
import com.clinref.app.domain.pathways.PathwayLinkResolver
import com.clinref.app.domain.pathways.PathwaySummaryItem
import com.clinref.app.domain.pathways.PathwayTocSpecialty
import com.clinref.app.domain.pathways.normalizePathwayId
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class PathwayRepository(
    private val pathwayDao: PathwayDao,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    private val cacheLock = Any()
    private val documentCache = LinkedHashMap<String, PathwayDocument>()
    private var cachedPathwayIds: Set<String>? = null

    companion object {
        private const val MAX_CACHE_SIZE = 16
    }

    suspend fun isAvailable(): Boolean = withContext(ioDispatcher) {
        pathwayDao.isAvailable()
    }

    fun clearCache() {
        synchronized(cacheLock) {
            documentCache.clear()
            cachedPathwayIds = null
        }
    }

    suspend fun getTocSpecialties(): List<PathwayTocSpecialty> = withContext(ioDispatcher) {
        pathwayDao.getTocSpecialties()
    }

    suspend fun getCanonicalPathways(): List<PathwaySummaryItem> = withContext(ioDispatcher) {
        pathwayDao.getCanonicalPathways()
    }

    suspend fun searchPathways(query: String): List<PathwaySummaryItem> = withContext(ioDispatcher) {
        pathwayDao.searchPathways(query)
    }

    suspend fun getPathwayDocument(pathwayId: String): PathwayDocument? = withContext(ioDispatcher) {
        val key = normalizePathwayId(pathwayId)
        synchronized(cacheLock) {
            documentCache.remove(key)?.let { hit ->
                documentCache[key] = hit // promote to MRU for true LRU eviction
                return@withContext hit
            }
        }
        val parsed = pathwayDao.getPathwayDocument(key) ?: return@withContext null
        val canonicalKey = normalizePathwayId(parsed.id).ifEmpty { key }
        synchronized(cacheLock) {
            while (documentCache.size >= MAX_CACHE_SIZE) {
                val oldest = documentCache.entries.firstOrNull()?.key ?: break
                documentCache.remove(oldest)
            }
            documentCache[canonicalKey] = parsed
        }
        parsed
    }

    suspend fun getAvailablePathwayIds(): Set<String> = withContext(ioDispatcher) {
        synchronized(cacheLock) {
            cachedPathwayIds?.let { return@withContext it }
            val ids = pathwayDao.getAvailablePathwayIds()
            cachedPathwayIds = ids
            ids
        }
    }

    fun createLinkResolver(availablePathwayIds: Set<String>): PathwayLinkResolver = PathwayLinkResolver(
        hasTopic = pathwayDao::hasTopicAsset,
        hasGraphic = pathwayDao::hasGraphicAsset,
        hasPathway = { id -> id in availablePathwayIds }
    )
}
