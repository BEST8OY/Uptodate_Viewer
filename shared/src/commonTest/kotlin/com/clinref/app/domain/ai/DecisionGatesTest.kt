package com.clinref.app.domain.ai

import com.clinref.app.data.MatchedSectionHint
import com.clinref.app.data.MatchedTableHint
import com.clinref.app.data.OutlineGraphicItem
import com.clinref.app.data.OutlineSectionItem
import com.clinref.app.data.RelatedTopicItem
import com.clinref.app.data.SearchResultTopicItem
import com.clinref.app.data.SearchTopicsResponse
import com.clinref.app.data.TopicOverviewResponse
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DecisionGatesTest {

    private val json = AiJsonUtils.json

    @Test
    fun `rankSearchCandidates scores topics sorts descending and respects thresholds and fallback`() = runTest {
        val candidates = listOf(
            SearchResultTopicItem(id = "Topic-1", title = "General headache"),
            SearchResultTopicItem(id = "Topic-2", title = "Cluster headache acute treatment"),
            SearchResultTopicItem(id = "Topic-3", title = "Sumatriptan drug monograph", type = "drug")
        )

        val transport = DecisionTransport { reqJson ->
            val qs = json.parseToJsonElement(reqJson).jsonObject["questions"]!!.jsonObject
            val answers = buildJsonObject {
                put(
                    "requires_drug_monograph",
                    buildJsonObject { put("type", "noul"); put("noul", 0.82); put("confidence", 0.9) }
                )
                put(
                    "requires_table_data",
                    buildJsonObject { put("type", "noul"); put("noul", 0.40); put("confidence", 0.8) }
                )
                qs.keys.filter { it.startsWith("topic_") }.forEach { key ->
                    val s = when {
                        key.contains("Topic-2") -> 2.85
                        key.contains("Topic-3") -> 2.10
                        else -> 0.60
                    }
                    put(
                        key,
                        buildJsonObject {
                            put("type", "score")
                            put("score", s)
                            put("legend", buildJsonObject { put("0", "0"); put("1", "1"); put("2", "2"); put("3", "3") })
                            put("confidence", 0.85)
                        }
                    )
                }
            }
            json.encodeToString(
                JsonObject.serializer(),
                buildJsonObject {
                    put("answers", answers)
                    put("usage", buildJsonObject { put("total_input_tokens", 320); put("total_tokens", 320) })
                }
            )
        }

        val client = DecisionClient(transport)
        val res = DecisionGates.rankSearchCandidates(
            client = client,
            question = "Dose of subcutaneous sumatriptan for cluster headache?",
            patientProfileText = "Age 35y, male",
            query = "cluster headache sumatriptan",
            candidates = candidates
        )

        assertTrue(res.ok)
        assertTrue(res.requiresDrugMonograph)
        assertFalse(res.requiresTableData)
        assertEquals(listOf("Topic-2", "Topic-3", "Topic-1"), res.rankedTopics.map { it.id })
        assertEquals(listOf("Topic-2", "Topic-3"), res.topTopics.map { it.id })
        assertEquals(320, res.usage.totalInputTokens)

        // No candidate passes strict threshold -> topTopics stays empty (do not nudge Stage 1 with low-scoring topics)
        val strictRes = DecisionGates.rankSearchCandidates(
            client = client,
            question = "Dose?",
            patientProfileText = "",
            query = "cluster headache",
            candidates = candidates,
            config = DecisionConfig(topicScoreThreshold = 2.95)
        )
        assertTrue(strictRes.topTopics.isEmpty())
        assertEquals(3, strictRes.rankedTopics.size)
    }

    @Test
    fun `rankSearchCandidates returns empty success with 0 calls on empty candidates`() = runTest {
        var calls = 0
        val client = DecisionClient(DecisionTransport { calls++; "{}" })
        val res = DecisionGates.rankSearchCandidates(
            client = client,
            question = "Test",
            patientProfileText = "",
            query = "nothing",
            candidates = emptyList()
        )
        assertTrue(res.ok)
        assertEquals(0, calls)
    }

    @Test
    fun `rankOverviewItems skips calculator topics with zero calls`() = runTest {
        var calls = 0
        val client = DecisionClient(DecisionTransport { calls++; "{}" })
        val calcOverview = TopicOverviewResponse(
            topicId = "Topic-Calc-1",
            title = "CrCl Calculator",
            topicType = "calc",
            sections = listOf(OutlineSectionItem("S1", "Formula")),
            markdown = "CrCl = ..."
        )

        val res = DecisionGates.rankOverviewItems(
            client = client,
            question = "Calculate CrCl",
            patientProfileText = "",
            overview = calcOverview
        )
        assertTrue(res.ok)
        assertEquals(0, calls)
        assertTrue(res.recommendedSectionIds.isEmpty())
        assertEquals(1, res.rankedSections.size)
        assertEquals("FULL", res.rankedSections[0].id)
        assertEquals(3.0, res.rankedSections[0].score, 0.001)
    }

    @Test
    fun `rankOverviewItems filters non-table graphics enforces limits and skips drug monograph check for drug topics`() = runTest {
        var capturedKeys: Set<String> = emptySet()
        val transport = DecisionTransport { reqJson ->
            val qs = json.parseToJsonElement(reqJson).jsonObject["questions"]!!.jsonObject
            capturedKeys = qs.keys
            val answers = buildJsonObject {
                qs.keys.forEach { key ->
                    if (key == "needs_drug_monograph") {
                        put(key, buildJsonObject { put("type", "noul"); put("noul", 0.90); put("confidence", 0.9) })
                    } else {
                        val score = when {
                            key.endsWith("_S10") || key.endsWith("_G_TBL") || key.endsWith("_REL_1") -> 2.7
                            key.endsWith("_S11") -> 2.2
                            else -> 0.5
                        }
                        put(
                            key,
                            buildJsonObject {
                                put("type", "score")
                                put("score", score)
                                put("legend", buildJsonObject { put("0", "0"); put("1", "1"); put("2", "2"); put("3", "3") })
                                put("confidence", 0.9)
                            }
                        )
                    }
                }
            }
            json.encodeToString(
                JsonObject.serializer(),
                buildJsonObject {
                    put("answers", answers)
                    put("usage", buildJsonObject { put("total_input_tokens", 500) })
                }
            )
        }

        val sections = (1..165).map { idx ->
            OutlineSectionItem(id = "S$idx", title = "Section $idx", level = if (idx == 10) 2 else 1, parentId = if (idx == 10) "S1" else null)
        }
        val graphics = listOf(
            OutlineGraphicItem(id = "G_PHOTO", title = "Skin Rash Photo", isTable = false),
            OutlineGraphicItem(id = "G_TBL", title = "Antibiotic Dosing Table", isTable = true)
        )
        val related = (1..35).map { idx -> RelatedTopicItem(id = "REL_$idx", title = "Related $idx") }

        val diseaseOverview = TopicOverviewResponse(
            topicId = "Topic-CAP",
            title = "Community-acquired pneumonia",
            topicType = "medical",
            sections = sections,
            graphics = graphics,
            relatedTopics = related
        )

        val client = DecisionClient(transport)
        val res = DecisionGates.rankOverviewItems(
            client = client,
            question = "Outpatient CAP dose?",
            patientProfileText = "",
            overview = diseaseOverview
        )

        assertTrue(res.ok)
        assertTrue(res.needsDrugMonograph)
        assertTrue("needs_drug_monograph" in capturedKeys)
        assertEquals(minOf(sections.size, DecisionConfig.MAX_OUTLINE_SECTIONS_TO_SCORE), capturedKeys.count { it.startsWith("sec_") })
        assertEquals(1, capturedKeys.count { it.startsWith("gfx_") })
        assertEquals(25, capturedKeys.count { it.startsWith("rel_") })
        assertFalse(capturedKeys.any { it.contains("G_PHOTO") })
        assertEquals(listOf("S10", "S11"), res.recommendedSectionIds)
        assertEquals(listOf("G_TBL"), res.recommendedGraphicIds)
        assertEquals(listOf("REL_1"), res.recommendedRelatedTopics.map { it.id })

        // Drug topic should skip needs_drug_monograph question
        val drugOverview = diseaseOverview.copy(topicType = "drug", relatedTopics = emptyList())
        val drugRes = DecisionGates.rankOverviewItems(
            client = client,
            question = "Renal adjustment?",
            patientProfileText = "",
            overview = drugOverview
        )
        assertFalse("needs_drug_monograph" in capturedKeys)
        assertFalse(drugRes.needsDrugMonograph)
    }

    @Test
    fun `injectRerankIntoToolJson injects decisionRerank metadata and skips error payloads`() {
        val searchJson = json.encodeToString(
            SearchTopicsResponse(
                query = "sepsis",
                results = listOf(SearchResultTopicItem("T1", "Sepsis management"))
            )
        )
        val searchRerank = SearchRerankResult(
            topTopics = listOf(RankedItem(id = "T1", title = "Sepsis management", score = 2.9)),
            requiresDrugMonograph = true,
            requiresTableData = false,
            ok = true
        )
        val enrichedSearch = DecisionGates.injectSearchRerankIntoJson(searchJson, searchRerank, json)
        val searchObj = json.parseToJsonElement(enrichedSearch).jsonObject
        val rerankBlock = searchObj["decisionRerank"]!!.jsonObject
        assertEquals("T1", rerankBlock["topTopics"]!!.jsonArray[0].jsonObject["id"]?.jsonPrimitive?.contentOrNull)
        assertTrue(rerankBlock["requiresDrugMonograph"]?.jsonPrimitive?.booleanOrNull == true)
        assertTrue(rerankBlock["hint"]?.jsonPrimitive?.contentOrNull?.contains("T1") == true)

        val overviewJson = json.encodeToString(TopicOverviewResponse(topicId = "T1", title = "Sepsis"))
        val overviewRerank = OverviewRerankResult(
            topicId = "T1",
            topicTitle = "Sepsis",
            recommendedSectionIds = listOf("S2", "S5"),
            recommendedGraphicIds = listOf("G9"),
            ok = true
        )
        val enrichedOverview = DecisionGates.injectOverviewRerankIntoJson(
            toolJson = overviewJson,
            rerank = overviewRerank,
            autoPrefetched = true,
            prefetchedSectionsMarkdown = "Empiric vancomycin plus piperacillin-tazobactam",
            prefetchedTablesMarkdown = "| Drug | Dose |",
            json = json
        )
        val ovBlock = json.parseToJsonElement(enrichedOverview).jsonObject["decisionRerank"]!!.jsonObject
        assertEquals(true, ovBlock["autoPrefetched"]?.jsonPrimitive?.booleanOrNull)

        val errorJson = """{"error":"Topic not found"}"""
        assertEquals(errorJson, DecisionGates.injectSearchRerankIntoJson(errorJson, searchRerank, json))
        assertNull(json.parseToJsonElement(errorJson).jsonObject["decisionRerank"])
    }

    @Test
    fun `injectOverviewRerankIntoJson does not emit low relevance hint for calculator topics`() {
        val calcOverviewJson = json.encodeToString(
            TopicOverviewResponse(
                topicId = "Topic-Calc-1",
                title = "CrCl Calculator",
                topicType = "calc",
                markdown = "CrCl = ..."
            )
        )
        val calcRerank = OverviewRerankResult(
            topicId = "Topic-Calc-1",
            topicTitle = "CrCl Calculator",
            rankedSections = listOf(RankedItem(id = "FULL", title = "CrCl Calculator", score = 3.0)),
            recommendedSectionIds = emptyList(),
            ok = true
        )
        val enriched = DecisionGates.injectOverviewRerankIntoJson(
            toolJson = calcOverviewJson,
            rerank = calcRerank,
            autoPrefetched = true,
            json = json
        )
        val block = json.parseToJsonElement(enriched).jsonObject["decisionRerank"]!!.jsonObject
        val hint = block["hint"]?.jsonPrimitive?.contentOrNull.orEmpty()
        assertFalse(hint.contains("low relevance (<1.0)"))
    }

    @Test
    fun `rankOverviewItems default limits allow up to 10 sections and 4 tables`() = runTest {
        val transport = DecisionTransport { reqJson ->
            val qs = json.parseToJsonElement(reqJson).jsonObject["questions"]!!.jsonObject
            val answers = buildJsonObject {
                qs.keys.forEach { key ->
                    if (key == "needs_drug_monograph") {
                        put(key, buildJsonObject { put("type", "noul"); put("noul", 0.2); put("confidence", 0.9) })
                    } else {
                        put(
                            key,
                            buildJsonObject {
                                put("type", "score")
                                put("score", 2.6)
                                put("legend", buildJsonObject { put("0", "0"); put("1", "1"); put("2", "2"); put("3", "3") })
                                put("confidence", 0.9)
                            }
                        )
                    }
                }
            }
            json.encodeToString(
                JsonObject.serializer(),
                buildJsonObject {
                    put("answers", answers)
                    put("usage", buildJsonObject { put("total_input_tokens", 120) })
                }
            )
        }

        val overview = TopicOverviewResponse(
            topicId = "Topic-Large",
            title = "Large Topic",
            topicType = "medical",
            sections = (1..22).map { OutlineSectionItem("S$it", "Section $it") },
            graphics = (1..10).map { OutlineGraphicItem("G$it", "Table $it", isTable = true) }
        )

        val res = DecisionGates.rankOverviewItems(
            client = DecisionClient(transport),
            question = "Full management and dosing?",
            patientProfileText = "",
            overview = overview
        )

        assertTrue(res.ok)
        assertEquals(19, res.recommendedSectionIds.size)
        assertEquals(4, res.recommendedGraphicIds.size)
    }

    @Test
    fun `rankOverviewItems does not penalize parent if child does not meet sectionScoreThreshold`() = runTest {
        val overview = TopicOverviewResponse(
            topicId = "Topic-ParentChild",
            title = "Hypertension Management",
            topicType = "medical",
            sections = listOf(
                OutlineSectionItem(id = "sec-parent", title = "Initial Blood Pressure Management", level = 1),
                OutlineSectionItem(id = "sec-child", title = "Lifestyle Modifications", level = 2, parentId = "sec-parent")
            )
        )

        // Parent scores 1.9 (passes threshold 1.8), Child scores 1.6 (fails threshold 1.8)
        val transport = DecisionTransport { reqJson ->
            val qs = json.parseToJsonElement(reqJson).jsonObject["questions"]!!.jsonObject
            val answers = buildJsonObject {
                put("is_topic_relevant", buildJsonObject { put("type", "noul"); put("noul", 0.95); put("confidence", 0.9) })
                qs.keys.filter { it.startsWith("sec_") }.forEach { key ->
                    val s = if (key.contains("parent")) 1.9 else 1.6
                    put(
                        key,
                        buildJsonObject {
                            put("type", "score")
                            put("score", s)
                            put("confidence", 0.9)
                        }
                    )
                }
            }
            json.encodeToString(
                JsonObject.serializer(),
                buildJsonObject {
                    put("answers", answers)
                    put("usage", buildJsonObject { put("total_input_tokens", 80) })
                }
            )
        }

        val res = DecisionGates.rankOverviewItems(
            client = DecisionClient(transport),
            question = "How to treat hypertension?",
            patientProfileText = "",
            overview = overview,
            config = DecisionConfig(sectionScoreThreshold = 1.8)
        )

        assertTrue(res.ok)
        // Parent must be retained and recommended because child failed the threshold and was dropped
        assertEquals(listOf("sec-parent"), res.recommendedSectionIds)
    }

    @Test
    fun `injectOverviewRerankIntoJson suppresses related topic hints unless needsRelatedTopic is true`() {
        val overviewJson = json.encodeToString(TopicOverviewResponse(topicId = "T1", title = "AFib"))
        val rerank = OverviewRerankResult(
            topicId = "T1",
            topicTitle = "AFib",
            recommendedSectionIds = listOf("S1"),
            recommendedRelatedTopics = listOf(RankedItem(id = "REL_1", title = "AFib in Pregnancy", score = 2.1)),
            ok = true
        )

        val suppressed = DecisionGates.injectOverviewRerankIntoJson(
            toolJson = overviewJson,
            rerank = rerank,
            needsRelatedTopic = false,
            json = json
        )
        val suppressedBlock = json.parseToJsonElement(suppressed).jsonObject["decisionRerank"]!!.jsonObject
        val suppressedHint = suppressedBlock["hint"]?.jsonPrimitive?.contentOrNull.orEmpty()
        assertFalse(suppressedHint.contains("Promising related topics"))
        assertEquals(0, suppressedBlock["recommendedRelatedTopics"]!!.jsonArray.size)

        val enabled = DecisionGates.injectOverviewRerankIntoJson(
            toolJson = overviewJson,
            rerank = rerank,
            needsRelatedTopic = true,
            json = json
        )
        val enabledBlock = json.parseToJsonElement(enabled).jsonObject["decisionRerank"]!!.jsonObject
        val enabledHint = enabledBlock["hint"]?.jsonPrimitive?.contentOrNull.orEmpty()
        assertTrue(enabledHint.contains("Promising related topics"))
        assertEquals(1, enabledBlock["recommendedRelatedTopics"]!!.jsonArray.size)
    }

    @Test
    fun `buildPrefetchedDigest summarizes sections and tables within maxChars`() {
        val secMd = """
            === Section: S1 ===
            Empiric therapy includes vancomycin plus piperacillin-tazobactam within 1 hour.

            === Section: S2 ===
            Adjust vancomycin trough levels based on renal clearance.
        """.trimIndent()
        val tblMd = """
            ### Graphic Table: Empiric Dosing
            | Agent | Dose |
            | Vancomycin | 15 mg/kg |
        """.trimIndent()

        val digest = DecisionGates.buildPrefetchedDigest(secMd, tblMd, maxChars = 400)
        requireNotNull(digest)
        assertTrue(digest.contains("S1"))
        assertTrue(digest.contains("S2"))
        assertTrue(digest.contains("Empiric Dosing"))
        assertTrue(digest.length <= 401)
    }

    @Test
    fun `rankOverviewItems includes H1 headings beyond 15 in overviewDigest`() = runTest {
        var capturedInputText = ""
        val transport = DecisionTransport { reqJson ->
            val root = json.parseToJsonElement(reqJson).jsonObject
            capturedInputText = root["input"]!!.jsonArray.joinToString("\n") {
                it.jsonObject["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
            }
            val qs = root["questions"]!!.jsonObject
            val answers = buildJsonObject {
                qs.keys.forEach { k ->
                    if (k == "is_topic_relevant" || k == "needs_drug_monograph") {
                        put(k, buildJsonObject { put("type", "noul"); put("noul", 0.5); put("confidence", 0.9) })
                    } else {
                        put(k, buildJsonObject { put("type", "score"); put("score", 2.0); put("confidence", 0.9) })
                    }
                }
            }
            json.encodeToString(
                JsonObject.serializer(),
                buildJsonObject {
                    put("answers", answers)
                    put("usage", buildJsonObject { put("total_input_tokens", 100) })
                }
            )
        }

        val overview = TopicOverviewResponse(
            topicId = "Drug-Long",
            title = "Long Drug Monograph",
            topicType = "drug",
            sections = (1..25).map { idx ->
                OutlineSectionItem(id = "H$idx", title = "Heading $idx", level = 1)
            },
            graphics = listOf(
                OutlineGraphicItem(id = "G_DOSING", title = "Empiric IV Antimicrobial Dosing", isTable = true),
                OutlineGraphicItem(id = "G_IMG", title = "Rash Photo", isTable = false)
            )
        )

        val res = DecisionGates.rankOverviewItems(
            client = DecisionClient(transport),
            question = "Renal dosing?",
            patientProfileText = "",
            overview = overview
        )

        assertTrue(res.ok)
        assertTrue(capturedInputText.contains("- Heading 16"))
        assertTrue(capturedInputText.contains("- Heading 25"))
        assertTrue(capturedInputText.contains("Available Tables:"))
        assertTrue(capturedInputText.contains("- Empiric IV Antimicrobial Dosing"))
        assertFalse(capturedInputText.contains("Rash Photo"))
    }

    @Test
    fun `injectOverviewRerankIntoJson prunes low-scoring sections even when autoPrefetched is false`() {
        val overview = TopicOverviewResponse(
            topicId = "T_Large",
            title = "Large Topic",
            sections = (1..20).map { idx -> OutlineSectionItem(id = "S$idx", title = "Section $idx") }
        )
        val rerank = OverviewRerankResult(
            topicId = "T_Large",
            topicTitle = "Large Topic",
            rankedSections = (1..20).map { idx ->
                RankedItem(id = "S$idx", title = "Section $idx", score = if (idx <= 3) 2.5 else 0.4)
            },
            recommendedSectionIds = listOf("S1", "S2", "S3"),
            ok = true
        )

        val enriched = DecisionGates.injectOverviewRerankIntoJson(
            toolJson = json.encodeToString(overview),
            rerank = rerank,
            autoPrefetched = false,
            json = json
        )
        val parsed = json.parseToJsonElement(enriched).jsonObject
        val keptIds = parsed["sections"]!!.jsonArray.mapNotNull {
            it.jsonObject["id"]?.jsonPrimitive?.contentOrNull
        }
        assertEquals(listOf("S1", "S2", "S3"), keptIds)
    }

    @Test
    fun `rankOverviewItems pins Summary and Recommendations as +1 bonus slot and includes summaryContent in digest`() = runTest {
        var capturedInput = ""
        val transport = DecisionTransport { reqJson ->
            val root = json.parseToJsonElement(reqJson).jsonObject
            capturedInput = root["input"]!!.jsonArray.joinToString("\n") {
                it.jsonObject["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
            }
            val qs = root["questions"]!!.jsonObject
            val answers = buildJsonObject {
                qs.keys.forEach { k ->
                    when (k) {
                        "is_topic_relevant" -> put(k, buildJsonObject { put("type", "noul"); put("noul", 0.90); put("confidence", 0.9) })
                        "needs_drug_monograph" -> put(k, buildJsonObject { put("type", "noul"); put("noul", 0.10); put("confidence", 0.9) })
                        else -> {
                            // 22 body sections pass >= 1.8 (capped at 19); Summary & Recommendations scores 1.2
                            val score = if (k.contains("H_SR")) 1.2 else 2.5
                            put(k, buildJsonObject { put("type", "score"); put("score", score); put("confidence", 0.9) })
                        }
                    }
                }
            }
            json.encodeToString(
                JsonObject.serializer(),
                buildJsonObject {
                    put("answers", answers)
                    put("usage", buildJsonObject { put("total_input_tokens", 100) })
                }
            )
        }

        val sections = (1..22).map { idx ->
            OutlineSectionItem(id = "H$idx", title = "Body Section $idx", level = 1)
        } + OutlineSectionItem(id = "H_SR", title = "SUMMARY AND RECOMMENDATIONS", level = 1)

        val overview = TopicOverviewResponse(
            topicId = "Med-1",
            title = "Medical Topic",
            topicType = "medical",
            sections = sections
        )

        val res = DecisionGates.rankOverviewItems(
            client = DecisionClient(transport),
            question = "Management?",
            patientProfileText = "",
            overview = overview,
            summaryContent = "=== Section: H_SR ===\nWe suggest systemic glucocorticoids (See 'Glucocorticoids' above)."
        )

        assertTrue(res.ok)
        assertEquals(20, res.recommendedSectionIds.size)
        assertEquals("H_SR", res.recommendedSectionIds.last())
        assertTrue(capturedInput.contains("Summary and Recommendations:\nWe suggest systemic glucocorticoids (See 'Glucocorticoids' above)."))
        assertFalse(capturedInput.contains("=== Section: H_SR ==="))
    }

    @Test
    fun `rankOverviewItems keeps top 19 non-summary sections plus Summary and Recommendations even when S&R ranks first`() = runTest {
        val transport = DecisionTransport { reqJson ->
            val qs = json.parseToJsonElement(reqJson).jsonObject["questions"]!!.jsonObject
            val answers = buildJsonObject {
                qs.keys.forEach { k ->
                    when (k) {
                        "is_topic_relevant" -> put(k, buildJsonObject { put("type", "noul"); put("noul", 0.95); put("confidence", 0.9) })
                        "needs_drug_monograph" -> put(k, buildJsonObject { put("type", "noul"); put("noul", 0.10); put("confidence", 0.9) })
                        else -> {
                            // Summary & Recommendations scores highest (3.0); 22 body sections also pass >= 1.8
                            val score = if (k.contains("H_SR")) 3.0 else 2.5
                            put(k, buildJsonObject { put("type", "score"); put("score", score); put("confidence", 0.9) })
                        }
                    }
                }
            }
            json.encodeToString(
                JsonObject.serializer(),
                buildJsonObject {
                    put("answers", answers)
                    put("usage", buildJsonObject { put("total_input_tokens", 100) })
                }
            )
        }

        val sections = listOf(OutlineSectionItem(id = "H_SR", title = "SUMMARY AND RECOMMENDATIONS", level = 1)) +
            (1..22).map { idx -> OutlineSectionItem(id = "H$idx", title = "Body Section $idx", level = 1) }

        val overview = TopicOverviewResponse(
            topicId = "Med-2",
            title = "Medical Topic",
            topicType = "medical",
            sections = sections
        )

        val res = DecisionGates.rankOverviewItems(
            client = DecisionClient(transport),
            question = "Management?",
            patientProfileText = "",
            overview = overview
        )

        assertTrue(res.ok)
        assertEquals(20, res.recommendedSectionIds.size)
        assertEquals((1..19).map { "H$it" } + "H_SR", res.recommendedSectionIds)
    }

    @Test
    fun `rankOverviewItems still returns Summary and Recommendations when it is the only passing section`() = runTest {
        val transport = DecisionTransport { reqJson ->
            val qs = json.parseToJsonElement(reqJson).jsonObject["questions"]!!.jsonObject
            val answers = buildJsonObject {
                qs.keys.forEach { k ->
                    when (k) {
                        "is_topic_relevant" -> put(k, buildJsonObject { put("type", "noul"); put("noul", 0.90); put("confidence", 0.9) })
                        "needs_drug_monograph" -> put(k, buildJsonObject { put("type", "noul"); put("noul", 0.10); put("confidence", 0.9) })
                        else -> {
                            val score = if (k.contains("H_SR")) 2.4 else 0.7
                            put(k, buildJsonObject { put("type", "score"); put("score", score); put("confidence", 0.9) })
                        }
                    }
                }
            }
            json.encodeToString(
                JsonObject.serializer(),
                buildJsonObject {
                    put("answers", answers)
                    put("usage", buildJsonObject { put("total_input_tokens", 100) })
                }
            )
        }

        val sections = listOf(
            OutlineSectionItem(id = "H1", title = "Body Section 1", level = 1),
            OutlineSectionItem(id = "H_SR", title = "SUMMARY AND RECOMMENDATIONS", level = 1)
        )
        val overview = TopicOverviewResponse(
            topicId = "Med-3",
            title = "Medical Topic",
            topicType = "medical",
            sections = sections
        )

        val res = DecisionGates.rankOverviewItems(
            client = DecisionClient(transport),
            question = "Management?",
            patientProfileText = "",
            overview = overview
        )

        assertTrue(res.ok)
        assertEquals(listOf("H_SR"), res.recommendedSectionIds)
    }

    @Test
    fun `rankSearchCandidates includes matchedTables and matchedSections hints in candidate context`() = runTest {
        var capturedPrompt = ""
        val transport = DecisionTransport { reqJson ->
            capturedPrompt = reqJson
            val qs = json.parseToJsonElement(reqJson).jsonObject["questions"]!!.jsonObject
            val answers = buildJsonObject {
                put("requires_drug_monograph", buildJsonObject { put("type", "noul"); put("noul", 0.1); put("confidence", 0.9) })
                put("requires_table_data", buildJsonObject { put("type", "noul"); put("noul", 0.9); put("confidence", 0.9) })
                qs.keys.filter { it.startsWith("topic_") }.forEach { key ->
                    put(key, buildJsonObject {
                        put("type", "score")
                        put("score", 2.8)
                        put("legend", buildJsonObject { put("0", "0"); put("1", "1"); put("2", "2"); put("3", "3") })
                        put("confidence", 0.9)
                    })
                }
            }
            json.encodeToString(JsonObject.serializer(), buildJsonObject { put("answers", answers) })
        }

        val res = DecisionGates.rankSearchCandidates(
            client = DecisionClient(transport),
            question = "Fiber foods for constipation in pregnancy?",
            patientProfileText = "",
            query = "fiber foods",
            candidates = listOf(SearchResultTopicItem("2636", "Management of chronic constipation in adults")),
            matchedSections = listOf(
                MatchedSectionHint(
                    topicId = "2636",
                    topicTitle = "Management of chronic constipation in adults",
                    sectionId = "H3894129084",
                    heading = "High-fiber foods",
                    snippet = "Prunes provide 12.4 g of fiber per cup"
                )
            ),
            matchedTables = listOf(
                MatchedTableHint(
                    graphicId = "122822",
                    title = "Amount of fiber in different foods",
                    parentTopicId = "2636",
                    parentTopicTitle = "Management of chronic constipation in adults",
                    snippet = "Apple with skin 4.4 g; Raspberries 8.0 g"
                )
            )
        )

        assertTrue(res.ok)
        assertTrue(capturedPrompt.contains("table [122822] Amount of fiber in different foods"))
        assertTrue(capturedPrompt.contains("section [H3894129084] High-fiber foods"))
        assertTrue(capturedPrompt.contains("Prunes provide 12.4 g"))
        assertTrue(capturedPrompt.contains("Apple with skin 4.4 g"))
    }

    @Test
    fun `rankOverviewItems surfaces FTS matchedSections and matchedTables hints inside topic prompt`() = runTest {
        var capturedPrompt = ""
        val transport = DecisionTransport { reqJson ->
            capturedPrompt = reqJson
            val qs = json.parseToJsonElement(reqJson).jsonObject["questions"]!!.jsonObject
            val answers = buildJsonObject {
                qs.keys.forEach { k ->
                    when (k) {
                        "is_topic_relevant" -> put(k, buildJsonObject { put("type", "noul"); put("noul", 0.90); put("confidence", 0.9) })
                        "needs_drug_monograph" -> put(k, buildJsonObject { put("type", "noul"); put("noul", 0.10); put("confidence", 0.9) })
                        "needs_additional_source" -> put(k, buildJsonObject { put("type", "noul"); put("noul", 0.15); put("confidence", 0.9) })
                        else -> put(k, buildJsonObject { put("type", "score"); put("score", 2.5); put("confidence", 0.9) })
                    }
                }
            }
            json.encodeToString(JsonObject.serializer(), buildJsonObject { put("answers", answers) })
        }

        val overview = TopicOverviewResponse(
            topicId = "16659",
            title = "Patient education: Taking medicines during pregnancy (The Basics)",
            topicType = "medical",
            sections = listOf(
                OutlineSectionItem(id = "H6761904", title = "What can I take to treat constipation?", level = 1)
            ),
            graphics = listOf(
                OutlineGraphicItem(id = "52349", title = "Fiber in foods PI", isTable = true)
            )
        )

        val res = DecisionGates.rankOverviewItems(
            client = DecisionClient(transport),
            question = "What fiber-containing foods help constipation in pregnancy?",
            patientProfileText = "",
            overview = overview,
            matchedSections = listOf(
                MatchedSectionHint(
                    topicId = "16659",
                    topicTitle = "Patient education: Taking medicines during pregnancy (The Basics)",
                    sectionId = "H6761904",
                    heading = "What can I take to treat constipation?",
                    snippet = "First, try adding more fiber to your diet (table 1)."
                )
            ),
            matchedTables = listOf(
                MatchedTableHint(
                    graphicId = "52349",
                    title = "Amount of fiber in different foods",
                    parentTopicId = "16659",
                    snippet = "Prunes | 1 cup | 12.4 g"
                )
            )
        )

        assertTrue(res.ok)
        assertTrue(capturedPrompt.contains("FTS Query Matches Inside This Topic:"))
        assertTrue(capturedPrompt.contains("[FTS match: \\\"First, try adding more fiber"))
        assertTrue(capturedPrompt.contains("[FTS match: \\\"Prunes | 1 cup | 12.4 g"))
    }

    @Test
    fun `rankOverviewItems builds full 4-level breadcrumbs and rolls L3+ FTS hints up to H2`() = runTest {
        var capturedPrompt = ""
        val transport = DecisionTransport { reqJson ->
            capturedPrompt = reqJson
            val qs = json.parseToJsonElement(reqJson).jsonObject["questions"]!!.jsonObject
            val answers = buildJsonObject {
                qs.keys.forEach { k ->
                    when (k) {
                        "is_topic_relevant", "needs_drug_monograph", "needs_additional_source" ->
                            put(k, buildJsonObject { put("type", "noul"); put("noul", 0.5); put("confidence", 0.9) })
                        else ->
                            put(k, buildJsonObject { put("type", "score"); put("score", 2.0); put("confidence", 0.9) })
                    }
                }
            }
            json.encodeToString(JsonObject.serializer(), buildJsonObject { put("answers", answers) })
        }

        val overview = TopicOverviewResponse(
            topicId = "1031",
            title = "Atrial fibrillation in adults: Use of oral anticoagulants",
            topicType = "medical",
            sections = listOf(
                OutlineSectionItem("H1", "SPECIFIC PATIENT GROUPS", level = 1),
                OutlineSectionItem("H2", "Chronic kidney disease", level = 2, parentId = "H1"),
                OutlineSectionItem("H3", "Choice of anticoagulant", level = 3, parentId = "H2"),
                OutlineSectionItem("H4", "Stage G4 or G5", level = 4, parentId = "H3")
            )
        )

        val res = DecisionGates.rankOverviewItems(
            client = DecisionClient(transport),
            question = "Apixaban in CKD stage 4?",
            patientProfileText = "",
            overview = overview,
            matchedSections = listOf(
                MatchedSectionHint(
                    topicId = "1031",
                    topicTitle = overview.title,
                    sectionId = "H4",
                    heading = "SPECIFIC PATIENT GROUPS > Chronic kidney disease > Choice of anticoagulant > Stage G4 or G5",
                    snippet = "Apixaban is preferred when CrCl < 25 mL/min."
                )
            )
        )

        assertTrue(res.ok)
        assertTrue(capturedPrompt.contains("SPECIFIC PATIENT GROUPS > Chronic kidney disease > Choice of anticoagulant > Stage G4 or G5"))
        assertTrue(capturedPrompt.contains("Relevance of section 'SPECIFIC PATIENT GROUPS > Chronic kidney disease' [FTS match in 'Stage G4 or G5':"))
    }

    @Test
    fun `rankOverviewItems always penalizes ancestors when descendants pass sectionScoreThreshold`() = runTest {
        val compactOverview = TopicOverviewResponse(
            topicId = "T-Compact",
            title = "AFib",
            topicType = "medical",
            sections = listOf(
                OutlineSectionItem("H1", "APPROACH", level = 1),
                OutlineSectionItem("H2_INIT", "Initiation", level = 2, parentId = "H1"),
                OutlineSectionItem("H3_DOAC", "DOAC", level = 3, parentId = "H2_INIT"),
                OutlineSectionItem("H3_VKA", "Vitamin K antagonist", level = 3, parentId = "H2_INIT")
            )
        )

        // Single qualifying child -> drills to H3_DOAC
        val drillDownTransport = DecisionTransport { reqJson ->
            val qs = json.parseToJsonElement(reqJson).jsonObject["questions"]!!.jsonObject
            val answers = buildJsonObject {
                qs.keys.forEach { k ->
                    when {
                        k in setOf("is_topic_relevant", "needs_drug_monograph", "needs_additional_source") ->
                            put(k, buildJsonObject { put("type", "noul"); put("noul", 0.5); put("confidence", 0.9) })
                        k.contains("H2_INIT") -> put(k, buildJsonObject { put("type", "score"); put("score", 2.2); put("confidence", 0.9) })
                        k.contains("H3_DOAC") -> put(k, buildJsonObject { put("type", "score"); put("score", 2.6); put("confidence", 0.9) })
                        k.contains("H3_VKA") -> put(k, buildJsonObject { put("type", "score"); put("score", 1.5); put("confidence", 0.9) })
                        else -> put(k, buildJsonObject { put("type", "score"); put("score", 0.5); put("confidence", 0.9) })
                    }
                }
            }
            json.encodeToString(JsonObject.serializer(), buildJsonObject { put("answers", answers) })
        }
        val drilled = DecisionGates.rankOverviewItems(
            client = DecisionClient(drillDownTransport),
            question = "How to initiate anticoagulation?",
            patientProfileText = "",
            overview = compactOverview
        )
        assertEquals(listOf("H3_DOAC"), drilled.recommendedSectionIds)

        // Even when all direct children tie with parent score (2.6 == 2.6), keep leaf children (no roll-up)
        val equalTieTransport = DecisionTransport { reqJson ->
            val qs = json.parseToJsonElement(reqJson).jsonObject["questions"]!!.jsonObject
            val answers = buildJsonObject {
                qs.keys.forEach { k ->
                    when {
                        k in setOf("is_topic_relevant", "needs_drug_monograph", "needs_additional_source") ->
                            put(k, buildJsonObject { put("type", "noul"); put("noul", 0.5); put("confidence", 0.9) })
                        k.contains("H2_INIT") || k.contains("H3_DOAC") || k.contains("H3_VKA") ->
                            put(k, buildJsonObject { put("type", "score"); put("score", 2.6); put("confidence", 0.9) })
                        else -> put(k, buildJsonObject { put("type", "score"); put("score", 0.5); put("confidence", 0.9) })
                    }
                }
            }
            json.encodeToString(JsonObject.serializer(), buildJsonObject { put("answers", answers) })
        }
        val leafOnly = DecisionGates.rankOverviewItems(
            client = DecisionClient(equalTieTransport),
            question = "Compare DOAC vs VKA?",
            patientProfileText = "",
            overview = compactOverview
        )
        assertEquals(listOf("H3_DOAC", "H3_VKA"), leafOnly.recommendedSectionIds)

        // Deep H2 (5 children): single passing leaf drills cleanly to H3_L1
        val deepOverview = TopicOverviewResponse(
            topicId = "T-Deep",
            title = "Prenatal care",
            topicType = "medical",
            sections = listOf(
                OutlineSectionItem("H1", "DIAGNOSIS", level = 1),
                OutlineSectionItem("H2_LABS", "Laboratory tests", level = 2, parentId = "H1")
            ) + (1..5).map { idx ->
                OutlineSectionItem("H3_L$idx", "Lab $idx", level = 3, parentId = "H2_LABS")
            }
        )
        val deepTransport = DecisionTransport { reqJson ->
            val qs = json.parseToJsonElement(reqJson).jsonObject["questions"]!!.jsonObject
            val answers = buildJsonObject {
                qs.keys.forEach { k ->
                    when {
                        k in setOf("is_topic_relevant", "needs_drug_monograph", "needs_additional_source") ->
                            put(k, buildJsonObject { put("type", "noul"); put("noul", 0.5); put("confidence", 0.9) })
                        k.contains("H2_LABS") -> put(k, buildJsonObject { put("type", "score"); put("score", 2.9); put("confidence", 0.9) })
                        k.contains("H3_L1") -> put(k, buildJsonObject { put("type", "score"); put("score", 2.5); put("confidence", 0.9) })
                        k.contains("H3_L2") -> put(k, buildJsonObject { put("type", "score"); put("score", 1.3); put("confidence", 0.9) })
                        else -> put(k, buildJsonObject { put("type", "score"); put("score", 0.4); put("confidence", 0.9) })
                    }
                }
            }
            json.encodeToString(JsonObject.serializer(), buildJsonObject { put("answers", answers) })
        }
        val deepRes = DecisionGates.rankOverviewItems(
            client = DecisionClient(deepTransport),
            question = "Lab 1 test?",
            patientProfileText = "",
            overview = deepOverview
        )
        assertEquals(listOf("H3_L1"), deepRes.recommendedSectionIds)
    }

    @Test
    fun `enrichOverviewForOffMode strips boilerplate preserves nested clinical Disclosures and normalizes topicId`() {
        val overview = TopicOverviewResponse(
            topicId = "Topic-106358",
            title = "Disclosure of errors",
            topicType = "medical",
            sections = listOf(
                OutlineSectionItem("H1", "DISCLOSURES, APOLOGIES, AND RELATED CONCERNS", level = 1),
                OutlineSectionItem("H2_DISC", "Disclosures", level = 2, parentId = "H1"),
                OutlineSectionItem("H2_APOL", "Apologies", level = 2, parentId = "H1"),
                OutlineSectionItem("H1_REF", "REFERENCES", level = 1),
                OutlineSectionItem("H1_PAT", "INFORMATION FOR PATIENTS", level = 1)
            )
        )
        val raw = json.encodeToString(overview)
        val enriched = DecisionGates.enrichOverviewForOffMode(
            toolJson = raw,
            overview = overview,
            matchedSections = listOf(
                MatchedSectionHint(
                    topicId = "106358",
                    topicTitle = overview.title,
                    sectionId = "H2_DISC",
                    heading = "DISCLOSURES, APOLOGIES, AND RELATED CONCERNS > Disclosures",
                    snippet = "Prompt disclosure reduces malpractice claims."
                ),
                MatchedSectionHint(
                    topicId = "106358",
                    topicTitle = overview.title,
                    sectionId = "H1_PAT",
                    heading = "INFORMATION FOR PATIENTS",
                    snippet = "Patient info boilerplate should be filtered."
                )
            ),
            json = json
        )
        val obj = json.parseToJsonElement(enriched).jsonObject
        val kept = obj["sections"]!!.jsonArray
        assertEquals(listOf("H1", "H2_DISC", "H2_APOL"), kept.map { it.jsonObject["id"]?.jsonPrimitive?.contentOrNull })
        assertEquals(2, kept[0].jsonObject["descendantCount"]?.jsonPrimitive?.contentOrNull?.toInt())
        assertTrue(kept[0].jsonObject["ftsMatch"]?.jsonPrimitive?.contentOrNull?.contains("in 'Disclosures'") == true)
        assertTrue(kept[1].jsonObject["ftsMatch"]?.jsonPrimitive?.contentOrNull?.contains("Prompt disclosure") == true)
        assertNull(kept[1].jsonObject["breadcrumb"])
        assertNull(obj["ftsMatches"])
        assertNull(obj["outlineHint"])
    }

    @Test
    fun `rankOverviewItems keeps passing leaf children without rolling up parents across levels`() = runTest {
        // 3 total descendants (H3_A irrelevant <1.0, H3_B + H4_B1 >= 2.0): drills down to leaf
        val nestedCompact = TopicOverviewResponse(
            topicId = "T-Nested",
            title = "AFib",
            topicType = "medical",
            sections = listOf(
                OutlineSectionItem("H1", "MANAGEMENT", level = 1),
                OutlineSectionItem("H2", "Anticoagulation", level = 2, parentId = "H1"),
                OutlineSectionItem("H3_A", "Surgical closure", level = 3, parentId = "H2"),
                OutlineSectionItem("H3_B", "DOAC choice", level = 3, parentId = "H2"),
                OutlineSectionItem("H4_B1", "CKD adjustment", level = 4, parentId = "H3_B")
            )
        )
        val nestedTransport = DecisionTransport { reqJson ->
            val qs = json.parseToJsonElement(reqJson).jsonObject["questions"]!!.jsonObject
            val answers = buildJsonObject {
                qs.keys.forEach { k ->
                    when {
                        k in setOf("is_topic_relevant", "needs_drug_monograph", "needs_additional_source") ->
                            put(k, buildJsonObject { put("type", "noul"); put("noul", 0.5); put("confidence", 0.9) })
                        k.contains("H4_B1") -> put(k, buildJsonObject { put("type", "score"); put("score", 2.9); put("confidence", 0.9) })
                        k.contains("H3_B") -> put(k, buildJsonObject { put("type", "score"); put("score", 2.5); put("confidence", 0.9) })
                        k.contains("H2") -> put(k, buildJsonObject { put("type", "score"); put("score", 2.3); put("confidence", 0.9) })
                        else -> put(k, buildJsonObject { put("type", "score"); put("score", 0.4); put("confidence", 0.9) })
                    }
                }
            }
            json.encodeToString(JsonObject.serializer(), buildJsonObject { put("answers", answers) })
        }
        val nestedRes = DecisionGates.rankOverviewItems(
            client = DecisionClient(nestedTransport),
            question = "DOAC adjustment in CKD?",
            patientProfileText = "",
            overview = nestedCompact
        )
        assertEquals(listOf("H4_B1"), nestedRes.recommendedSectionIds)
        assertTrue("H2" !in nestedRes.recommendedSectionIds)

        // Deep branch (4 direct children) where 3 of 4 (75%) pass -> returns only the 3 passing leaves, NOT H2_BROAD
        val broadPassOverview = TopicOverviewResponse(
            topicId = "T-75pct",
            title = "Electrolytes",
            topicType = "medical",
            sections = listOf(
                OutlineSectionItem("H1", "TREATMENT", level = 1),
                OutlineSectionItem("H2_BROAD", "Regimens", level = 2, parentId = "H1")
            ) + (1..4).map { idx ->
                OutlineSectionItem("H3_R$idx", "Regimen $idx", level = 3, parentId = "H2_BROAD")
            }
        )
        val broadTransport = DecisionTransport { reqJson ->
            val qs = json.parseToJsonElement(reqJson).jsonObject["questions"]!!.jsonObject
            val answers = buildJsonObject {
                qs.keys.forEach { k ->
                    when {
                        k in setOf("is_topic_relevant", "needs_drug_monograph", "needs_additional_source") ->
                            put(k, buildJsonObject { put("type", "noul"); put("noul", 0.5); put("confidence", 0.9) })
                        k.contains("H2_BROAD") -> put(k, buildJsonObject { put("type", "score"); put("score", 2.9); put("confidence", 0.9) })
                        k.contains("H3_R1") || k.contains("H3_R2") || k.contains("H3_R3") ->
                            put(k, buildJsonObject { put("type", "score"); put("score", 2.1); put("confidence", 0.9) })
                        else -> put(k, buildJsonObject { put("type", "score"); put("score", 0.4); put("confidence", 0.9) })
                    }
                }
            }
            json.encodeToString(JsonObject.serializer(), buildJsonObject { put("answers", answers) })
        }
        val broadRes = DecisionGates.rankOverviewItems(
            client = DecisionClient(broadTransport),
            question = "Regimens overview?",
            patientProfileText = "",
            overview = broadPassOverview
        )
        assertEquals(listOf("H3_R1", "H3_R2", "H3_R3"), broadRes.recommendedSectionIds)
        assertFalse("H2_BROAD" in broadRes.recommendedSectionIds)
    }

    @Test
    fun `rankOverviewItems does not roll up all-leaf H1 groups regardless of passing ratio`() = runTest {
        fun overviewFor(childCount: Int) = TopicOverviewResponse(
            topicId = "Topic-NoRollup-$childCount",
            title = "Topic",
            topicType = "medical",
            sections = listOf(OutlineSectionItem("H1", "DIETARY REQUIREMENTS", level = 1)) +
                (1..childCount).map { idx ->
                    OutlineSectionItem("H2_$idx", "Leaf $idx", level = 2, parentId = "H1")
                }
        )

        suspend fun rankCase(childCount: Int, passingCount: Int): List<String> {
            val passing = (1..passingCount).map { "H2_$it" }.toSet()
            val transport = DecisionTransport { reqJson ->
                val qs = json.parseToJsonElement(reqJson).jsonObject["questions"]!!.jsonObject
                val answers = buildJsonObject {
                    qs.keys.forEach { k ->
                        when {
                            k in setOf("is_topic_relevant", "needs_drug_monograph", "needs_additional_source") ->
                                put(k, buildJsonObject { put("type", "noul"); put("noul", 0.5); put("confidence", 0.9) })
                            k.endsWith("_H1") ->
                                put(k, buildJsonObject { put("type", "score"); put("score", 2.5); put("confidence", 0.9) })
                            passing.any { id -> k.endsWith("_$id") } ->
                                put(k, buildJsonObject { put("type", "score"); put("score", 2.5); put("confidence", 0.9) })
                            else ->
                                put(k, buildJsonObject { put("type", "score"); put("score", 0.4); put("confidence", 0.9) })
                        }
                    }
                }
                json.encodeToString(JsonObject.serializer(), buildJsonObject { put("answers", answers) })
            }
            return DecisionGates.rankOverviewItems(
                client = DecisionClient(transport),
                question = "Dietary requirements?",
                patientProfileText = "",
                overview = overviewFor(childCount)
            ).recommendedSectionIds
        }

        // Passing leaf children are kept directly (no roll-up into H1 even at 75%-100%)
        assertEquals(listOf("H2_1", "H2_2", "H2_3", "H2_4"), rankCase(5, 4))
        assertEquals(listOf("H2_1", "H2_2"), rankCase(2, 2))
        assertEquals(listOf("H2_1", "H2_2", "H2_3"), rankCase(4, 3))
        assertEquals(listOf("H2_1", "H2_2"), rankCase(4, 2))
    }

    @Test
    fun `rankOverviewItems returns all passing leaf sections for Topic 453 without collapsing parents`() = runTest {
        val overview = TopicOverviewResponse(
            topicId = "453",
            title = "Nutrition in pregnancy",
            topicType = "medical",
            sections = listOf(
                OutlineSectionItem("H_REQ", "DIETARY REQUIREMENTS", level = 1),
                OutlineSectionItem("H_FAT", "Fat", level = 3, parentId = "H_REQ"),
                OutlineSectionItem("H_MIC", "Micronutrients", level = 2, parentId = "H_REQ"),
                OutlineSectionItem("H_OVW", "Overview", level = 3, parentId = "H_MIC"),
                OutlineSectionItem("H_MM", "Multiple-micronutrient supplements", level = 3, parentId = "H_MIC"),
                OutlineSectionItem("H_FE", "Iron", level = 3, parentId = "H_MIC"),
                OutlineSectionItem("H_CA", "Calcium and vitamin D", level = 3, parentId = "H_MIC"),
                OutlineSectionItem("H_FOL", "Folate/folic acid", level = 3, parentId = "H_MIC"),
                OutlineSectionItem("H_OTH", "Other micronutrients", level = 3, parentId = "H_MIC"),
                OutlineSectionItem("H_CHO", "Choline", level = 4, parentId = "H_OTH"),
                OutlineSectionItem("H_ZN", "Zinc", level = 4, parentId = "H_OTH"),
                OutlineSectionItem("H_IOD", "Iodine", level = 4, parentId = "H_OTH"),
                OutlineSectionItem("H_B12", "Vitamin B12", level = 4, parentId = "H_OTH"),
                OutlineSectionItem("H_VITA", "Vitamin A", level = 4, parentId = "H_OTH"),
                OutlineSectionItem("H_SPEC", "SPECIAL POPULATIONS", level = 1),
                OutlineSectionItem("H_SR", "SUMMARY AND RECOMMENDATIONS", level = 1)
            )
        )
        val scoresBySuffix = mapOf(
            "H_REQ" to 2.0,
            "H_MIC" to 1.9,
            "H_FOL" to 2.95,
            "H_CA" to 2.90,
            "H_FE" to 2.85,
            "H_IOD" to 2.80,
            "H_MM" to 2.75,
            "H_CHO" to 2.70,
            "H_FAT" to 2.65,
            "H_B12" to 2.60,
            "H_OVW" to 2.40,
            "H_VITA" to 2.30,
            "H_ZN" to 2.20,
            "H_SPEC" to 2.10,
            "H_OTH" to 1.10,
            "H_SR" to 2.50
        )
        val transport = DecisionTransport { reqJson ->
            val qs = json.parseToJsonElement(reqJson).jsonObject["questions"]!!.jsonObject
            val answers = buildJsonObject {
                qs.keys.forEach { k ->
                    when {
                        k == "is_topic_relevant" ->
                            put(k, buildJsonObject { put("type", "noul"); put("noul", 0.95); put("confidence", 0.95) })
                        k in setOf("needs_drug_monograph", "needs_additional_source") ->
                            put(k, buildJsonObject { put("type", "noul"); put("noul", 0.2); put("confidence", 0.9) })
                        else -> {
                            val sc = scoresBySuffix.entries.firstOrNull { (id, _) -> k.endsWith("_$id") }?.value ?: 0.3
                            put(k, buildJsonObject { put("type", "score"); put("score", sc); put("confidence", 0.9) })
                        }
                    }
                }
            }
            json.encodeToString(JsonObject.serializer(), buildJsonObject { put("answers", answers) })
        }

        val res = DecisionGates.rankOverviewItems(
            client = DecisionClient(transport),
            question = "Complete nutrition requirements in pregnancy?",
            patientProfileText = "",
            overview = overview
        )

        assertTrue(res.ok)
        assertEquals(
            listOf("H_FOL", "H_CA", "H_FE", "H_IOD", "H_MM", "H_CHO", "H_FAT", "H_B12", "H_OVW", "H_VITA", "H_ZN", "H_SPEC", "H_SR"),
            res.recommendedSectionIds
        )
        assertFalse(res.recommendedSectionIds.contains("H_OTH"))
        assertFalse(res.recommendedSectionIds.contains("H_MIC"))
        assertFalse(res.recommendedSectionIds.contains("H_REQ"))
    }

    @Test
    fun `injectOverviewRerankIntoJson omits overflowSectionIds and preserves sections scoring at least 1`() {
        val overview = TopicOverviewResponse(
            topicId = "T_Prune",
            title = "Prune Topic",
            sections = (1..20).map { idx -> OutlineSectionItem(id = "S$idx", title = "Section $idx") }
        )
        val overviewJson = json.encodeToString(overview)
        val rerank = OverviewRerankResult(
            topicId = "T_Prune",
            topicTitle = "Prune Topic",
            rankedSections = listOf(
                RankedItem(id = "S1", title = "Section 1", score = 2.5),
                RankedItem(id = "S2", title = "Section 2", score = 2.4),
                RankedItem(id = "S3", title = "Section 3", score = 2.3),
                RankedItem(id = "S4", title = "Section 4", score = 1.91),
                RankedItem(id = "S5", title = "Section 5", score = 1.2)
            ) + (6..20).map { idx -> RankedItem(id = "S$idx", title = "Section $idx", score = 0.4) },
            recommendedSectionIds = listOf("S1", "S2", "S3"),
            ok = true
        )

        val enriched = DecisionGates.injectOverviewRerankIntoJson(
            toolJson = overviewJson,
            rerank = rerank,
            autoPrefetched = false,
            json = json
        )
        val parsed = json.parseToJsonElement(enriched).jsonObject
        val block = parsed["decisionRerank"]!!.jsonObject
        val hint = block["hint"]!!.jsonPrimitive.contentOrNull.orEmpty()
        assertFalse(block.containsKey("overflowSectionIds"))
        assertFalse(hint.contains("overflowSectionIds"))
        assertTrue(block.containsKey("needsAdditionalSource"))

        val keptIds = parsed["sections"]!!.jsonArray.mapNotNull { it.jsonObject["id"]!!.jsonPrimitive.contentOrNull }
        assertEquals(listOf("S1", "S2", "S3", "S4", "S5"), keptIds)
    }
}
