package com.clinref.app.data

import androidx.sqlite.SQLiteConnection
import com.clinref.app.domain.embeddings.EmbeddingPackStatus
import com.clinref.app.domain.embeddings.IntentScores
import com.clinref.app.domain.embeddings.VectorHit
import com.clinref.app.domain.embeddings.VectorMath
import com.clinref.shared.db.useQuery
import com.clinref.shared.db.useQueryFirstOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Raw SQLite DAO for the optional `clinref_embeddings.db` vector index (schema v1).
 *
 * Memory layout & design:
 * - **Tier 1** (`topic_embeddings` 256-d + `kind IN (2, 3)` tables/calculators 768-d
 *   + `intent_prototypes` 768-d) is loaded lazily into compact flat packed `ByteArray`
 *   int8 matrices (~15 MB total RAM for the full 22.5k-topic / 10.5k-doc corpus).
 * - **Tier 2** (`kind = 1` sections, ~457k chunks at 256-d) stays on disk and is
 *   queried scoped by `entity_id` via `PRIMARY KEY (kind, entity_id, section_id, chunk_idx)` (< 2 ms).
 * - **UI-only media** (`kind = 4` `graphic_algorithm`, ~2.6k chunks at 256-d, ~0.66 MB)
 *   is lazily loaded only when [searchUiMedia] is invoked — never exposed to AI tools.
 *
 * Fails open cleanly whenever `clinref_embeddings.db` is missing, corrupt, or has an
 * incompatible schema version or FTS document count.
 */
class EmbeddingDao(
    private val dbManager: DatabaseManager
) {
    private val lock = Any()
    private val json = Json { ignoreUnknownKeys = true }

    private var cachedStatus: EmbeddingPackStatus? = null
    private var cachedMeta: Map<String, String> = emptyMap()
    private var tier1: Tier1Index? = null
    private var uiMedia: PackedDocMatrix? = null

    companion object {
        const val SUPPORTED_SCHEMA_VERSION = 1
        const val KIND_SECTION = 1
        const val KIND_TABLE = 2
        const val KIND_CALC = 3
        const val KIND_MEDIA_UI_ONLY = 4
    }

    fun isAvailable(): Boolean = dbManager.hasEmbeddingsDb()

    fun getStatus(): EmbeddingPackStatus = synchronized(lock) {
        cachedStatus?.let { return@synchronized it }
        val db = dbManager.getEmbeddingsDbOrNull() ?: run {
            return@synchronized EmbeddingPackStatus.UNAVAILABLE
        }
        val status = inspectDatabase(db)
        cachedStatus = status
        return@synchronized status
    }

    fun getQueryPrefixOverride(metaKey: String): String? = synchronized(lock) {
        if (cachedMeta.isEmpty()) getStatus()
        val raw = cachedMeta["query_task_prefixes"] ?: return@synchronized null
        return try {
            json.parseToJsonElement(raw).jsonObject[metaKey]?.jsonPrimitive?.content
        } catch (_: Exception) {
            null
        }
    }

    /** Clears all cached matrices and status (call after replacing/deleting the index). */
    fun clearCache() = synchronized(lock) {
        cachedStatus = null
        cachedMeta = emptyMap()
        tier1 = null
        uiMedia = null
    }

    /** Compute cosine similarity against the precomputed `task: classification` intent prototypes. */
    fun scoreIntents(queryVec768: FloatArray): IntentScores {
        val index = ensureTier1Loaded() ?: return IntentScores.EMPTY
        val protos = index.intents
        if (protos.ids.isEmpty() || queryVec768.size < protos.dim) return IntentScores.EMPTY
        val q = if (queryVec768.size == protos.dim) queryVec768 else VectorMath.truncateMrl(queryVec768, protos.dim)
        val out = LinkedHashMap<String, Float>(protos.ids.size)
        for (i in protos.ids.indices) {
            val score = VectorMath.cosineInt8(q, protos.vectors, i * protos.dim, protos.dim, protos.scales[i])
            out[protos.ids[i]] = score
        }
        return IntentScores(out)
    }

    /** Rank Tier 1 topic summaries (`256-d` by default). */
    fun searchTopics(queryVec: FloatArray, limit: Int = 50): List<VectorHit> {
        if (limit <= 0) return emptyList()
        val index = ensureTier1Loaded() ?: return emptyList()
        val topics = index.topics
        if (topics.count == 0 || queryVec.size < topics.dim) return emptyList()
        val q = if (queryVec.size == topics.dim) queryVec else VectorMath.truncateMrl(queryVec, topics.dim)
        val topIndices = topKIndices(q, topics.vectors, topics.scales, topics.count, topics.dim, limit)
        return topIndices.map { (i, score) ->
            VectorHit(
                id = topics.ids[i],
                score = score,
                kind = KIND_SECTION,
                topicId = topics.ids[i],
                sectionId = null,
                chunkIdx = 0,
                subtype = topics.subtypes[i],
                title = topics.titles[i],
                heading = ""
            )
        }
    }

    /** Rank Tier 1 `kind = 2` graphic tables (`768-d`), max-pooled across `chunk_idx`. */
    fun searchTables(queryVec: FloatArray, limit: Int = 24): List<VectorHit> {
        if (limit <= 0) return emptyList()
        val index = ensureTier1Loaded() ?: return emptyList()
        return searchPackedMaxPool(index.tables, queryVec, limit)
    }

    /** Compute max-pooled `768-d` cosine similarity for specific graphic table IDs (no SQL I/O). */
    fun scoreTablesById(tableIds: Collection<String>, queryVec: FloatArray): Map<String, Float> {
        if (tableIds.isEmpty()) return emptyMap()
        val index = ensureTier1Loaded() ?: return emptyMap()
        val matrix = index.tables
        if (matrix.count == 0 || queryVec.size < matrix.dim) return emptyMap()
        val targets = tableIds.filter { it.isNotBlank() }.toSet()
        if (targets.isEmpty()) return emptyMap()
        val q = if (queryVec.size == matrix.dim) queryVec else VectorMath.truncateMrl(queryVec, matrix.dim)
        val out = HashMap<String, Float>(targets.size)
        for (i in 0 until matrix.count) {
            val eid = matrix.entityIds[i]
            if (eid !in targets) continue
            val score = VectorMath.cosineInt8(q, matrix.vectors, i * matrix.dim, matrix.dim, matrix.scales[i])
            val prev = out[eid]
            if (prev == null || score > prev) {
                out[eid] = score
            }
        }
        return out
    }

    /** Rank Tier 1 `kind = 3` calculators/narratives (`768-d`), max-pooled across `chunk_idx`. */
    fun searchCalculators(queryVec: FloatArray, limit: Int = 12): List<VectorHit> {
        if (limit <= 0) return emptyList()
        val index = ensureTier1Loaded() ?: return emptyList()
        return searchPackedMaxPool(index.calcs, queryVec, limit)
    }

    /**
     * Rank **Tier 2** `kind = 1` sections scoped strictly to [topicIds] via
     * `PRIMARY KEY (kind, entity_id, section_id, chunk_idx)`, max-pooled across `chunk_idx`.
     */
    fun searchSectionsForTopics(
        topicIds: Collection<String>,
        queryVec: FloatArray,
        limit: Int = 24
    ): List<VectorHit> {
        if (limit <= 0 || topicIds.isEmpty()) return emptyList()
        val status = getStatus()
        if (!status.hasTier2Sections) return emptyList()
        val db = dbManager.getEmbeddingsDbOrNull() ?: return emptyList()
        val secDim = status.dimByKind[KIND_SECTION.toString()] ?: 256
        if (queryVec.size < secDim) return emptyList()
        val q = if (queryVec.size == secDim) queryVec else VectorMath.truncateMrl(queryVec, secDim)
        val topicTitlesById = ensureTier1Loaded()?.topics?.titlesById

        val uniqueTopics = topicIds.filter { it.isNotBlank() }.distinct()
        if (uniqueTopics.isEmpty()) return emptyList()

        val bestBySection = HashMap<String, VectorHit>()
        uniqueTopics.chunked(200).forEach { chunk ->
            val placeholders = chunk.joinToString(",") { "?" }
            val sql = """
                SELECT entity_id, section_id, chunk_idx, topic_subtype, topic_title, heading, dim, scale, vector
                FROM doc_embeddings
                WHERE kind = $KIND_SECTION AND entity_id IN ($placeholders)
            """.trimIndent()
            db.useQuery(
                sql = sql,
                bind = { stmt ->
                    chunk.forEachIndexed { idx, tid -> stmt.bindText(idx + 1, tid) }
                }
            ) { stmt ->
                val topicId = stmt.getText(0)
                val sectionId = if (stmt.isNull(1)) "" else stmt.getText(1)
                if (sectionId.isNotEmpty()) {
                    val chunkIdx = stmt.getLong(2).toInt()
                    val subtype = stmt.getText(3)
                    val title = stmt.getText(4).ifBlank { topicTitlesById?.get(topicId).orEmpty() }
                    val heading = stmt.getText(5)
                    val dim = stmt.getLong(6).toInt()
                    val scale = stmt.getDouble(7).toFloat()
                    val blob = stmt.getBlob(8)
                    if (dim == secDim && blob.size >= dim) {
                        val score = VectorMath.cosineInt8(q, blob, 0, dim, scale)
                        val key = "$topicId#$sectionId"
                        val prev = bestBySection[key]
                        if (prev == null || score > prev.score) {
                            bestBySection[key] = VectorHit(
                                id = key,
                                score = score,
                                kind = KIND_SECTION,
                                topicId = topicId,
                                sectionId = sectionId,
                                chunkIdx = chunkIdx,
                                subtype = subtype,
                                title = title,
                                heading = heading
                            )
                        }
                    }
                }
            }
        }
        return bestBySection.values
            .sortedWith(compareByDescending<VectorHit> { it.score }.thenBy { it.topicId }.thenBy { it.sectionId })
            .take(limit)
    }

    /**
     * Rank **UI-only** `kind = 4` media/algorithms (`graphic_algorithm`, `256-d`).
     *
     * Strictly for UI media search (`SearchViewModel`). Never invoke from AI tools or
     * `ClinicalOrchestrator` Stage 1/2 retrieval packets.
     */
    fun searchUiMedia(queryVec: FloatArray, limit: Int = 20): List<VectorHit> {
        if (limit <= 0) return emptyList()
        val matrix = ensureUiMediaLoaded() ?: return emptyList()
        return searchPackedMaxPool(matrix, queryVec, limit)
    }

    private fun inspectDatabase(db: SQLiteConnection): EmbeddingPackStatus {
        return try {
            val meta = db.useQuery("SELECT key, value FROM embedding_meta") { stmt ->
                stmt.getText(0) to stmt.getText(1)
            }.toMap()
            cachedMeta = meta

            val schemaVersion = meta["schema_version"]?.toIntOrNull()
            if (schemaVersion != SUPPORTED_SCHEMA_VERSION) {
                return EmbeddingPackStatus(
                    isAvailable = false,
                    tier = "unsupported",
                    dimByKind = emptyMap(),
                    modelId = meta["model_id"].orEmpty(),
                    isStale = true,
                    topicCount = 0,
                    docCount = 0,
                    mediaCount = 0,
                    error = "Unsupported embedding schema version: $schemaVersion (expected $SUPPORTED_SCHEMA_VERSION)"
                )
            }

            val dimByKind = parseDimByKind(meta["dim_by_kind"])
            val topicCount = db.useQueryFirstOrNull("SELECT COUNT(*) FROM topic_embeddings") {
                it.getLong(0).toInt()
            } ?: 0
            val countsByKind = db.useQuery(
                "SELECT kind, COUNT(*) FROM doc_embeddings GROUP BY kind"
            ) { stmt ->
                stmt.getLong(0).toInt() to stmt.getLong(1).toInt()
            }.toMap()
            val intentCount = db.useQueryFirstOrNull("SELECT COUNT(*) FROM intent_prototypes") {
                it.getLong(0).toInt()
            } ?: 0

            val sectionCount = countsByKind[KIND_SECTION] ?: 0
            val tableCount = countsByKind[KIND_TABLE] ?: 0
            val calcCount = countsByKind[KIND_CALC] ?: 0
            val mediaCount = countsByKind[KIND_MEDIA_UI_ONLY] ?: 0
            val totalDocRows = sectionCount + tableCount + calcCount + mediaCount

            // Derive effective tier from actual row counts (merged shards may retain shard 0's tier meta).
            val effectiveTier = when {
                sectionCount > 0 && mediaCount > 0 -> "full"
                sectionCount > 0 -> "sections"
                topicCount > 0 || tableCount > 0 || calcCount > 0 -> "core"
                else -> "empty"
            }

            // Optional FTS compatibility check (fail open with isStale = true on mismatch).
            val expectedFtsDocs = meta["fts_doc_count"]?.toLongOrNull()
            var isStale = false
            var staleReason: String? = null
            if (expectedFtsDocs != null) {
                val ftsDb = dbManager.getFtsDbOrNull()
                if (ftsDb != null) {
                    val actualFtsDocs = try {
                        ftsDb.useQueryFirstOrNull("SELECT COUNT(*) FROM fts_docs") { it.getLong(0) }
                    } catch (_: Exception) {
                        null
                    }
                    if (actualFtsDocs != null && actualFtsDocs != expectedFtsDocs) {
                        isStale = true
                        staleReason = "FTS doc count mismatch: index=$expectedFtsDocs, local=$actualFtsDocs"
                    }
                }
            }

            EmbeddingPackStatus(
                isAvailable = true,
                tier = effectiveTier,
                dimByKind = dimByKind,
                modelId = meta["model_id"].orEmpty(),
                isStale = isStale,
                topicCount = topicCount,
                docCount = totalDocRows,
                mediaCount = mediaCount,
                sectionCount = sectionCount,
                tableCount = tableCount,
                calcCount = calcCount,
                intentPrototypeCount = intentCount,
                docPrefixMode = meta["doc_prefix_mode"].orEmpty(),
                maxSeqLen = meta["max_seq_len"]?.toIntOrNull() ?: 0,
                error = staleReason
            )
        } catch (e: Exception) {
            EmbeddingPackStatus(
                isAvailable = false,
                tier = "error",
                dimByKind = emptyMap(),
                modelId = "",
                isStale = true,
                topicCount = 0,
                docCount = 0,
                mediaCount = 0,
                error = e.message ?: "Failed to inspect embedding database"
            )
        }
    }

    private fun parseDimByKind(raw: String?): Map<String, Int> {
        if (raw.isNullOrBlank()) return emptyMap()
        return try {
            json.parseToJsonElement(raw).jsonObject.mapNotNull { (k, v) ->
                v.jsonPrimitive.intOrNull?.let { k to it }
            }.toMap()
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private fun ensureTier1Loaded(): Tier1Index? = synchronized(lock) {
        tier1?.let { return@synchronized it }
        val status = getStatus()
        if (!status.hasTier1) return@synchronized null
        val db = dbManager.getEmbeddingsDbOrNull() ?: return@synchronized null

        val topics = loadTopics(db)
        val tables = loadDocsByKind(db, KIND_TABLE)
        val calcs = loadDocsByKind(db, KIND_CALC)
        val intents = loadIntents(db)

        return@synchronized Tier1Index(topics, tables, calcs, intents).also { tier1 = it }
    }

    private fun ensureUiMediaLoaded(): PackedDocMatrix? = synchronized(lock) {
        uiMedia?.let { return@synchronized it }
        val status = getStatus()
        if (!status.hasUiMedia) return@synchronized null
        val db = dbManager.getEmbeddingsDbOrNull() ?: return@synchronized null
        return@synchronized loadDocsByKind(db, KIND_MEDIA_UI_ONLY).also { uiMedia = it }
    }

    private fun loadTopics(db: SQLiteConnection): PackedTopicMatrix {
        val count = db.useQueryFirstOrNull("SELECT COUNT(*) FROM topic_embeddings") {
            it.getLong(0).toInt()
        } ?: 0
        if (count == 0) return PackedTopicMatrix.EMPTY
        val dim = db.useQueryFirstOrNull("SELECT dim FROM topic_embeddings LIMIT 1") {
            it.getLong(0).toInt()
        } ?: return PackedTopicMatrix.EMPTY

        val ids = Array(count) { "" }
        val subtypes = Array(count) { "" }
        val titles = Array(count) { "" }
        val scales = FloatArray(count)
        val vectors = ByteArray(count * dim)
        var row = 0
        db.useQuery(
            "SELECT topic_id, topic_subtype, title, scale, vector FROM topic_embeddings ORDER BY topic_id"
        ) { stmt ->
            if (row < count) {
                ids[row] = stmt.getText(0)
                subtypes[row] = stmt.getText(1)
                titles[row] = stmt.getText(2)
                scales[row] = stmt.getDouble(3).toFloat()
                val blob = stmt.getBlob(4)
                val copyLen = minOf(dim, blob.size)
                blob.copyInto(vectors, destinationOffset = row * dim, startIndex = 0, endIndex = copyLen)
                row++
            }
        }
        return PackedTopicMatrix(ids, subtypes, titles, scales, vectors, row, dim)
    }

    private fun loadDocsByKind(db: SQLiteConnection, kind: Int): PackedDocMatrix {
        val count = db.useQueryFirstOrNull(
            "SELECT COUNT(*) FROM doc_embeddings WHERE kind = ?",
            bind = { it.bindLong(1, kind.toLong()) }
        ) { it.getLong(0).toInt() } ?: 0
        if (count == 0) return PackedDocMatrix.EMPTY
        val dim = db.useQueryFirstOrNull(
            "SELECT dim FROM doc_embeddings WHERE kind = ? LIMIT 1",
            bind = { it.bindLong(1, kind.toLong()) }
        ) { it.getLong(0).toInt() } ?: return PackedDocMatrix.EMPTY

        val entityIds = Array(count) { "" }
        val sectionIds = arrayOfNulls<String>(count)
        val chunkIndices = IntArray(count)
        val subtypes = Array(count) { "" }
        val titles = Array(count) { "" }
        val headings = Array(count) { "" }
        val scales = FloatArray(count)
        val vectors = ByteArray(count * dim)
        var row = 0
        db.useQuery(
            sql = """
                SELECT entity_id, section_id, chunk_idx, topic_subtype, topic_title, heading, scale, vector
                FROM doc_embeddings
                WHERE kind = ?
                ORDER BY entity_id, chunk_idx
            """.trimIndent(),
            bind = { it.bindLong(1, kind.toLong()) }
        ) { stmt ->
            if (row < count) {
                entityIds[row] = stmt.getText(0)
                sectionIds[row] = if (stmt.isNull(1)) null else stmt.getText(1)
                chunkIndices[row] = stmt.getLong(2).toInt()
                subtypes[row] = stmt.getText(3)
                titles[row] = stmt.getText(4)
                headings[row] = stmt.getText(5)
                scales[row] = stmt.getDouble(6).toFloat()
                val blob = stmt.getBlob(7)
                val copyLen = minOf(dim, blob.size)
                blob.copyInto(vectors, destinationOffset = row * dim, startIndex = 0, endIndex = copyLen)
                row++
            }
        }
        return PackedDocMatrix(kind, entityIds, sectionIds, chunkIndices, subtypes, titles, headings, scales, vectors, row, dim)
    }

    private fun loadIntents(db: SQLiteConnection): PackedIntentMatrix {
        val count = db.useQueryFirstOrNull("SELECT COUNT(*) FROM intent_prototypes") {
            it.getLong(0).toInt()
        } ?: 0
        if (count == 0) return PackedIntentMatrix.EMPTY
        val dim = db.useQueryFirstOrNull("SELECT dim FROM intent_prototypes LIMIT 1") {
            it.getLong(0).toInt()
        } ?: return PackedIntentMatrix.EMPTY

        val ids = Array(count) { "" }
        val scales = FloatArray(count)
        val vectors = ByteArray(count * dim)
        var row = 0
        db.useQuery("SELECT intent_id, scale, vector FROM intent_prototypes ORDER BY intent_id") { stmt ->
            if (row < count) {
                ids[row] = stmt.getText(0)
                scales[row] = stmt.getDouble(1).toFloat()
                val blob = stmt.getBlob(2)
                val copyLen = minOf(dim, blob.size)
                blob.copyInto(vectors, destinationOffset = row * dim, startIndex = 0, endIndex = copyLen)
                row++
            }
        }
        return PackedIntentMatrix(ids, scales, vectors, dim)
    }

    private fun searchPackedMaxPool(matrix: PackedDocMatrix, queryVec: FloatArray, limit: Int): List<VectorHit> {
        if (matrix.count == 0 || queryVec.size < matrix.dim) return emptyList()
        val q = if (queryVec.size == matrix.dim) queryVec else VectorMath.truncateMrl(queryVec, matrix.dim)
        val bestByEntity = HashMap<String, Int>()
        val bestScores = HashMap<String, Float>()
        for (i in 0 until matrix.count) {
            val score = VectorMath.cosineInt8(q, matrix.vectors, i * matrix.dim, matrix.dim, matrix.scales[i])
            val eid = matrix.entityIds[i]
            val prev = bestScores[eid]
            if (prev == null || score > prev) {
                bestScores[eid] = score
                bestByEntity[eid] = i
            }
        }
        return bestScores.entries
            .sortedWith(compareByDescending<Map.Entry<String, Float>> { it.value }.thenBy { it.key })
            .take(limit)
            .map { (eid, score) ->
                val i = bestByEntity.getValue(eid)
                VectorHit(
                    id = eid,
                    score = score,
                    kind = matrix.kind,
                    topicId = eid,
                    sectionId = matrix.sectionIds[i],
                    chunkIdx = matrix.chunkIndices[i],
                    subtype = matrix.subtypes[i],
                    title = matrix.titles[i],
                    heading = matrix.headings[i]
                )
            }
    }

    private fun topKIndices(
        query: FloatArray,
        vectors: ByteArray,
        scales: FloatArray,
        count: Int,
        dim: Int,
        limit: Int
    ): List<Pair<Int, Float>> {
        val k = minOf(limit, count)
        val bestIdx = IntArray(k) { -1 }
        val bestScore = FloatArray(k) { Float.NEGATIVE_INFINITY }
        var filled = 0

        for (i in 0 until count) {
            val score = VectorMath.cosineInt8(query, vectors, i * dim, dim, scales[i])
            if (filled < k) {
                var pos = filled
                while (pos > 0 && bestScore[pos - 1] < score) {
                    bestScore[pos] = bestScore[pos - 1]
                    bestIdx[pos] = bestIdx[pos - 1]
                    pos--
                }
                bestScore[pos] = score
                bestIdx[pos] = i
                filled++
            } else if (score > bestScore[k - 1]) {
                var pos = k - 1
                while (pos > 0 && bestScore[pos - 1] < score) {
                    bestScore[pos] = bestScore[pos - 1]
                    bestIdx[pos] = bestIdx[pos - 1]
                    pos--
                }
                bestScore[pos] = score
                bestIdx[pos] = i
            }
        }
        return (0 until filled).map { bestIdx[it] to bestScore[it] }
    }

    private class PackedTopicMatrix(
        val ids: Array<String>,
        val subtypes: Array<String>,
        val titles: Array<String>,
        val scales: FloatArray,
        val vectors: ByteArray,
        val count: Int,
        val dim: Int
    ) {
        val titlesById: Map<String, String> = HashMap<String, String>(count).apply {
            for (i in 0 until count) put(ids[i], titles[i])
        }

        companion object {
            val EMPTY = PackedTopicMatrix(emptyArray(), emptyArray(), emptyArray(), FloatArray(0), ByteArray(0), 0, 0)
        }
    }

    private class PackedDocMatrix(
        val kind: Int,
        val entityIds: Array<String>,
        val sectionIds: Array<String?>,
        val chunkIndices: IntArray,
        val subtypes: Array<String>,
        val titles: Array<String>,
        val headings: Array<String>,
        val scales: FloatArray,
        val vectors: ByteArray,
        val count: Int,
        val dim: Int
    ) {
        companion object {
            val EMPTY = PackedDocMatrix(0, emptyArray(), emptyArray(), IntArray(0), emptyArray(), emptyArray(), emptyArray(), FloatArray(0), ByteArray(0), 0, 0)
        }
    }

    private class PackedIntentMatrix(
        val ids: Array<String>,
        val scales: FloatArray,
        val vectors: ByteArray,
        val dim: Int
    ) {
        companion object {
            val EMPTY = PackedIntentMatrix(emptyArray(), FloatArray(0), ByteArray(0), 0)
        }
    }

    private class Tier1Index(
        val topics: PackedTopicMatrix,
        val tables: PackedDocMatrix,
        val calcs: PackedDocMatrix,
        val intents: PackedIntentMatrix
    )
}
