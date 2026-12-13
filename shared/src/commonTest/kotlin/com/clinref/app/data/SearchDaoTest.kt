package com.clinref.app.data

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.clinref.shared.db.useExecute
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SearchDaoTest {

    private lateinit var unidexDb: SQLiteConnection
    private lateinit var assetsDb: SQLiteConnection
    private lateinit var searchDao: SearchDao

    @Before
    fun setUp() {
        val driver = BundledSQLiteDriver()
        unidexDb = driver.open(":memory:")
        assetsDb = driver.open(":memory:")

        unidexDb.useExecute("CREATE TABLE replac (rtype TEXT, inword TEXT, replacmnt TEXT)")
        unidexDb.useExecute(
            "CREATE TABLE query (nqid INTEGER PRIMARY KEY, disp TEXT, hide TEXT, engl TEXT, d1 TEXT, d2 TEXT, d3 TEXT, weight INTEGER, qbtype TEXT, trprov TEXT)"
        )
        unidexDb.useExecute(
            "CREATE TABLE query_topic (nqid INTEGER, pref TEXT, topic_hits BLOB, msg TEXT)"
        )
        unidexDb.useExecute("CREATE TABLE topic (topic_id TEXT PRIMARY KEY, title TEXT)")
        assetsDb.useExecute("CREATE TABLE topic_asset (id TEXT PRIMARY KEY)")

        // replac entries: S (stopword), M (misspelling), = (synonym), F (filler)
        insertReplac("S", "of", "")
        insertReplac("S", "in", "")
        insertReplac("M", "abces", "abscess")
        insertReplac("=", "a1c", "aic")
        insertReplac("=", "av malformation", "arteriovenous malformation")
        insertReplac("F", "disease", "")

        // Topics & assets
        insertTopic("100", "Hemoglobin A1C testing")
        insertTopic("101", "Skin abscess management")
        insertTopic("102", "Arteriovenous malformation overview")
        insertTopic("103", "Addison disease diagnosis")
        insertTopic("104", "Pleural fluid eosinophilia")
        insertTopic("105", "Approach to systemic eosinophilia")
        insertTopic("106", "Ibuprofen: Drug information")
        insertTopic("107", "Warfarin: Drug information")

        // Queries & blobs
        insertQuery(1, "a1c", weight = 5000, topicIds = listOf(100))
        insertQuery(2, "abscess", weight = 8000, topicIds = listOf(101))
        insertQuery(3, "arteriovenous malformation", weight = 6000, topicIds = listOf(102))
        insertQuery(4, "addison", weight = 4000, topicIds = listOf(103))
        insertQuery(5, "pleural fluid eosinophilia", weight = 3000, topicIds = listOf(104))
        insertQuery(6, "eosinophilia", weight = 9000, topicIds = listOf(105))
        insertQuery(7, "ibuprofen", weight = 12000, topicIds = listOf(106))
        insertQuery(8, "warfarin", weight = 11000, topicIds = listOf(107))

        val dbManager = mockk<DatabaseManager>(relaxed = true)
        every { dbManager.getUnidexDb() } returns unidexDb
        every { dbManager.getAssetsDb() } returns assetsDb

        searchDao = SearchDao(dbManager)
    }

    @After
    fun tearDown() {
        unidexDb.close()
        assetsDb.close()
    }

    private fun insertReplac(rtype: String, inword: String, replacement: String) {
        unidexDb.useExecute(
            "INSERT INTO replac (rtype, inword, replacmnt) VALUES (?, ?, ?)",
            bind = {
                it.bindText(1, rtype)
                it.bindText(2, inword)
                it.bindText(3, replacement)
            }
        )
    }

    private fun insertTopic(topicId: String, title: String) {
        unidexDb.useExecute(
            "INSERT INTO topic (topic_id, title) VALUES (?, ?)",
            bind = {
                it.bindText(1, topicId)
                it.bindText(2, title)
            }
        )
        assetsDb.useExecute(
            "INSERT INTO topic_asset (id) VALUES (?)",
            bind = { it.bindText(1, topicId) }
        )
    }

    private fun insertQuery(nqid: Int, disp: String, weight: Int, topicIds: List<Int>, hide: String? = null) {
        val d1 = disp.take(1)
        val d2 = disp.take(2)
        val d3 = disp.take(3)
        unidexDb.useExecute(
            "INSERT INTO query (nqid, disp, hide, d1, d2, d3, weight) VALUES (?, ?, ?, ?, ?, ?, ?)",
            bind = {
                it.bindLong(1, nqid.toLong())
                it.bindText(2, disp)
                if (hide != null) it.bindText(3, hide) else it.bindNull(3)
                it.bindText(4, d1)
                it.bindText(5, d2)
                it.bindText(6, d3)
                it.bindLong(7, weight.toLong())
            }
        )
        val blob = ByteArray(2 + topicIds.size * 4)
        blob[0] = 0
        blob[1] = 1
        topicIds.forEachIndexed { idx, tid ->
            val offset = 2 + idx * 4
            blob[offset] = ((tid ushr 24) and 0xFF).toByte()
            blob[offset + 1] = ((tid ushr 16) and 0xFF).toByte()
            blob[offset + 2] = ((tid ushr 8) and 0xFF).toByte()
            blob[offset + 3] = (tid and 0xFF).toByte()
        }
        unidexDb.useExecute(
            "INSERT INTO query_topic (nqid, pref, topic_hits) VALUES (?, 'X', ?)",
            bind = {
                it.bindLong(1, nqid.toLong())
                it.bindBlob(2, blob)
            }
        )
    }

    @Test
    fun `exact query match takes precedence over replac synonym mapping`() {
        val outcome = searchDao.searchTopicsDetailed("a1c")
        assertEquals(SearchDao.SearchMatchType.EXACT, outcome.matchType)
        assertEquals("a1c", outcome.effectiveQuery)
        assertEquals(listOf("100"), outcome.results.map { it["topic_id"] })
    }

    @Test
    fun `replac misspellings synonyms and fillers resolve missed queries`() {
        val typoOutcome = searchDao.searchTopicsDetailed("abces")
        assertEquals(SearchDao.SearchMatchType.NORMALIZED, typoOutcome.matchType)
        assertEquals("abscess", typoOutcome.effectiveQuery)
        assertEquals(listOf("101"), typoOutcome.results.map { it["topic_id"] })

        val synOutcome = searchDao.searchTopicsDetailed("av malformation")
        assertEquals(SearchDao.SearchMatchType.NORMALIZED, synOutcome.matchType)
        assertEquals("arteriovenous malformation", synOutcome.effectiveQuery)
        assertEquals(listOf("102"), synOutcome.results.map { it["topic_id"] })

        val fillerOutcome = searchDao.searchTopicsDetailed("addison disease")
        assertEquals(SearchDao.SearchMatchType.NORMALIZED, fillerOutcome.matchType)
        assertEquals("addison", fillerOutcome.effectiveQuery)
        assertEquals(listOf("103"), fillerOutcome.results.map { it["topic_id"] })
    }

    @Test
    fun `gap tolerant multi-token match resolves pleural eosinophilia without single-token hijacking`() {
        val outcome = searchDao.searchTopicsDetailed("pleural eosinophilia")
        assertEquals(SearchDao.SearchMatchType.MULTI_TOKEN, outcome.matchType)
        assertEquals("pleural fluid eosinophilia", outcome.effectiveQuery)
        assertEquals(listOf("104"), outcome.results.map { it["topic_id"] })
        assertTrue(outcome.droppedTokens.isEmpty())

        val suggestions = searchDao.getSuggestions("pleural eosinophilia")
        assertTrue("pleural fluid eosinophilia" in suggestions)
    }

    @Test
    fun `anchor fallback explicitly reports dropped tokens for multi-entity collision`() {
        val outcome = searchDao.searchTopicsDetailed("warfarin ibuprofen")
        assertEquals(SearchDao.SearchMatchType.ANCHOR_FALLBACK, outcome.matchType)
        assertEquals("ibuprofen", outcome.effectiveQuery)
        assertEquals(listOf("warfarin"), outcome.droppedTokens)
        assertEquals(listOf("106"), outcome.results.map { it["topic_id"] })
    }

    @Test
    fun `getSuggestions applies misspelling corrections`() {
        val suggestions = searchDao.getSuggestions("abces")
        assertTrue("abscess" in suggestions)
    }

    @Test
    fun `findTopicsByTitleTokens does not leak adult topics when non-ALL audience filter is active`() {
        // Topic 108 exists only in topic + topic_asset, with no query row for "rare syndrome"
        insertTopic("108", "Rare adult syndrome management")

        val allOutcome = searchDao.searchTopicsDetailed("rare syndrome", preference = "X")
        assertEquals(SearchDao.SearchMatchType.MULTI_TOKEN, allOutcome.matchType)
        assertEquals(listOf("108"), allOutcome.results.map { it["topic_id"] })

        val patientOutcome = searchDao.searchTopicsDetailed("rare syndrome", preference = "I")
        assertEquals(SearchDao.SearchMatchType.EMPTY, patientOutcome.matchType)
        assertTrue(patientOutcome.results.isEmpty())
    }

    private fun createInMemoryFtsDb(): SQLiteConnection {
        val ftsDb = BundledSQLiteDriver().open(":memory:")
        ftsDb.useExecute(
            """
            CREATE TABLE fts_docs (
                id INTEGER PRIMARY KEY,
                kind INTEGER NOT NULL,
                entity_id TEXT NOT NULL,
                section_id TEXT,
                topic_subtype TEXT NOT NULL,
                topic_title TEXT NOT NULL,
                heading TEXT NOT NULL,
                body TEXT NOT NULL
            )
            """.trimIndent()
        )
        ftsDb.useExecute(
            """
            CREATE VIRTUAL TABLE clinref_fts USING fts5(
                topic_title,
                heading,
                body,
                content='fts_docs',
                content_rowid='id',
                tokenize='porter unicode61 remove_diacritics 2'
            )
            """.trimIndent()
        )
        ftsDb.useExecute(
            """
            CREATE TABLE graphic_topics (
                graphic_id TEXT NOT NULL,
                topic_id TEXT NOT NULL,
                table_label TEXT,
                topic_subtype TEXT,
                PRIMARY KEY (graphic_id, topic_id)
            )
            """.trimIndent()
        )
        return ftsDb
    }

    private fun insertFtsDoc(
        ftsDb: SQLiteConnection,
        id: Long,
        kind: Int,
        entityId: String,
        sectionId: String?,
        subtype: String,
        title: String,
        heading: String,
        body: String
    ) {
        ftsDb.useExecute(
            "INSERT INTO fts_docs (id, kind, entity_id, section_id, topic_subtype, topic_title, heading, body) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            bind = {
                it.bindLong(1, id)
                it.bindLong(2, kind.toLong())
                it.bindText(3, entityId)
                if (sectionId != null) it.bindText(4, sectionId) else it.bindNull(4)
                it.bindText(5, subtype)
                it.bindText(6, title)
                it.bindText(7, heading)
                it.bindText(8, body)
            }
        )
        ftsDb.useExecute(
            "INSERT INTO clinref_fts (rowid, topic_title, heading, body) VALUES (?, ?, ?, ?)",
            bind = {
                it.bindLong(1, id)
                it.bindText(2, title)
                it.bindText(3, heading)
                it.bindText(4, body)
            }
        )
    }

    @Test
    fun `fts5 fallback surfaces matchedSections and matchedTables and resolves graphic parent topics`() {
        val ftsDb = createInMemoryFtsDb()
        try {
            insertTopic("2636", "Management of chronic constipation in adults")
            insertTopic("112420", "Prenatal care: Patient education and safety")
            insertFtsDoc(
                ftsDb, 1L, 1, "2636", "H3894129084", "medical_review",
                "Management of chronic constipation in adults",
                "Optimizing fiber and fluid intake > High-fiber foods",
                "Dietary fiber from fruits, prunes, and vegetables improves constipation."
            )
            insertFtsDoc(
                ftsDb, 2L, 1, "112420", "H3652078498", "medical_review",
                "Prenatal care: Patient education and safety",
                "Constipation",
                "Increasing dietary fiber and fluids is the preferred first-line treatment in pregnancy."
            )
            insertFtsDoc(
                ftsDb, 3L, 2, "122822", null, "graphic_table",
                "Amount of fiber in different foods",
                "Amount of fiber in different foods",
                "Apple (with skin) | 1 medium apple | 4.4 g\nPrunes | 1 cup | 12.4 g"
            )
            insertFtsDoc(
                ftsDb, 4L, 4, "999001", null, "graphic_figure",
                "Dietary fiber digestion diagram",
                "Dietary fiber digestion diagram",
                "Colonic transit illustration"
            )
            ftsDb.useExecute(
                "INSERT INTO graphic_topics (graphic_id, topic_id, table_label, topic_subtype) VALUES ('122822', '2636', 'table 1', 'medical_review')"
            )

            val dbManager = mockk<DatabaseManager>(relaxed = true)
            every { dbManager.getUnidexDb() } returns unidexDb
            every { dbManager.getAssetsDb() } returns assetsDb
            every { dbManager.hasFtsDb() } returns true
            every { dbManager.getFtsDbOrNull() } returns ftsDb
            val hybridDao = SearchDao(dbManager)

            val outcome = hybridDao.searchTopicsDetailed("fiber foods")
            assertEquals(SearchDao.SearchMatchType.FTS_HYBRID, outcome.matchType)
            assertTrue(outcome.results.any { it["topic_id"] == "2636" })
            assertTrue(outcome.matchedSections.any { it.topicId == "2636" && it.sectionId == "H3894129084" })
            assertTrue(outcome.matchedTables.any { it.graphicId == "122822" && it.parentTopicId == "2636" })
            // Non-table media (kind=4) must NOT leak into AI matchedTables
            assertTrue(outcome.matchedTables.none { it.graphicId == "999001" })

            // UI search (includeMedia = true, highlightMatches = true) includes kind=4 media and snippet delimiters
            val uiHits = hybridDao.searchFts("fiber", includeMedia = true, includeSnippets = true, highlightMatches = true)
            assertTrue(uiHits.any { it.kind == 4 && it.entityId == "999001" })
            assertTrue(uiHits.any { it.snippet.contains('\u0001') && it.snippet.contains('\u0002') })
            // AI search hints remain clean plain text without highlight control chars
            assertTrue(outcome.matchedSections.none { it.snippet.contains('\u0001') })

            // Reverse graphic lookup
            val parents = hybridDao.getTopicsForGraphic("122822")
            assertEquals(listOf("2636"), parents.map { it["topic_id"] })

            // Malformed FTS syntax query is safely sanitized without throwing
            val weirdHits = hybridDao.searchFts("fiber: (\"foods\") OR NOT * ^")
            assertTrue(weirdHits.isNotEmpty())
        } finally {
            ftsDb.close()
        }
    }

    @Test
    fun `fts5 resolves query-matching parent for shared table and preserves high raw BM25 basics section`() {
        val ftsDb = createInMemoryFtsDb()
        try {
            insertTopic("83135", "Anal fissure: Medical management")
            insertTopic("16659", "Patient education: Taking medicines during pregnancy (The Basics)")
            insertTopic("112420", "Prenatal care: Patient education and safety")

            insertFtsDoc(
                ftsDb, 1L, 1, "112420", "H3652078498", "medical_review",
                "Prenatal care: Patient education and safety",
                "Constipation",
                "Increasing dietary fiber and fluids is the preferred treatment for constipation in pregnancy."
            )
            insertFtsDoc(
                ftsDb, 2L, 1, "16659", "H6761904", "medical_basics",
                "Patient education: Taking medicines during pregnancy (The Basics)",
                "What can I take to treat constipation?",
                "First, try adding more fiber to your diet for constipation during pregnancy."
            )
            insertFtsDoc(
                ftsDb, 3L, 2, "52349", null, "graphic_table",
                "Amount of fiber in different foods",
                "Amount of fiber in different foods",
                "Prunes | 1 cup | 12.4 g | fiber constipation pregnancy"
            )
            ftsDb.useExecute(
                "INSERT INTO graphic_topics (graphic_id, topic_id, table_label, topic_subtype) VALUES ('52349', '83135', 'table 1', 'medical_review')"
            )
            ftsDb.useExecute(
                "INSERT INTO graphic_topics (graphic_id, topic_id, table_label, topic_subtype) VALUES ('52349', '16659', 'table 1', 'medical_basics')"
            )

            val dbManager = mockk<DatabaseManager>(relaxed = true)
            every { dbManager.getUnidexDb() } returns unidexDb
            every { dbManager.getAssetsDb() } returns assetsDb
            every { dbManager.hasFtsDb() } returns true
            every { dbManager.getFtsDbOrNull() } returns ftsDb
            val hybridDao = SearchDao(dbManager)

            val outcome = hybridDao.searchTopicsDetailed("fiber constipation pregnancy")
            assertTrue(outcome.matchedSections.any { it.topicId == "16659" && it.sectionId == "H6761904" })
            val tableHint = outcome.matchedTables.firstOrNull { it.graphicId == "52349" }
            assertEquals("16659", tableHint?.parentTopicId)
        } finally {
            ftsDb.close()
        }
    }
}
