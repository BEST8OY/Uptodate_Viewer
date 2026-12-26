package com.clinref.app.data.pathways

import com.clinref.app.data.DatabaseManager
import com.clinref.app.domain.pathways.PathwayDocument
import com.clinref.app.domain.pathways.PathwayHtmlSanitizer
import com.clinref.app.domain.pathways.PathwaySummaryItem
import com.clinref.app.domain.pathways.PathwayTocEntry
import com.clinref.app.domain.pathways.PathwayTocSpecialty
import com.clinref.app.domain.pathways.normalizePathwayId
import com.clinref.shared.db.useQuery
import com.clinref.shared.db.useQueryFirstOrNull

/**
 * Raw SQLite DAO for the optional `utdpathways.db` database.
 *
 * Important DB schema facts (empirically audited across all rows):
 * - `TOC.leaf = 1` marks specialty folders (`parentId = 0`, `docId = 0`).
 * - `TOC.leaf = 0` marks pathway entries (`docId != 0`).
 * - `Docs` contains 127 rows across 65 unique `path` values (same pathway listed under
 *   multiple specialties); content and title are identical across duplicates.
 * - `spell` uses `spellfix1`, which is NOT bundled in `BundledSQLiteDriver`, so we never
 *   query `spell` or FTS4 tables directly.
 */
class PathwayDao(
    private val dbManager: DatabaseManager
) {
    private val pathwayIdRegex = Regex("""(\d+)\.html$""")

    fun isAvailable(): Boolean = dbManager.hasPathwaysDb()

    fun getTocSpecialties(): List<PathwayTocSpecialty> {
        val db = dbManager.getPathwaysDbOrNull() ?: return emptyList()
        val folders = db.useQuery(
            "SELECT id, name FROM TOC WHERE parentId = 0 ORDER BY name COLLATE NOCASE ASC"
        ) { stmt ->
            stmt.getLong(0).toInt() to stmt.getText(1)
        }
        val folderNames = folders.toMap()
        val entries = db.useQuery(
            """
            SELECT t.id, t.docId, t.name, t.parentId, d.path
            FROM TOC t
            INNER JOIN Docs d ON d.id = t.docId
            WHERE t.parentId != 0 AND t.docId > 0
            ORDER BY t.name COLLATE NOCASE ASC
            """.trimIndent()
        ) { stmt ->
            val tocId = stmt.getLong(0).toInt()
            val docId = stmt.getLong(1).toInt()
            val title = stmt.getText(2)
            val parentId = stmt.getLong(3).toInt()
            val path = stmt.getText(4)
            PathwayTocEntry(
                tocId = tocId,
                docId = docId,
                pathwayId = extractPathwayId(path, docId.toString()),
                title = PathwayHtmlSanitizer.stripToPlainText(title),
                path = path,
                specialtyId = parentId,
                specialtyName = folderNames[parentId].orEmpty()
            )
        }
        val bySpecialty = entries.groupBy { it.specialtyId }
        return folders.mapNotNull { (id, name) ->
            val items = bySpecialty[id].orEmpty().sortedBy { it.title.lowercase() }
            if (items.isEmpty()) null else PathwayTocSpecialty(id = id, name = name, pathways = items)
        }
    }

    fun getCanonicalPathways(): List<PathwaySummaryItem> {
        val db = dbManager.getPathwaysDbOrNull() ?: return emptyList()
        val rows = db.useQuery(
            """
            SELECT MIN(d.id), d.title, d.path
            FROM Docs d
            GROUP BY d.path
            ORDER BY d.title COLLATE NOCASE ASC
            """.trimIndent()
        ) { stmt ->
            val docId = stmt.getLong(0).toInt()
            val title = stmt.getText(1)
            val path = stmt.getText(2)
            Triple(docId, title, path)
        }
        val specialtyMap = db.useQuery(
            """
            SELECT d.path, s.name
            FROM TOC t
            INNER JOIN TOC s ON s.id = t.parentId
            INNER JOIN Docs d ON d.id = t.docId
            WHERE t.parentId != 0 AND t.docId > 0
            """.trimIndent()
        ) { stmt ->
            stmt.getText(0) to stmt.getText(1)
        }.groupBy(keySelector = { it.first }, valueTransform = { it.second })

        return rows.map { (docId, title, path) ->
            PathwaySummaryItem(
                docId = docId,
                pathwayId = extractPathwayId(path, docId.toString()),
                title = PathwayHtmlSanitizer.stripToPlainText(title),
                path = path,
                specialties = specialtyMap[path].orEmpty().distinct().sorted()
            )
        }.sortedBy { it.title.lowercase() }
    }

    fun searchPathways(query: String): List<PathwaySummaryItem> {
        val trimmed = query.trim()
        val all = getCanonicalPathways()
        if (trimmed.isEmpty()) return all
        val tokens = trimmed.lowercase().split(Regex("""\s+""")).filter { it.isNotEmpty() }
        return all.filter { item ->
            val haystack = buildString {
                append(item.title.lowercase())
                append(' ')
                append(item.pathwayId)
                if (item.specialties.isNotEmpty()) {
                    append(' ')
                    item.specialties.forEach { append(it.lowercase()).append(' ') }
                }
            }
            tokens.all { haystack.contains(it) }
        }
    }

    fun getRawDocHtmlByPathwayId(pathwayId: String): String? {
        val db = dbManager.getPathwaysDbOrNull() ?: return null
        val normalized = normalizePathwayId(pathwayId)
        if (normalized.isEmpty()) return null
        val escapedLike = normalized
            .replace("\\", "\\\\")
            .replace("%", "\\%")
            .replace("_", "\\_")
        return db.useQueryFirstOrNull(
            "SELECT doc FROM Docs WHERE path = ? LIMIT 1",
            bind = { it.bindText(1, "base/$normalized.html") }
        ) { stmt -> stmt.getText(0) }
            ?: db.useQueryFirstOrNull(
                "SELECT doc FROM Docs WHERE path LIKE ? ESCAPE '\\' LIMIT 1",
                bind = { it.bindText(1, "%/$escapedLike.html") }
            ) { stmt -> stmt.getText(0) }
    }

    fun getAllCanonicalDocs(): List<Pair<String, String>> {
        val db = dbManager.getPathwaysDbOrNull() ?: return emptyList()
        return db.useQuery(
            "SELECT path, doc FROM Docs GROUP BY path ORDER BY path ASC"
        ) { stmt ->
            stmt.getText(0) to stmt.getText(1)
        }
    }

    fun getPathwayDocument(pathwayId: String): PathwayDocument? {
        val raw = getRawDocHtmlByPathwayId(pathwayId) ?: return null
        return PathwayDocumentParser.parseFromDocHtml(raw)
    }

    fun getAvailablePathwayIds(): Set<String> {
        val db = dbManager.getPathwaysDbOrNull() ?: return emptySet()
        return db.useQuery("SELECT DISTINCT path FROM Docs") { stmt ->
            extractPathwayId(stmt.getText(0), "")
        }.filter { it.isNotEmpty() }.toSet()
    }

    fun hasTopicAsset(topicId: String): Boolean {
        val numeric = topicId.trim().toLongOrNull() ?: return false
        return try {
            val db = dbManager.getAssetsDb()
            db.useQueryFirstOrNull(
                "SELECT 1 FROM topic_asset WHERE id = ? LIMIT 1",
                bind = { it.bindLong(1, numeric) }
            ) { true } ?: false
        } catch (_: Exception) {
            false
        }
    }

    fun hasGraphicAsset(graphicId: String): Boolean {
        val numeric = graphicId.trim().toLongOrNull() ?: return false
        return try {
            val db = dbManager.getAssetsDb()
            db.useQueryFirstOrNull(
                "SELECT 1 FROM graphic_asset WHERE id = ? LIMIT 1",
                bind = { it.bindLong(1, numeric) }
            ) { true } ?: false
        } catch (_: Exception) {
            false
        }
    }

    private fun extractPathwayId(path: String, fallback: String): String {
        return pathwayIdRegex.find(path.trim())?.groupValues?.get(1) ?: fallback
    }
}
