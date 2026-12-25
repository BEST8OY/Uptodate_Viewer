package com.clinref.app.domain.embeddings

import kotlin.math.sqrt

/**
 * EmbeddingGemma 2 task instruction prefixes.
 *
 * Keep prompt templates aligned with `python_prototype/embeddings.py` so query
 * vectors remain in the same semantic space as the prebuilt offline index.
 */
enum class EmbeddingTask(val metaKey: String, val defaultPrefix: String) {
    SEARCH(
        metaKey = "search",
        defaultPrefix = "task: search result | query: "
    ),
    QUESTION_ANSWERING(
        metaKey = "question_answering",
        defaultPrefix = "task: question answering | query: "
    ),
    CLASSIFICATION(
        metaKey = "classification",
        defaultPrefix = "task: classification | query: "
    ),
    SENTENCE_SIMILARITY(
        metaKey = "sentence_similarity",
        defaultPrefix = "task: sentence similarity | query: "
    );

    fun formatQuery(query: String, prefixOverride: String? = null): String {
        val prefix = prefixOverride?.takeIf { it.isNotEmpty() } ?: defaultPrefix
        return prefix + query.trim()
    }
}

/**
 * Platform-agnostic local query embedder contract.
 *
 * Implementations must serialize native initialization, remain safe to call off
 * the main thread, and return `null` when unavailable or if inference fails so
 * retrieval always fails open to lexical search.
 */
interface QueryEmbedder {
    val isAvailable: Boolean
    val modelId: String
    val nativeDim: Int

    suspend fun embedQuery(
        query: String,
        task: EmbeddingTask = EmbeddingTask.SEARCH,
        outputDim: Int = nativeDim
    ): FloatArray?

    fun close()
}

/** Default no-op embedder preserving exact Milestone 1 lexical behavior. */
object NoOpQueryEmbedder : QueryEmbedder {
    override val isAvailable: Boolean = false
    override val modelId: String = "noop"
    override val nativeDim: Int = 768

    override suspend fun embedQuery(
        query: String,
        task: EmbeddingTask,
        outputDim: Int
    ): FloatArray? = null

    override fun close() = Unit
}

/** A single ranked vector hit returned by [com.clinref.app.data.EmbeddingDao]. */
data class VectorHit(
    val id: String,
    val score: Float,
    val kind: Int,
    val topicId: String,
    val sectionId: String?,
    val chunkIdx: Int = 0,
    val subtype: String,
    val title: String,
    val heading: String
)

/** Cosine similarity scores against precomputed `task: classification` intent prototypes. */
data class IntentScores(
    val scores: Map<String, Float>
) {
    fun scoreOf(intentId: String): Float = scores[intentId] ?: 0f

    companion object {
        val EMPTY = IntentScores(emptyMap())
    }
}

/** Health, schema, and vector-count summary for an installed embedding index. */
data class EmbeddingPackStatus(
    val isAvailable: Boolean,
    val tier: String,
    val dimByKind: Map<String, Int>,
    val modelId: String,
    val isStale: Boolean,
    val topicCount: Int,
    val docCount: Int,
    val mediaCount: Int,
    val sectionCount: Int = 0,
    val tableCount: Int = 0,
    val calcCount: Int = 0,
    val intentPrototypeCount: Int = 0,
    val docPrefixMode: String = "",
    val maxSeqLen: Int = 0,
    val error: String? = null
) {
    val hasTier1: Boolean get() = isAvailable && !isStale && topicCount > 0
    val hasTier2Sections: Boolean get() = isAvailable && !isStale && sectionCount > 0
    val hasUiMedia: Boolean get() = isAvailable && !isStale && mediaCount > 0

    companion object {
        val UNAVAILABLE = EmbeddingPackStatus(
            isAvailable = false,
            tier = "none",
            dimByKind = emptyMap(),
            modelId = "",
            isStale = false,
            topicCount = 0,
            docCount = 0,
            mediaCount = 0,
            error = null
        )
    }
}

/**
 * Pure Kotlin multiplatform vector math helpers for Matryoshka truncation,
 * L2 normalization, and packed symmetric int8 dot products.
 */
object VectorMath {
    val SUPPORTED_MRL_DIMS: Set<Int> = setOf(128, 256, 512, 768)

    fun l2NormalizeInPlace(vector: FloatArray): FloatArray {
        var sumSq = 0.0
        for (i in vector.indices) {
            val v = vector[i].toDouble()
            sumSq += v * v
        }
        val norm = sqrt(sumSq)
        if (norm > 0.0) {
            val inv = (1.0 / norm).toFloat()
            for (i in vector.indices) {
                vector[i] *= inv
            }
        }
        return vector
    }

    /** Return a normalized Matryoshka slice of length [dim] (copies array safely). */
    fun truncateMrl(vector: FloatArray, dim: Int): FloatArray {
        require(dim > 0 && dim <= vector.size) {
            "Cannot truncate ${vector.size}-d vector to $dim-d"
        }
        val out = vector.copyOf(dim)
        return l2NormalizeInPlace(out)
    }

    /** Dot product between two equally-sized float vectors. */
    fun dot(a: FloatArray, b: FloatArray): Float {
        val n = minOf(a.size, b.size)
        var acc = 0f
        for (i in 0 until n) {
            acc += a[i] * b[i]
        }
        return acc
    }

    /**
     * Cosine similarity between a unit-norm [query] float vector and a per-vector
     * symmetric-int8 quantized vector stored inside [packed] starting at [offset].
     *
     * Because index vectors are unit-normalized before int8 quantization, scaling
     * the integer dot product by [scale] yields the cosine similarity directly
     * without allocating a temporary float buffer. We divide by the quantized
     * vector norm lazily when exact normalization is required.
     */
    fun dotInt8Scaled(
        query: FloatArray,
        packed: ByteArray,
        offset: Int,
        dim: Int,
        scale: Float
    ): Float {
        if (scale == 0f || dim <= 0) return 0f
        var acc = 0f
        for (i in 0 until dim) {
            acc += query[i] * packed[offset + i].toInt()
        }
        return acc * scale
    }

    /** Exact cosine similarity between a unit-norm [query] and packed int8 row. */
    fun cosineInt8(
        query: FloatArray,
        packed: ByteArray,
        offset: Int,
        dim: Int,
        scale: Float
    ): Float {
        if (scale == 0f || dim <= 0) return 0f
        var dotAcc = 0f
        var normSqInt = 0f
        for (i in 0 until dim) {
            val qInt = packed[offset + i].toInt()
            val qFloat = qInt.toFloat()
            dotAcc += query[i] * qFloat
            normSqInt += qFloat * qFloat
        }
        if (normSqInt <= 0f) return 0f
        return dotAcc / sqrt(normSqInt)
    }

    /** Dequantize a single packed int8 row into a unit-normalized FloatArray. */
    fun dequantizeInt8(packed: ByteArray, offset: Int, dim: Int, scale: Float): FloatArray {
        val out = FloatArray(dim)
        if (scale == 0f) return out
        for (i in 0 until dim) {
            out[i] = packed[offset + i].toInt() * scale
        }
        return l2NormalizeInPlace(out)
    }
}
