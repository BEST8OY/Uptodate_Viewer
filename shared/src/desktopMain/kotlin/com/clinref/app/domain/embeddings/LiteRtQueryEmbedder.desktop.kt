package com.clinref.app.domain.embeddings

import com.google.ai.edge.litertlm.ActivationDataType
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.EmbeddingEngine
import com.google.ai.edge.litertlm.EmbeddingEngineConfig
import com.google.ai.edge.litertlm.EmbeddingOptions
import com.google.ai.edge.litertlm.InputData
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Desktop JVM [QueryEmbedder] powered by `com.google.ai.edge.litertlm:litertlm-jvm:0.21.0`.
 *
 * Uses mutex-serialized lazy initialization on [Dispatchers.IO] and fails open cleanly
 * (returns `null`) if the `.litertlm` bundle is missing, corrupt, or native init fails.
 */
class LiteRtQueryEmbedder(
    private val modelFile: File,
    private val maxSeqLen: Int = 512,
    private val threads: Int = 4,
    override val modelId: String = "embeddinggemma-2-text-270m"
) : QueryEmbedder {
    private val mutex = Mutex()
    private var engine: EmbeddingEngine? = null
    @Volatile
    private var initFailed: Boolean = false

    override val nativeDim: Int = 768

    override val isAvailable: Boolean
        get() = !initFailed && modelFile.exists() && modelFile.isFile

    override suspend fun embedQuery(
        query: String,
        task: EmbeddingTask,
        outputDim: Int
    ): FloatArray? {
        if (!isAvailable || query.isBlank()) return null
        val formatted = task.formatQuery(query)
        return withContext(Dispatchers.IO) {
            mutex.withLock {
                val active = ensureEngineLocked() ?: return@withLock null
                try {
                    val response = active.computeEmbedding(
                        listOf(InputData.Text(formatted)),
                        EmbeddingOptions(normalize = true, insertSpecialTokens = null, outputSize = 768)
                    )
                    val vec = response.embedding.copyOf()
                    if (vec.isEmpty()) return@withLock null
                    VectorMath.l2NormalizeInPlace(vec)
                    if (outputDim in 1 until vec.size) {
                        VectorMath.truncateMrl(vec, outputDim)
                    } else {
                        vec
                    }
                } catch (_: Throwable) {
                    null
                }
            }
        }
    }

    private fun ensureEngineLocked(): EmbeddingEngine? {
        engine?.let { return it }
        if (initFailed || !modelFile.exists() || !modelFile.isFile) return null
        return try {
            val config = EmbeddingEngineConfig(
                modelPath = modelFile.absolutePath,
                backend = Backend.CPU(threadCount = threads),
                cacheDir = File(System.getProperty("java.io.tmpdir"), "clinref-litert-cache").apply { mkdirs() }.absolutePath,
                maxInputLength = maxSeqLen,
                activationDataType = ActivationDataType.FLOAT32
            )
            EmbeddingEngine(config).also {
                it.initialize()
                engine = it
            }
        } catch (_: Throwable) {
            initFailed = true
            null
        }
    }

    override fun close() {
        try {
            engine?.close()
        } catch (_: Throwable) {
        } finally {
            engine = null
        }
    }
}

actual fun createLocalQueryEmbedder(
    modelPath: String?,
    maxSeqLen: Int,
    threads: Int
): QueryEmbedder {
    if (modelPath.isNullOrBlank()) return NoOpQueryEmbedder
    val file = File(modelPath)
    if (!file.exists() || !file.isFile) return NoOpQueryEmbedder
    return LiteRtQueryEmbedder(modelFile = file, maxSeqLen = maxSeqLen, threads = threads)
}
