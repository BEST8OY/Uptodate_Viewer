package com.clinref.app.domain.embeddings

/**
 * Platform-specific factory creating a lazy on-device [QueryEmbedder] backed by
 * LiteRT-LM (`embeddinggemma-2-text-270m.litertlm`).
 *
 * Returns [NoOpQueryEmbedder] when [modelPath] is null, blank, or unavailable on
 * disk so retrieval always fails open cleanly.
 */
expect fun createLocalQueryEmbedder(
    modelPath: String?,
    maxSeqLen: Int = 512,
    threads: Int = 4
): QueryEmbedder
