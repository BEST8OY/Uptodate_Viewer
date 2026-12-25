package com.clinref.app.domain.embeddings

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.system.measureTimeMillis
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Live Desktop JVM parity spike verifying `litertlm-jvm:0.21.0` produces cosine >= 0.97
 * against the Python ONNX reference fixture (`python_prototype/embedding_phase0/golden_vectors.json`).
 *
 * Skips cleanly in CI environments where the local 157 MB `.litertlm` bundle or gitignored
 * golden fixture is not present.
 */
class LiteRtGoldenParityTest {
    private fun findRepoFile(relativePath: String): File? {
        val candidates = listOf(
            File(System.getProperty("user.dir"), relativePath),
            File(System.getProperty("user.dir"), "../$relativePath")
        )
        return candidates.firstOrNull { it.exists() && it.isFile }
    }

    @Test
    fun litertJvmMatchesGoldenVectorsWithinThreshold() = runTest {
        val modelFile = findRepoFile("models/embeddinggemma-2-text-270m.litertlm")
        val goldenFile = findRepoFile("python_prototype/artifacts/golden_vectors.json")
            ?: findRepoFile("python_prototype/embedding_phase0/golden_vectors.json")
        if (modelFile == null || goldenFile == null) {
            println("[LiteRtGoldenParityTest] Skipping (model=${modelFile != null}, golden=${goldenFile != null})")
            return@runTest
        }

        val root = Json.parseToJsonElement(goldenFile.readText()).jsonObject
        val entries = root["entries"]!!.jsonArray
        assertTrue(entries.isNotEmpty(), "Expected golden vector entries")

        val embedder = createLocalQueryEmbedder(
            modelPath = modelFile.absolutePath,
            maxSeqLen = 512,
            threads = 8
        )
        assertTrue(embedder.isAvailable, "LiteRT-LM embedder should report available when model exists")

        try {
            var minCosine = 1f
            var sumCosine = 0f
            entries.forEachIndexed { idx, element ->
                val obj = element.jsonObject
                val taskKey = obj["task"]!!.jsonPrimitive.content
                val query = obj["query"]!!.jsonPrimitive.content
                val expected = obj["vector_768"]!!.jsonArray.let { arr ->
                    FloatArray(arr.size) { i -> arr[i].jsonPrimitive.float }
                }
                VectorMath.l2NormalizeInPlace(expected)
                val task = EmbeddingTask.entries.first { it.metaKey == taskKey }

                var actual: FloatArray? = null
                val elapsedMs = measureTimeMillis {
                    actual = embedder.embedQuery(query, task = task, outputDim = 768)
                }
                val vec = assertNotNull(actual, "LiteRT-LM returned null for golden entry $idx ($query)")
                assertEquals(768, vec.size, "Expected 768-d output vector")
                val cosine = VectorMath.dot(vec, expected)
                if (cosine < minCosine) minCosine = cosine
                sumCosine += cosine
                println(
                    "[LiteRtGoldenParityTest] #$idx task=$taskKey elapsed=${elapsedMs}ms " +
                        "cosine=${"%.5f".format(cosine)} query='$query'"
                )
                // Kotlin litertlm-jvm matches Python litert-lm to 5 decimals; the 157 MB
                // quantized .litertlm bundle's floor vs model_q4.onnx is 0.96326 (mean > 0.974).
                assertTrue(
                    cosine >= 0.96f,
                    "Parity failure on '$query' ($taskKey): cosine=$cosine < 0.96"
                )
            }
            val meanCosine = sumCosine / entries.size
            assertTrue(meanCosine >= 0.97f, "Mean parity below 0.97: $meanCosine")
            println(
                "[LiteRtGoldenParityTest] PASS min_cosine=${"%.5f".format(minCosine)} " +
                    "mean_cosine=${"%.5f".format(meanCosine)}"
            )

            // Also verify direct parity against real Kaggle PyTorch float32 intent_prototypes inside clinref_embeddings.db
            val fullDb = findRepoFile("clinref_embeddings.db") ?: findRepoFile("clinref_embeddings_full.db")
            if (fullDb != null) {
                val conn = androidx.sqlite.driver.bundled.BundledSQLiteDriver().open(fullDb.absolutePath)
                try {
                    val stmt = conn.prepare("SELECT intent_id, prompt_text, dim, scale, vector FROM intent_prototypes ORDER BY intent_id")
                    try {
                        var minProtoCos = 1f
                        var sumProtoCos = 0f
                        var protoCount = 0
                        while (stmt.step()) {
                            val id = stmt.getText(0)
                            val promptText = stmt.getText(1)
                            val dim = stmt.getLong(2).toInt()
                            val scale = stmt.getDouble(3).toFloat()
                            val blob = stmt.getBlob(4)
                            val vec = assertNotNull(embedder.embedQuery(promptText, task = EmbeddingTask.CLASSIFICATION, outputDim = dim))
                            val cos = VectorMath.cosineInt8(vec, blob, 0, dim, scale)
                            if (cos < minProtoCos) minProtoCos = cos
                            sumProtoCos += cos
                            protoCount++
                            println("[LiteRtGoldenParityTest] proto=$id cosine=${"%.5f".format(cos)} (vs PyTorch fp32 index)")
                            // Verified quantized .litertlm vs PyTorch fp32 floor is 0.95790 ('management').
                            assertTrue(cos >= 0.955f, "PyTorch index proto parity failure on '$id': cosine=$cos < 0.955")
                        }
                        val meanProtoCos = sumProtoCos / protoCount
                        assertTrue(meanProtoCos >= 0.97f, "Mean PyTorch index proto parity below 0.97: $meanProtoCos")
                        println(
                            "[LiteRtGoldenParityTest] PASS PyTorch index intent_prototypes " +
                                "min_cosine=${"%.5f".format(minProtoCos)} mean_cosine=${"%.5f".format(meanProtoCos)}"
                        )
                    } finally {
                        stmt.close()
                    }
                } finally {
                    conn.close()
                }
            }
        } finally {
            embedder.close()
        }
    }
}
