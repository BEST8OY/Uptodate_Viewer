package com.clinref.app.data

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.clinref.app.domain.embeddings.EmbeddingTask
import com.clinref.app.domain.embeddings.NoOpQueryEmbedder
import com.clinref.app.domain.embeddings.VectorMath
import com.clinref.shared.db.useExecute
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EmbeddingDaoTest {
    private fun createInMemoryEmbeddingDb(
        schemaVersion: Int = 1,
        ftsDocCount: Long? = null
    ): SQLiteConnection {
        val conn = BundledSQLiteDriver().open(":memory:")
        conn.useExecute("CREATE TABLE embedding_meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
        conn.useExecute(
            """
            CREATE TABLE topic_embeddings (
                topic_id TEXT PRIMARY KEY,
                topic_subtype TEXT NOT NULL DEFAULT '',
                title TEXT NOT NULL,
                content_hash TEXT NOT NULL,
                dim INTEGER NOT NULL,
                scale REAL NOT NULL,
                vector BLOB NOT NULL
            )
            """.trimIndent()
        )
        conn.useExecute(
            """
            CREATE TABLE doc_embeddings (
                doc_id INTEGER NOT NULL,
                chunk_idx INTEGER NOT NULL DEFAULT 0,
                kind INTEGER NOT NULL,
                entity_id TEXT NOT NULL,
                section_id TEXT,
                topic_subtype TEXT NOT NULL,
                topic_title TEXT NOT NULL,
                heading TEXT NOT NULL,
                content_hash TEXT NOT NULL,
                dim INTEGER NOT NULL,
                scale REAL NOT NULL,
                vector BLOB NOT NULL,
                PRIMARY KEY (doc_id, chunk_idx)
            )
            """.trimIndent()
        )
        conn.useExecute(
            """
            CREATE TABLE intent_prototypes (
                intent_id TEXT PRIMARY KEY,
                label TEXT NOT NULL,
                prompt_text TEXT NOT NULL,
                dim INTEGER NOT NULL,
                scale REAL NOT NULL,
                vector BLOB NOT NULL
            )
            """.trimIndent()
        )
        val meta = linkedMapOf(
            "schema_version" to schemaVersion.toString(),
            "tier" to "core", // Deliberately mimics merged-shard meta quirk
            "model_id" to "embeddinggemma-2-text-270m",
            "doc_prefix_mode" to "v1_plain",
            "max_seq_len" to "2048",
            "dim_by_kind" to """{"1": 4, "2": 8, "3": 8, "4": 4, "topic": 4}""",
            "query_task_prefixes" to """{"search": "task: search result | query: ", "question_answering": "task: question answering | query: "}"""
        )
        if (ftsDocCount != null) {
            meta["fts_doc_count"] = ftsDocCount.toString()
        }
        meta.forEach { (k, v) ->
            conn.useExecute("INSERT INTO embedding_meta VALUES (?, ?)", bind = {
                it.bindText(1, k)
                it.bindText(2, v)
            })
        }

        // Topic vectors (dim=4)
        insertTopic(conn, "16659", "medical_basics", "Taking medicines during pregnancy", floatArrayOf(1f, 0f, 0f, 0f))
        insertTopic(conn, "453", "medical_review", "Nutrition in pregnancy", floatArrayOf(0f, 1f, 0f, 0f))

        // Table vectors (kind=2, dim=8, chunked max-pool test)
        insertDoc(conn, 10, 0, 2, "52349", null, "graphic_table", "Amount of fiber in foods", "", floatArrayOf(0f, 0f, 1f, 0f, 0f, 0f, 0f, 0f))
        insertDoc(conn, 10, 1, 2, "52349", null, "graphic_table", "Amount of fiber in foods", "", floatArrayOf(1f, 0f, 0f, 0f, 0f, 0f, 0f, 0f))
        insertDoc(conn, 11, 0, 2, "59746", null, "graphic_table", "Constipation meds", "", floatArrayOf(0f, 1f, 0f, 0f, 0f, 0f, 0f, 0f))

        // Calculator vector (kind=3, dim=8)
        insertDoc(conn, 20, 0, 3, "16316", null, "calc_professional", "CURB-65", "", floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f))

        // Tier 2 section vectors (kind=1, dim=4)
        insertDoc(conn, 30, 0, 1, "16659", "H6761904", "medical_basics", "Taking medicines during pregnancy", "What can I take to treat constipation?", floatArrayOf(0.9f, 0.4358899f, 0f, 0f))
        insertDoc(conn, 31, 0, 1, "16659", "H999", "medical_basics", "Taking medicines during pregnancy", "Unrelated section", floatArrayOf(0f, 0f, 1f, 0f))

        // UI-only graphic_algorithm (kind=4, dim=4)
        insertDoc(conn, 40, 0, 4, "50114", null, "graphic_algorithm", "Bacterial meningitis algorithm", "", floatArrayOf(0f, 0f, 0f, 1f))

        // Intent prototype (dim=8)
        val (blob, scale) = quantize(floatArrayOf(0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f))
        conn.useExecute("INSERT INTO intent_prototypes VALUES (?, ?, ?, ?, ?, ?)", bind = {
            it.bindText(1, "pregnancy_lactation")
            it.bindText(2, "Pregnancy / lactation")
            it.bindText(3, "pregnancy")
            it.bindLong(4, 8L)
            it.bindDouble(5, scale.toDouble())
            it.bindBlob(6, blob)
        })
        return conn
    }

    private fun quantize(raw: FloatArray): Pair<ByteArray, Float> {
        val norm = raw.copyOf().also { VectorMath.l2NormalizeInPlace(it) }
        val maxAbs = norm.maxOfOrNull { abs(it) } ?: 0f
        if (maxAbs == 0f) return ByteArray(raw.size) to 0f
        val scale = maxAbs / 127f
        val bytes = ByteArray(raw.size) { i ->
            (norm[i] / scale).roundToInt().coerceIn(-127, 127).toByte()
        }
        return bytes to scale
    }

    private fun insertTopic(conn: SQLiteConnection, id: String, subtype: String, title: String, vec: FloatArray) {
        val (blob, scale) = quantize(vec)
        conn.useExecute("INSERT INTO topic_embeddings VALUES (?, ?, ?, ?, ?, ?, ?)", bind = {
            it.bindText(1, id)
            it.bindText(2, subtype)
            it.bindText(3, title)
            it.bindText(4, "hash_$id")
            it.bindLong(5, vec.size.toLong())
            it.bindDouble(6, scale.toDouble())
            it.bindBlob(7, blob)
        })
    }

    private fun insertDoc(
        conn: SQLiteConnection,
        docId: Long,
        chunkIdx: Long,
        kind: Long,
        entityId: String,
        sectionId: String?,
        subtype: String,
        title: String,
        heading: String,
        vec: FloatArray
    ) {
        val (blob, scale) = quantize(vec)
        conn.useExecute("INSERT INTO doc_embeddings VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", bind = {
            it.bindLong(1, docId)
            it.bindLong(2, chunkIdx)
            it.bindLong(3, kind)
            it.bindText(4, entityId)
            if (sectionId == null) it.bindNull(5) else it.bindText(5, sectionId)
            it.bindText(6, subtype)
            it.bindText(7, title)
            it.bindText(8, heading)
            it.bindText(9, "h_${docId}_$chunkIdx")
            it.bindLong(10, vec.size.toLong())
            it.bindDouble(11, scale.toDouble())
            it.bindBlob(12, blob)
        })
    }

    @Test
    fun missingIndexReturnsUnavailableAndFailsOpen() {
        val mgr = mockk<DatabaseManager>(relaxed = true) {
            every { hasEmbeddingsDb() } returns false
            every { getEmbeddingsDbOrNull() } returns null
        }
        val dao = EmbeddingDao(mgr)
        assertFalse(dao.isAvailable())
        val status = dao.getStatus()
        assertFalse(status.isAvailable)
        assertEquals("none", status.tier)
        assertTrue(dao.searchTopics(floatArrayOf(1f, 0f, 0f, 0f)).isEmpty())
        assertTrue(dao.searchTables(FloatArray(8)).isEmpty())
        assertTrue(dao.searchSectionsForTopics(listOf("16659"), floatArrayOf(1f, 0f, 0f, 0f)).isEmpty())
        assertTrue(dao.searchUiMedia(floatArrayOf(0f, 0f, 0f, 1f)).isEmpty())
    }

    @Test
    fun mixedDimSearchMaxPoolingTier2AndUiMediaWork() {
        val embDb = createInMemoryEmbeddingDb()
        try {
            val mgr = mockk<DatabaseManager>(relaxed = true) {
                every { hasEmbeddingsDb() } returns true
                every { getEmbeddingsDbOrNull() } returns embDb
                every { getFtsDbOrNull() } returns null
            }
            val dao = EmbeddingDao(mgr)

            assertTrue(dao.isAvailable())
            val status = dao.getStatus()
            assertTrue(status.isAvailable)
            assertFalse(status.isStale)
            // Derived from actual counts even though meta["tier"] says "core".
            assertEquals("full", status.tier)
            assertEquals(2, status.topicCount)
            assertEquals(2, status.sectionCount)
            assertEquals(3, status.tableCount)
            assertEquals(1, status.calcCount)
            assertEquals(1, status.mediaCount)
            assertEquals(1, status.intentPrototypeCount)

            // Topic search truncates 8-d query automatically to 4-d.
            val q8 = floatArrayOf(1f, 0f, 0f, 0f, 0f, 0f, 0f, 0f)
            val topics = dao.searchTopics(q8, limit = 2)
            assertEquals("16659", topics.first().topicId)
            assertEquals("medical_basics", topics.first().subtype)
            assertTrue(topics.first().score > 0.99f)

            // Table max-pool matches chunk_idx = 1 of 52349!
            val tables = dao.searchTables(q8, limit = 2)
            assertEquals("52349", tables.first().id)
            assertEquals(1, tables.first().chunkIdx)
            assertTrue(tables.first().score > 0.99f)

            // Calculator search uses full 8-d.
            val calcs = dao.searchCalculators(floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f), limit = 1)
            assertEquals("16316", calcs.first().id)

            // Tier 2 topic-scoped section search returns H6761904 first.
            val secs = dao.searchSectionsForTopics(listOf("16659"), floatArrayOf(1f, 0f, 0f, 0f), limit = 5)
            assertEquals("H6761904", secs.first().sectionId)

            // UI-only kind=4 search finds algorithm 50114.
            val media = dao.searchUiMedia(floatArrayOf(0f, 0f, 0f, 1f), limit = 5)
            assertEquals("50114", media.first().id)
            assertEquals(4, media.first().kind)

            // Intent prototype scoring.
            val intents = dao.scoreIntents(floatArrayOf(0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f))
            assertTrue(intents.scoreOf("pregnancy_lactation") > 0.99f)

            // Prefix override lookup.
            assertEquals("task: question answering | query: ", dao.getQueryPrefixOverride("question_answering"))
        } finally {
            embDb.close()
        }
    }

    @Test
    fun unsupportedSchemaVersionMarksStaleAndFailsOpen() {
        val embDb = createInMemoryEmbeddingDb(schemaVersion = 99)
        try {
            val mgr = mockk<DatabaseManager>(relaxed = true) {
                every { hasEmbeddingsDb() } returns true
                every { getEmbeddingsDbOrNull() } returns embDb
            }
            val dao = EmbeddingDao(mgr)
            val status = dao.getStatus()
            assertFalse(status.isAvailable)
            assertTrue(status.isStale)
            assertEquals("unsupported", status.tier)
            assertTrue(dao.searchTopics(floatArrayOf(1f, 0f, 0f, 0f)).isEmpty())
        } finally {
            embDb.close()
        }
    }

    @Test
    fun staleFtsDocCountMarksStaleAndFailsOpen() {
        val embDb = createInMemoryEmbeddingDb(schemaVersion = 1, ftsDocCount = 999L)
        val ftsDb = BundledSQLiteDriver().open(":memory:")
        try {
            ftsDb.useExecute("CREATE TABLE fts_docs (id INTEGER PRIMARY KEY)")
            ftsDb.useExecute("INSERT INTO fts_docs VALUES (1)")
            val mgr = mockk<DatabaseManager>(relaxed = true) {
                every { hasEmbeddingsDb() } returns true
                every { getEmbeddingsDbOrNull() } returns embDb
                every { getFtsDbOrNull() } returns ftsDb
            }
            val dao = EmbeddingDao(mgr)
            val status = dao.getStatus()
            assertTrue(status.isAvailable)
            assertTrue(status.isStale)
            assertFalse(status.hasTier1)
            assertTrue(dao.searchTopics(floatArrayOf(1f, 0f, 0f, 0f)).isEmpty())
        } finally {
            ftsDb.close()
            embDb.close()
        }
    }

    @Test
    fun vectorMathAndNoOpEmbedderContractsHold() = runTest {
        assertEquals("task: search result | query: chest pain", EmbeddingTask.SEARCH.formatQuery("  chest pain "))
        assertEquals("task: question answering | query: fiber?", EmbeddingTask.QUESTION_ANSWERING.formatQuery("fiber?"))
        assertFalse(NoOpQueryEmbedder.isAvailable)
        assertNull(NoOpQueryEmbedder.embedQuery("anything"))
        val sliced = VectorMath.truncateMrl(floatArrayOf(3f, 4f, 100f), 2)
        assertEquals(2, sliced.size)
        assertTrue(abs(sliced[0] - 0.6f) < 1e-5f)
        assertTrue(abs(sliced[1] - 0.8f) < 1e-5f)
    }
}
