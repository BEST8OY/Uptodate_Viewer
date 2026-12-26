package com.clinref.app.domain.pathways

import com.clinref.app.data.DatabaseManager
import com.clinref.app.data.pathways.PathwayDao
import com.clinref.app.data.pathways.PathwayDocumentParser
import com.clinref.shared.platform.getPlatformFileSystem
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Full end-to-end audit test over the real root `utdpathways.db` and `utdasset.sqlite`.
 * Gracefully returns early if `utdpathways.db` is not present (e.g., CI without local DBs).
 */
class PathwayLiveDatabaseAuditTest {

    private fun openLiveDbManager(): DatabaseManager? {
        val fs = getPlatformFileSystem()
        val candidates = listOf("..", ".")
        val dbDir = candidates.firstOrNull { dir ->
            fs.exists(fs.joinPath(dir, DatabaseManager.PATHWAYS_DB_FILE)) &&
                DatabaseManager.DB_FILES.all { fs.exists(fs.joinPath(dir, it)) }
        } ?: return null
        val mgr = DatabaseManager()
        if (!mgr.setDatabaseDirectory(dbDir)) return null
        return mgr
    }

    @Test
    fun `all 65 docs parse cleanly with exact counts, zero PII, valid expressions, HTML, layout, and link resolution`() {
        val dbManager = openLiveDbManager() ?: return
        try {
            val dao = PathwayDao(dbManager)
            assertTrue(dao.isAvailable())

            // 1. TOC structure (inverted leaf flag handled properly)
            val specialties = dao.getTocSpecialties()
            assertEquals(18, specialties.size, "Expected 18 specialties")
            assertEquals(127, specialties.sumOf { it.pathways.size }, "Expected 127 TOC pathway entries")
            val canonical = dao.getCanonicalPathways()
            assertEquals(65, canonical.size, "Expected 65 unique canonical pathways")

            val rawDocs = dao.getAllCanonicalDocs()
            assertEquals(65, rawDocs.size, "Expected 65 unique Docs rows")

            val availableIds = dao.getAvailablePathwayIds()
            assertEquals(65, availableIds.size)

            val resolver = PathwayLinkResolver(
                hasTopic = dao::hasTopicAsset,
                hasGraphic = dao::hasGraphicAsset,
                hasPathway = { it in availableIds }
            )
            val json = Json { encodeDefaults = false }

            var contentExtCount = 0
            var orderSetCount = 0
            var calculatorCount = 0
            var totalResources = 0
            var htmlStringsChecked = 0
            val exprParseFailures = mutableListOf<String>()

            // Link resolution counters
            var drgTopic = 0
            var graphicOk = 0
            var patTopic = 0
            var guideTopic = 0
            var labTopic = 0
            var medTopic = 0
            var medToPathway = 0
            var medUnavailable = 0
            var pathwayOk = 0
            var pathwayUnavailable = 0

            val piiTokens = listOf("id_token_payload", "subscriptionNumber", "uiProperties", "idToken", "@gmail.com", "@uptodate.com")
            val parsedDocs = LinkedHashMap<String, PathwayDocument>()

            for ((path, rawHtml) in rawDocs) {
                val doc = PathwayDocumentParser.parseFromDocHtml(rawHtml)
                parsedDocs[doc.id] = doc

                contentExtCount += doc.contentExtensionCount
                orderSetCount += doc.orderSetCount
                calculatorCount += doc.calculatorCount
                totalResources += doc.resources.size

                // 2. Verify zero PII/account metadata enters parsed models
                val serialized = json.encodeToString(doc)
                for (tok in piiTokens) {
                    assertFalse(serialized.contains(tok, ignoreCase = true), "PII/metadata token '$tok' leaked in $path")
                }

                // 3. Parse every expression across nodes and extensions
                for (node in doc.nodes.values) {
                    when (node) {
                        is PathwayNode.ContentLink -> {
                            if (node.autoRouteFormula.isNotBlank()) {
                                val err = PathwayExpressionEngine.parseCheck(node.autoRouteFormula)
                                if (err != null) {
                                    exprParseFailures.add("$path contentLink(${node.id}, enabled=${node.isAutoRouteEnabled}): '${node.autoRouteFormula}' -> $err")
                                }
                            }
                            if (node.title.contains('<')) {
                                PathwayHtmlSanitizer.parseBlocks(node.title)
                                htmlStringsChecked++
                            }
                        }
                        is PathwayNode.ExtensionLink -> {
                            if (node.formula.isNotBlank()) {
                                val err = PathwayExpressionEngine.parseCheck(node.formula)
                                if (err != null) {
                                    exprParseFailures.add("$path extensionLink(${node.id}): '${node.formula}' -> $err")
                                }
                            }
                        }
                        is PathwayNode.ContentNode -> {
                            if (node.title.contains('<')) {
                                PathwayHtmlSanitizer.parseBlocks(node.title)
                                htmlStringsChecked++
                            }
                        }
                        is PathwayNode.ExtensionNode -> {
                            when (val ext = node.extension) {
                                is PathwayExtension.Content -> {
                                    if (ext.content.contains('<')) {
                                        val blocks = PathwayHtmlSanitizer.parseBlocks(ext.content)
                                        assertTrue(blocks.isNotEmpty() || ext.content.isBlank())
                                        htmlStringsChecked++
                                    }
                                }
                                is PathwayExtension.OrderSet -> checkInnerNodeExpressions(path, "orderSet", ext.nodes, exprParseFailures)
                                is PathwayExtension.Calculator -> checkInnerNodeExpressions(path, "calc", ext.nodes, exprParseFailures)
                            }
                        }
                        is PathwayNode.RootNode -> {}
                    }
                }

                // 4. Verify resource link resolution against live utdasset.sqlite + utdpathways.db
                for (res in doc.resources.values) {
                    val target = resolver.resolveResource(res)
                    when (res.resourceType) {
                        "utd-DRG" -> {
                            assertIs<PathwayLinkTarget.NativeTopic>(target, "DRG ${res.contentId} in $path")
                            drgTopic++
                        }
                        "utd-Graphic" -> {
                            assertIs<PathwayLinkTarget.NativeGraphic>(target, "Graphic ${res.contentId} in $path")
                            graphicOk++
                        }
                        "utd-PAT" -> {
                            assertIs<PathwayLinkTarget.NativeTopic>(target, "PAT ${res.contentId} in $path")
                            patTopic++
                        }
                        "utd-Society_Guidelines" -> {
                            assertIs<PathwayLinkTarget.NativeTopic>(target, "Guideline ${res.contentId} in $path")
                            guideTopic++
                        }
                        "utd-LabI" -> {
                            val lab = assertIs<PathwayLinkTarget.NativeTopic>(target, "LabI ${res.contentId} in $path should resolve in topic_asset!")
                            assertEquals("113470", lab.topicId)
                            labTopic++
                        }
                        "utd-MED" -> when (target) {
                            is PathwayLinkTarget.NativeTopic -> medTopic++
                            is PathwayLinkTarget.NativePathway -> {
                                assertEquals("120430", target.pathwayId)
                                medToPathway++
                            }
                            is PathwayLinkTarget.Unavailable -> {
                                assertTrue(res.contentId in setOf("109527", "112192", "2087"), "Unexpected missing MED: ${res.contentId}")
                                medUnavailable++
                            }
                            else -> throw AssertionError("Unexpected target $target for utd-MED ${res.contentId}")
                        }
                        "utd-Pathway" -> when (target) {
                            is PathwayLinkTarget.NativePathway -> pathwayOk++
                            is PathwayLinkTarget.Unavailable -> {
                                assertTrue(res.contentId in setOf("120416", "120485"), "Unexpected missing pathway: ${res.contentId}")
                                pathwayUnavailable++
                            }
                            else -> throw AssertionError("Unexpected target $target for utd-Pathway ${res.contentId}")
                        }
                    }
                }

                // 5. Verify deterministic DAG layout with zero duplicate node IDs
                val layout = PathwayFlowchartLayout.compute(doc)
                assertEquals(layout.nodes.size, layout.nodes.map { it.id }.toSet().size, "Duplicate node IDs in layout for $path")
                if (doc.id == "120904") {
                    assertTrue(layout.nodes.isNotEmpty())
                    val layoutAgain = PathwayFlowchartLayout.compute(doc)
                    assertEquals(layout, layoutAgain, "Largest pathway layout must be deterministic")
                }
            }

            assertEquals(2225, contentExtCount, "Expected 2225 content extensions")
            assertEquals(629, orderSetCount, "Expected 629 order sets")
            assertEquals(19, calculatorCount, "Expected 19 calculators")
            assertEquals(4825, totalResources, "Expected 4825 resources")
            assertTrue(htmlStringsChecked > 2000)

            // 100% of active expressions parse cleanly; only 2 disabled (isAutoRouteEnabled=false)
            // half-edited formulas exist in UpToDate's raw data ($bilir and $(common_etiologies_opt4)==).
            assertEquals(2, exprParseFailures.size, "Unexpected expression parse failures: $exprParseFailures")
            assertTrue(exprParseFailures.all { it.contains("enabled=false") }, "Active expression failed to parse: $exprParseFailures")
            assertTrue(exprParseFailures.any { it.contains("\$bilir") })
            assertTrue(exprParseFailures.any { it.contains("common_etiologies_opt4") })

            assertEquals(1422, drgTopic)
            assertEquals(403, graphicOk)
            assertEquals(274, patTopic)
            assertEquals(89, guideTopic)
            assertEquals(1, labTopic)
            assertEquals(1673, medTopic)
            assertEquals(1, medToPathway)
            assertEquals(12, medUnavailable)
            assertEquals(221, pathwayOk)
            assertEquals(6, pathwayUnavailable)

            // 6. Verify ALL 19 calculators load & produce interactive traces, plus key exact numeric results
            var verifiedCalcs = 0
            for (doc in parsedDocs.values) {
                for (node in doc.nodes.values) {
                    val ext = (node as? PathwayNode.ExtensionNode)?.extension as? PathwayExtension.Calculator ?: continue
                    val session = PathwaySession(doc)
                    val trace = session.evaluateExtension(ext)
                    assertTrue(trace.visibleNodes.isNotEmpty(), "Calculator ${ext.id} in ${doc.id} should expose interactive nodes")
                    verifiedCalcs++
                }
            }
            assertEquals(19, verifiedCalcs)

            // Spot-check Corrected Serum Sodium (120063): Na=130, Glucose=500 -> 138
            val sodiumDoc = assertNotNull(parsedDocs["120063"])
            val sodiumCalc = sodiumDoc.nodes.values
                .mapNotNull { (it as? PathwayNode.ExtensionNode)?.extension as? PathwayExtension.Calculator }
                .single()
            val naSession = PathwaySession(sodiumDoc)
            val naInput = sodiumCalc.nodes.filterIsInstance<ExtensionInnerNode.NumberInput>().first { it.variable == "current_sodium" }
            val gluInput = sodiumCalc.nodes.filterIsInstance<ExtensionInnerNode.NumberInput>().first { it.variable == "current_glucose" }
            naSession.updateInputValue(sodiumCalc, naInput.id, "130")
            naSession.updateInputValue(sodiumCalc, gluInput.id, "500")
            val naState = naSession.getExtensionState(sodiumCalc.id)
            assertEquals(ExtensionCompletionStatus.COMPLETED, naState.status)
            assertTrue(naState.computedSummaryHtml.contains("138"), "Expected 138 in ${naState.computedSummaryHtml}")

            // Spot-check Prediabetes table calculator (122238):
            // Branch A: all 3 "Not done" (0.1+0.1+0.1 == 0.3) -> IF port 1 (true) -> "No tests" info node (dead-end in DB)
            val dmDoc = assertNotNull(parsedDocs["122238"])
            val preDmCalc = dmDoc.nodes.values
                .mapNotNull { (it as? PathwayNode.ExtensionNode)?.extension as? PathwayExtension.Calculator }
                .first { it.title.contains("Prediabetes", ignoreCase = true) }
            val preSession = PathwaySession(dmDoc)
            val preTable = preDmCalc.nodes.filterIsInstance<ExtensionInnerNode.TableSelect>().single()
            preTable.options.forEach { row ->
                preSession.selectMatrixResponse(preDmCalc, preTable.id, row.id, "0.1")
            }
            assertEquals("0.3", preSession.getSnapshot().variables[preTable.variable]?.asDisplayString())
            val noTestsTrace = preSession.evaluateExtension(preDmCalc)
            assertTrue(
                noTestsTrace.visibleNodes.filterIsInstance<ExtensionInnerNode.Info>().any { it.title.contains("No tests", ignoreCase = true) },
                "Expected 'No tests' branch when all rows are 0.1"
            )
            // Branch B: 1 test met (>= 1) -> COMPLETED with verdict
            preSession.selectMatrixResponse(preDmCalc, preTable.id, preTable.options.first().id, "1")
            assertEquals(ExtensionCompletionStatus.COMPLETED, preSession.getExtensionState(preDmCalc.id).status)
            assertTrue(preSession.getExtensionState(preDmCalc.id).computedSummaryHtml.isNotBlank())

            // Spot-check CURB-65 (120057) loads cleanly and computes numeric score
            val pnaDoc = assertNotNull(parsedDocs["120057"])
            val curbCalc = pnaDoc.nodes.values
                .mapNotNull { (it as? PathwayNode.ExtensionNode)?.extension as? PathwayExtension.Calculator }
                .first { it.title.contains("CURB-65", ignoreCase = true) }
            val curbSession = PathwaySession(pnaDoc)
            val curbMulti = curbCalc.nodes.filterIsInstance<ExtensionInnerNode.Multi>().single()
            curbMulti.options.take(2).forEach { opt ->
                curbSession.toggleMultiOption(curbCalc, curbMulti.id, opt.id)
            }
            val curbState = curbSession.getExtensionState(curbCalc.id)
            assertEquals(ExtensionCompletionStatus.COMPLETED, curbState.status)
            assertEquals("2", curbSession.getSnapshot().variables["CURB65_features"]?.asDisplayString())
            assertTrue(curbState.computedSummaryHtml.isNotBlank())

            // Every Radio and Multi option across all 65 docs must have a non-blank, unique id
            val optionIdFailures = mutableListOf<String>()
            for ((pid, doc) in parsedDocs) {
                for (node in doc.nodes.values) {
                    val innerNodes = when (val ext = (node as? PathwayNode.ExtensionNode)?.extension) {
                        is PathwayExtension.OrderSet -> ext.nodes
                        is PathwayExtension.Calculator -> ext.nodes
                        else -> continue
                    }
                    for (inner in innerNodes) {
                        val opts = when (inner) {
                            is ExtensionInnerNode.Radio -> inner.options
                            is ExtensionInnerNode.Multi -> inner.options
                            else -> continue
                        }
                        if (opts.any { it.id.isBlank() } || opts.map { it.id }.toSet().size != opts.size) {
                            optionIdFailures.add("$pid:${inner.id}")
                        }
                    }
                }
            }
            assertTrue(optionIdFailures.isEmpty(), "Blank/duplicate option IDs found: $optionIdFailures")

            // Every pathway (65/65) must expose a non-blank utd-abbreviation resource
            val missingAbbr = parsedDocs.entries.filter { (_, d) -> d.abbreviationsResource == null }.map { it.key }
            assertTrue(missingAbbr.isEmpty(), "Pathways missing abbreviationsResource: $missingAbbr")

            // Verify compact layered DAG layout on real 102-node 120904 pathway (no overlap, labels present)
            val adhfDoc = assertNotNull(parsedDocs["120904"])
            val adhfGraph = PathwayFlowchartLayout.compute(adhfDoc)
            assertEquals(102, adhfGraph.nodes.size)
            assertTrue(
                adhfGraph.width < 4500f,
                "Expected compact layered width < 4500dp (was 11244dp with tree slots), got ${adhfGraph.width}"
            )
            adhfGraph.nodes.groupBy { it.depth }.forEach { (depth, row) ->
                val sorted = row.sortedBy { it.x }
                for (i in 1 until sorted.size) {
                    assertTrue(
                        sorted[i].x >= sorted[i - 1].x + sorted[i - 1].width - 0.1f,
                        "Overlapping nodes at depth $depth: ${sorted[i - 1].id} and ${sorted[i].id}"
                    )
                }
            }
            assertTrue(adhfGraph.edges.any { it.label == "Yes" } && adhfGraph.edges.any { it.label == "No" })

            // Verify real MME calculator (120884): description-only TextValue renders result AND never auto-routes mid-form
            val mmeDoc = assertNotNull(parsedDocs["120884"])
            val mmeStepId = "5cf7f065ab720a0010b3fde2"
            val mmeCalc = mmeDoc.nodes.values
                .mapNotNull { (it as? PathwayNode.ExtensionNode)?.extension as? PathwayExtension.Calculator }
                .first { it.id == "5cf7f8c9b8e74100125bf541" }
            val mmeSession = PathwaySession(mmeDoc)
            assertTrue(mmeSession.jumpToNode(mmeStepId))
            val numRadio = mmeCalc.nodes.filterIsInstance<ExtensionInnerNode.Radio>().first { it.variable == "opioid_number" }
            val drugRadio = mmeCalc.nodes.filterIsInstance<ExtensionInnerNode.Radio>().first { it.variable == "opioid_current" }
            val morphineInput = mmeCalc.nodes.filterIsInstance<ExtensionInnerNode.NumberInput>().first { it.variable == "morphine_dose" }
            val oneOpt = numRadio.options.first { it.selectedValue == "1" }
            val morphineOpt = drugRadio.options.first { it.selectedValue == "morphine" }
            mmeSession.selectRadioOption(mmeCalc, numRadio.id, oneOpt.id)
            assertEquals(0, mmeSession.tryAutoRoute(), "Must NOT auto-route while MME calculator is still IN_PROGRESS")
            assertEquals(mmeStepId, mmeSession.currentNode?.id)
            mmeSession.selectRadioOption(mmeCalc, drugRadio.id, morphineOpt.id)
            assertEquals(0, mmeSession.tryAutoRoute(), "Must NOT auto-route before dose is entered")
            mmeSession.updateInputValue(mmeCalc, morphineInput.id, "30")
            val mmeState = mmeSession.getExtensionState(mmeCalc.id)
            assertEquals(ExtensionCompletionStatus.COMPLETED, mmeState.status)
            assertTrue(
                mmeState.computedSummaryHtml.contains("30 mg orally per day"),
                "Expected MME calculation in summary, got: '${mmeState.computedSummaryHtml}'"
            )

            // Two-opioid path: Morphine 30 mg (30 MME) + Oxycodone 20 mg (30 MME) = Total MME 60
            val twoOpt = numRadio.options.first { it.selectedValue == "2" }
            mmeSession.selectRadioOption(mmeCalc, numRadio.id, twoOpt.id)
            val secondDrugRadio = mmeSession.evaluateExtension(mmeCalc).visibleNodes
                .filterIsInstance<ExtensionInnerNode.Radio>()
                .last()
            val oxyOpt2 = secondDrugRadio.options.first { it.selectedValue == "oxycodone" }
            val oxyInput2 = mmeCalc.nodes.filterIsInstance<ExtensionInnerNode.NumberInput>().first { it.variable == "oxycodone_dose_2" }
            mmeSession.selectRadioOption(mmeCalc, secondDrugRadio.id, oxyOpt2.id)
            mmeSession.updateInputValue(mmeCalc, oxyInput2.id, "20")
            val mmeTwoState = mmeSession.getExtensionState(mmeCalc.id)
            assertEquals(ExtensionCompletionStatus.COMPLETED, mmeTwoState.status)
            assertTrue(
                mmeTwoState.computedSummaryHtml.contains("Total MME: 60"),
                "Expected Total MME: 60 in summary, got: '${mmeTwoState.computedSummaryHtml}'"
            )
            // MME summary_statement must unwrap outer <p>...</p> so MME summary never leaks raw <p> tags.
            val mmeSummaryStmt = assertNotNull(mmeSession.getSnapshot().variables["summary_statement"]).asDisplayString()
            assertFalse(mmeSummaryStmt.contains("<p", ignoreCase = true), "Expected unwrapped summary_statement, got: '$mmeSummaryStmt'")
            assertFalse(mmeSummaryStmt.contains("</p>", ignoreCase = true), "Expected unwrapped summary_statement, got: '$mmeSummaryStmt'")
            // Step 3 has hideQuestionAnswersBlock=true, so once completed its autoRoute Continue link must match cleanly.
            val mmeContinue = mmeSession.getOutgoingLinks(mmeStepId)
            assertEquals(1, mmeContinue.size)
            assertTrue(PathwaySession.shouldAutoRoute(mmeContinue.single(), mmeSession.getSnapshot().variables))

            // Verify &thinsp; decoding (120065) and HTML-entity variable name interpolation (120428)
            assertEquals("a\u2009=\u2009b", decodeHtmlEntities("a&thinsp;=&thinsp;b"))
            assertEquals(
                "yes",
                PathwayExpressionEngine.interpolateVariables(
                    "$(solid_hypoechoic_&gt;1.5cm)",
                    mapOf("solid_hypoechoic_>1.5cm" to PathwayValue.StringValue("yes"))
                )
            )

            // Verify malformed raw $(...) summary link in 120413 Step 3 is skipped by buildReviewPlan()
            val pharyngitisDoc = assertNotNull(parsedDocs["120413"])
            val pharyngitisSession = PathwaySession(pharyngitisDoc)
            assertTrue(pharyngitisSession.jumpToNode("690d3c4c7133c46ade3612ef"))
            val pharyngitisText = pharyngitisSession.formatReviewPlanPlainText()
            assertFalse(pharyngitisText.contains("covid19test"), "Malformed summary link must be skipped, got:\n$pharyngitisText")
            assertFalse(pharyngitisText.contains("$("), "Raw \$() leaked into Review plan:\n$pharyngitisText")

            // Verify missing ID lookup returns graceful Unavailable (never crashes)
            val crcDoc = assertNotNull(parsedDocs["120417"])
            val missingPathwayRes = crcDoc.resources.values.first { it.contentId == "120416" }
            assertIs<PathwayLinkTarget.Unavailable>(resolver.resolveResource(missingPathwayRes))
            assertNull(dao.getPathwayDocument("120416"))

            // Verify reverse direction: topic 8265's Related Pathways links resolve into utdpathways.db
            val contentDao = com.clinref.app.data.ContentDao(dbManager)
            val topic8265 = assertNotNull(contentDao.getTopicContent("8265"))
            val icgIds = Regex("""&quot;id&quot;:&quot;(\d+)&quot;,&quot;type&quot;:&quot;narrative&quot;,&quot;subtype&quot;:&quot;narrative_icg&quot;""")
                .findAll(topic8265.bodyHtml + "\n" + topic8265.outlineHtml)
                .map { it.groupValues[1] }
                .toSet()
            assertEquals(setOf("120060", "120061"), icgIds)
            icgIds.forEach { pid ->
                assertTrue(pid in availableIds, "Topic 8265 pathway $pid must be available in utdpathways.db")
                assertNotNull(parsedDocs[pid])
            }

            // Verify live non-numeric Multi sentinel fix in base/120323.html (prandial_to_adjust_meal):
            // isolate the Multi node in a minimal OrderSet graph so upstream radio gates don't block it.
            val dm120323 = assertNotNull(parsedDocs["120323"])
            val mealExt = dm120323.nodes.values
                .mapNotNull { (it as? PathwayNode.ExtensionNode)?.extension as? PathwayExtension.OrderSet }
                .firstOrNull { ext -> ext.nodes.any { it is ExtensionInnerNode.Multi && it.variable == "prandial_to_adjust_meal" } }
            if (mealExt != null) {
                val mealMulti = mealExt.nodes.filterIsInstance<ExtensionInnerNode.Multi>().first { it.variable == "prandial_to_adjust_meal" }
                val firstMealOpt = mealMulti.options.first { !it.isNoneOfAbove }
                val isolatedExt = PathwayExtension.OrderSet(
                    id = "isolated_meal",
                    nodes = listOf(
                        ExtensionInnerNode.Start("s"),
                        mealMulti,
                        ExtensionInnerNode.Endpoint("ep", summary = "$(prandial_to_adjust_meal)")
                    ),
                    connections = listOf(
                        ExtensionConnection("c1", "s:out:0", "${mealMulti.id}:in"),
                        ExtensionConnection("c2", "${mealMulti.id}:out:0", "ep:in")
                    )
                )
                val isolatedDoc = PathwayDocument(
                    id = "iso",
                    rootNodeId = "n",
                    title = "Iso",
                    nodes = mapOf(
                        "n" to PathwayNode.ContentNode(id = "n", extensionIds = listOf("el")),
                        "el" to PathwayNode.ExtensionLink(id = "el", from = "n", to = "en"),
                        "en" to PathwayNode.ExtensionNode(id = "en", extension = isolatedExt)
                    )
                )
                val mealSession = PathwaySession(isolatedDoc)
                mealSession.toggleMultiOption(isolatedExt, mealMulti.id, firstMealOpt.id)
                val v = mealSession.getSnapshot().variables["prandial_to_adjust_meal"]
                assertEquals(firstMealOpt.selectedValue, v?.asDisplayString(), "Selecting 1 meal must NOT coerce to sentinel 1")
                assertFalse(PathwayExpressionEngine.evaluateBoolean("$(prandial_to_adjust_meal) == 1", mealSession.getSnapshot().variables))
            }

            // Verify Radio selectedValue $(...) interpolation on base/120323.html (basal_insulin_choice_hypo)
            val insulinRadio = ExtensionInnerNode.Radio(
                id = "r_insulin",
                variable = "basal_insulin_choice_hypo",
                options = listOf(
                    ChoiceOption(id = "ins_0", title = "glargine", selectedValue = "glargine")
                )
            )
            val interpRadio = ExtensionInnerNode.Radio(
                id = "r_hypo",
                variable = "hypo_action",
                options = listOf(
                    ChoiceOption(
                        id = "opt_0",
                        title = "Reduce dose",
                        selectedValue = "Decrease $(basal_insulin_choice_hypo) dose by 20 to 50%"
                    )
                )
            )
            val interpExt = PathwayExtension.OrderSet(
                id = "interp_ext",
                nodes = listOf(
                    ExtensionInnerNode.Start("s"),
                    insulinRadio,
                    interpRadio,
                    ExtensionInnerNode.Endpoint("ep", summary = "$(hypo_action)")
                ),
                connections = listOf(
                    ExtensionConnection("c0", "s:out:0", "r_insulin:in"),
                    ExtensionConnection("c1", "r_insulin:out:0", "r_hypo:in"),
                    ExtensionConnection("c2", "r_hypo:out:0", "ep:in")
                )
            )
            val interpDoc = PathwayDocument(
                id = "interp_doc",
                rootNodeId = "n",
                title = "Interp",
                nodes = mapOf(
                    "n" to PathwayNode.ContentNode(id = "n", extensionIds = listOf("el")),
                    "el" to PathwayNode.ExtensionLink(id = "el", from = "n", to = "en"),
                    "en" to PathwayNode.ExtensionNode(id = "en", extension = interpExt)
                )
            )
            val interpSession = PathwaySession(interpDoc)
            interpSession.selectRadioOption(interpExt, "r_insulin", "ins_0")
            interpSession.selectRadioOption(interpExt, "r_hypo", "opt_0")
            assertEquals(
                "Decrease glargine dose by 20 to 50%",
                interpSession.getSnapshot().variables["hypo_action"]?.asDisplayString()
            )

            // Verify nested <a><a> flattening on base/119989.html
            val copdDoc = assertNotNull(parsedDocs["119989"])
            for (node in copdDoc.nodes.values) {
                val ext = (node as? PathwayNode.ExtensionNode)?.extension as? PathwayExtension.Content ?: continue
                for (block in PathwayHtmlSanitizer.parseBlocks(ext.content)) {
                    if (block is PathwayHtmlSanitizer.Block.Paragraph) {
                        block.inlines.filterIsInstance<PathwayHtmlSanitizer.Inline.Link>().forEach { link ->
                            assertTrue(link.inlines.none { it is PathwayHtmlSanitizer.Inline.Link }, "Nested Inline.Link must be flattened")
                        }
                    }
                }
            }
        } finally {
            dbManager.closeAll()
        }
    }

    @Test
    fun `all 19 calculators complete cleanly with formatted outputs and zero raw variable leaks`() {
        val dbManager = openLiveDbManager() ?: return
        try {
            val dao = PathwayDao(dbManager)
            val docs = dao.getAllCanonicalDocs().associate { (_, rawHtml) ->
                val doc = PathwayDocumentParser.parseFromDocHtml(rawHtml)
                doc.id to doc
            }
            val calcs = docs.values.flatMap { doc ->
                doc.nodes.values
                    .mapNotNull { (it as? PathwayNode.ExtensionNode)?.extension as? PathwayExtension.Calculator }
                    .map { doc to it }
            }
            assertEquals(19, calcs.size, "Expected 19 calculators in live DB")

            // 1. Auto-drive ALL 19 calculators to COMPLETED and verify no raw $(...), %%, or blank summaries.
            val failures = mutableListOf<String>()
            for ((doc, calc) in calcs) {
                val session = PathwaySession(doc)
                val isLabCalc = doc.id == "126698"
                var guard = 0
                while (guard++ < 40) {
                    val trace = session.evaluateExtension(calc)
                    val st = session.getExtensionState(calc.id)
                    if (trace.status == ExtensionCompletionStatus.COMPLETED && st.touchedNodes.isNotEmpty()) break
                    var progressed = false
                    for (node in trace.visibleNodes) {
                        when (node) {
                            is ExtensionInnerNode.Radio -> if (node.id !in st.radioSelections) {
                                val opt = node.options.first { !it.isDisabled }
                                session.selectRadioOption(calc, node.id, opt.id)
                                progressed = true
                                break
                            }
                            is ExtensionInnerNode.Multi -> if (node.id !in st.multiSelections) {
                                val opt = node.options.first { !it.isDisabled }
                                session.toggleMultiOption(calc, node.id, opt.id)
                                progressed = true
                                break
                            }
                            is ExtensionInnerNode.NumberInput -> if (node.id !in st.inputValues) {
                                val valStr = when {
                                    isLabCalc && node.variable.startsWith("bilirubin_total") -> "2"
                                    isLabCalc && node.variable.startsWith("bilirubin_direct") -> "0.5"
                                    else -> {
                                        val lo = node.minRangeValue ?: 1.0
                                        val hi = node.maxRangeValue ?: (lo + 10.0)
                                        formatPathwayNumber(roundHalfAwayFromZero((lo + hi) / 2.0, 0))
                                    }
                                }
                                session.updateInputValue(calc, node.id, valStr)
                                progressed = true
                                break
                            }
                            is ExtensionInnerNode.TextInput -> if (node.id !in st.inputValues) {
                                session.updateInputValue(calc, node.id, "test")
                                progressed = true
                                break
                            }
                            is ExtensionInnerNode.RatingScale -> {
                                val rowMap = st.matrixSelections[node.id].orEmpty()
                                val missing = node.options.firstOrNull { it.id !in rowMap }
                                if (missing != null) {
                                    session.selectMatrixResponse(calc, node.id, missing.id, node.responses.first().value)
                                    progressed = true
                                    break
                                }
                            }
                            is ExtensionInnerNode.TableSelect -> {
                                val rowMap = st.matrixSelections[node.id].orEmpty()
                                val missing = node.options.firstOrNull { it.id !in rowMap }
                                if (missing != null) {
                                    // Pick first response ("1") on Prediabetes/Diabetes tables to avoid the raw DB "No tests" dead end.
                                    session.selectMatrixResponse(calc, node.id, missing.id, node.responses.first().value)
                                    progressed = true
                                    break
                                }
                            }
                            else -> {}
                        }
                    }
                    if (!progressed) break
                }

                val finalState = session.getExtensionState(calc.id)
                val label = "${doc.id}/${calc.id} (${PathwayHtmlSanitizer.stripToPlainText(calc.title)})"
                if (finalState.status != ExtensionCompletionStatus.COMPLETED) {
                    failures.add("$label did not reach COMPLETED (status=${finalState.status}, errors=${finalState.validationErrors})")
                }
                if (finalState.computedSummaryHtml.isBlank()) {
                    failures.add("$label produced blank summary")
                }
                if (finalState.computedSummaryHtml.contains("$(")) {
                    failures.add("$label leaked raw \$() token: ${finalState.computedSummaryHtml}")
                }
                if (finalState.computedSummaryHtml.contains("%%")) {
                    failures.add("$label produced double '%%': ${finalState.computedSummaryHtml}")
                }
            }
            assertTrue(failures.isEmpty(), "Calculator audit failures:\n${failures.joinToString("\n")}")

            // 2. CURB-65 (120057): score 2 -> 9.2% (not 0.092); score 4 -> 40.0% (no %%)
            val pnaDoc = assertNotNull(docs["120057"])
            val curbCalc = pnaDoc.nodes.values
                .mapNotNull { (it as? PathwayNode.ExtensionNode)?.extension as? PathwayExtension.Calculator }
                .first { it.title.contains("CURB-65", ignoreCase = true) }
            val curbSession = PathwaySession(pnaDoc)
            val curbMulti = curbCalc.nodes.filterIsInstance<ExtensionInnerNode.Multi>().single()
            curbMulti.options.take(2).forEach { curbSession.toggleMultiOption(curbCalc, curbMulti.id, it.id) }
            val curb2 = curbSession.getExtensionState(curbCalc.id).computedSummaryHtml
            assertTrue(curb2.contains("9.2%"), "Expected 9.2% in CURB-65 score 2, got: $curb2")
            curbMulti.options.drop(2).take(2).forEach { curbSession.toggleMultiOption(curbCalc, curbMulti.id, it.id) }
            val curb4 = curbSession.getExtensionState(curbCalc.id).computedSummaryHtml
            assertTrue(curb4.contains("40.0%"), "Expected 40.0% in CURB-65 score 4, got: $curb4")
            assertFalse(curb4.contains("%%"))

            // 3. PSI (120057): Class I -> 0.1% with raw value == 0.001; Class II -> 0.6% (no %%) with raw value == 0.006
            val psiCalc = pnaDoc.nodes.values
                .mapNotNull { (it as? PathwayNode.ExtensionNode)?.extension as? PathwayExtension.Calculator }
                .first { it.title.contains("PSI", ignoreCase = true) }
            val psiSession = PathwaySession(pnaDoc)
            val psiAge = psiCalc.nodes.filterIsInstance<ExtensionInnerNode.NumberInput>().single()
            psiSession.updateInputValue(psiCalc, psiAge.id, "30")
            var psiGuard = 0
            while (psiGuard++ < 15 && psiSession.getExtensionState(psiCalc.id).status != ExtensionCompletionStatus.COMPLETED) {
                val trace = psiSession.evaluateExtension(psiCalc)
                val st = psiSession.getExtensionState(psiCalc.id)
                val nextRadio = trace.visibleNodes.filterIsInstance<ExtensionInnerNode.Radio>().firstOrNull { it.id !in st.radioSelections }
                val nextMulti = trace.visibleNodes.filterIsInstance<ExtensionInnerNode.Multi>().firstOrNull { it.id !in st.multiSelections }
                when {
                    nextRadio != null -> {
                        val opt = nextRadio.options.firstOrNull { it.selectedValue == "-10" }
                            ?: nextRadio.options.firstOrNull { it.selectedValue == "0" }
                            ?: nextRadio.options.first()
                        psiSession.selectRadioOption(psiCalc, nextRadio.id, opt.id)
                    }
                    nextMulti != null -> {
                        val noneOpt = nextMulti.options.first { it.isNoneOfAbove }
                        psiSession.toggleMultiOption(psiCalc, nextMulti.id, noneOpt.id)
                    }
                    else -> break
                }
            }
            val psi1State = psiSession.getExtensionState(psiCalc.id)
            assertEquals(ExtensionCompletionStatus.COMPLETED, psi1State.status)
            assertTrue(psi1State.computedSummaryHtml.contains("0.1%"), "Expected 0.1% in PSI Class I, got: ${psi1State.computedSummaryHtml}")
            assertTrue(PathwayExpressionEngine.evaluateBoolean("$(PSI_estimated_mortality) == 0.001", psiSession.getSnapshot().variables))

            val psi2Session = PathwaySession(pnaDoc)
            psi2Session.updateInputValue(psiCalc, psiAge.id, "70")
            psiGuard = 0
            while (psiGuard++ < 15 && psi2Session.getExtensionState(psiCalc.id).status != ExtensionCompletionStatus.COMPLETED) {
                val trace = psi2Session.evaluateExtension(psiCalc)
                val st = psi2Session.getExtensionState(psiCalc.id)
                val nextRadio = trace.visibleNodes.filterIsInstance<ExtensionInnerNode.Radio>().firstOrNull { it.id !in st.radioSelections }
                val nextMulti = trace.visibleNodes.filterIsInstance<ExtensionInnerNode.Multi>().firstOrNull { it.id !in st.multiSelections }
                when {
                    nextRadio != null -> {
                        val opt = nextRadio.options.firstOrNull { it.selectedValue == "0" } ?: nextRadio.options.first()
                        psi2Session.selectRadioOption(psiCalc, nextRadio.id, opt.id)
                    }
                    nextMulti != null -> {
                        val noneOpt = nextMulti.options.first { it.isNoneOfAbove }
                        psi2Session.toggleMultiOption(psiCalc, nextMulti.id, noneOpt.id)
                    }
                    else -> break
                }
            }
            val psi2State = psi2Session.getExtensionState(psiCalc.id)
            assertEquals(ExtensionCompletionStatus.COMPLETED, psi2State.status)
            assertTrue(psi2State.computedSummaryHtml.contains("0.6%"), "Expected 0.6% in PSI Class II, got: ${psi2State.computedSummaryHtml}")
            assertFalse(psi2State.computedSummaryHtml.contains("%%"))
            assertTrue(PathwayExpressionEngine.evaluateBoolean("$(PSI_estimated_mortality) == 0.006", psi2Session.getSnapshot().variables))

            // 4. VBAC (120065): formatted as whole percentage (e.g. "65%"), raw decimal kept for auto-routing (>= 0)
            val vbacDoc = assertNotNull(docs["120065"])
            val vbacCalc = vbacDoc.nodes.values
                .mapNotNull { (it as? PathwayNode.ExtensionNode)?.extension as? PathwayExtension.Calculator }
                .single()
            val vbacSession = PathwaySession(vbacDoc)
            val ageIn = vbacCalc.nodes.filterIsInstance<ExtensionInnerNode.NumberInput>().first { it.variable == "maternal_age" }
            val hUnit = vbacCalc.nodes.filterIsInstance<ExtensionInnerNode.Radio>().first { it.variable == "height_measurement_unit" }
            val hCm = vbacCalc.nodes.filterIsInstance<ExtensionInnerNode.NumberInput>().first { it.variable == "height" }
            val wUnit = vbacCalc.nodes.filterIsInstance<ExtensionInnerNode.Radio>().first { it.variable == "weight_measurement_unit" }
            val wKg = vbacCalc.nodes.filterIsInstance<ExtensionInnerNode.NumberInput>().first { it.variable == "prepregnancy_weight" }
            val obHist = vbacCalc.nodes.filterIsInstance<ExtensionInnerNode.Radio>().first { it.variable == "obstetric_history" }
            val arrest = vbacCalc.nodes.filterIsInstance<ExtensionInnerNode.Radio>().first { it.variable == "arrest_disorder" }
            val aht = vbacCalc.nodes.filterIsInstance<ExtensionInnerNode.Radio>().first { it.variable == "antihypertensive_drug_therapy" }
            vbacSession.updateInputValue(vbacCalc, ageIn.id, "30")
            vbacSession.selectRadioOption(vbacCalc, hUnit.id, hUnit.options.first { it.selectedValue == "1" }.id)
            vbacSession.updateInputValue(vbacCalc, hCm.id, "165")
            vbacSession.selectRadioOption(vbacCalc, wUnit.id, wUnit.options.first { it.selectedValue == "1" }.id)
            vbacSession.updateInputValue(vbacCalc, wKg.id, "65")
            vbacSession.selectRadioOption(vbacCalc, obHist.id, obHist.options.first().id)
            vbacSession.selectRadioOption(vbacCalc, arrest.id, arrest.options.first { it.selectedValue == "0" }.id)
            vbacSession.selectRadioOption(vbacCalc, aht.id, aht.options.first { it.selectedValue == "0" }.id)
            val vbacState = vbacSession.getExtensionState(vbacCalc.id)
            assertEquals(ExtensionCompletionStatus.COMPLETED, vbacState.status)
            val vbacPct = assertNotNull(vbacSession.getSnapshot().variables["VBAC_score"])
            assertTrue(vbacPct.asDisplayString().endsWith("%"), "Expected % display for VBAC_score, got: ${vbacPct.asDisplayString()}")
            assertEquals("74%", vbacPct.asDisplayString())
            assertTrue(vbacState.computedSummaryHtml.contains("74%"))
            assertTrue(PathwayExpressionEngine.evaluateBoolean("$(VBAC_score) >= 0", vbacSession.getSnapshot().variables))

            // 5. Lab value entry (126698): r_value uses OneDecimalPlace (no long float) & nested $(...) expanded
            val labDoc = assertNotNull(docs["126698"])
            val labCalc = labDoc.nodes.values
                .mapNotNull { (it as? PathwayNode.ExtensionNode)?.extension as? PathwayExtension.Calculator }
                .single()
            val labSession = PathwaySession(labDoc)
            val sexRadio = labCalc.nodes.filterIsInstance<ExtensionInnerNode.Radio>().first { it.variable == "patient_sex" }
            val unitRadio = labCalc.nodes.filterIsInstance<ExtensionInnerNode.Radio>().first { it.variable == "unit_type" }
            val labsMulti = labCalc.nodes.filterIsInstance<ExtensionInnerNode.Multi>().first { it.variable == "labs_available_copy" }
            labSession.selectRadioOption(labCalc, sexRadio.id, sexRadio.options.first { it.selectedValue.equals("Male", ignoreCase = true) }.id)
            labSession.selectRadioOption(labCalc, unitRadio.id, unitRadio.options.first().id)
            labSession.toggleMultiOption(labCalc, labsMulti.id, labsMulti.options.first { it.isNoneOfAbove }.id)
            val setNum = { v: String, raw: String ->
                val inp = labCalc.nodes.filterIsInstance<ExtensionInnerNode.NumberInput>().first { it.variable == v }
                labSession.updateInputValue(labCalc, inp.id, raw)
            }
            setNum("alk_phos", "180")
            setNum("ALT", "100")
            setNum("AST", "40")
            setNum("bilirubin_total", "2")
            setNum("bilirubin_direct", "0.5")
            val labState = labSession.getExtensionState(labCalc.id)
            assertEquals(ExtensionCompletionStatus.COMPLETED, labState.status)
            val rVal = assertNotNull(labSession.getSnapshot().variables["r_value"])
            // ALT_mag = round(100/33, 2) = 3.03; ALP_mag = round(180/120, 2) = 1.5; r_value = 3.03/1.5 = 2.02 -> "2" (or 1 decimal max)
            assertTrue(
                Regex("""^\d+(\.\d)?$""").matches(rVal.asDisplayString()),
                "Expected r_value formatted to at most 1 decimal place, got: '${rVal.asDisplayString()}'"
            )
            assertTrue(labState.computedSummaryHtml.contains("25%"), "Expected direct fraction 25% in lab summary")
            assertFalse(labState.computedSummaryHtml.contains("$("), "Leaked \$() in lab summary: ${labState.computedSummaryHtml}")
            assertFalse(labState.computedSummaryHtml.contains("%%"))
        } finally {
            dbManager.closeAll()
        }
    }

    private fun checkInnerNodeExpressions(
        path: String,
        kind: String,
        nodes: List<ExtensionInnerNode>,
        failures: MutableList<String>
    ) {
        for (inner in nodes) {
            when (inner) {
                is ExtensionInnerNode.FunctionNode ->
                    PathwayExpressionEngine.parseCheck(inner.expression)?.let {
                        failures.add("$path $kind.fn(${inner.id}): '${inner.expression}' -> $it")
                    }
                is ExtensionInnerNode.IfBranch ->
                    PathwayExpressionEngine.parseCheck(inner.expression)?.let {
                        failures.add("$path $kind.if(${inner.id}): '${inner.expression}' -> $it")
                    }
                is ExtensionInnerNode.Decision ->
                    inner.options.forEach { opt ->
                        if (opt.value.isNotBlank()) {
                            PathwayExpressionEngine.parseCheck(opt.value)?.let {
                                failures.add("$path $kind.decision(${inner.id}): '${opt.value}' -> $it")
                            }
                        }
                    }
                else -> {}
            }
        }
    }
}
