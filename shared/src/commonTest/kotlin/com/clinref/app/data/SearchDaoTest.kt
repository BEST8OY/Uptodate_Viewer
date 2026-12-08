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
}
